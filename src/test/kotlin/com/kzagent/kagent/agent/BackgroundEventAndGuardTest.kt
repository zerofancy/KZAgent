package com.kzagent.kagent.agent

import com.kzagent.kagent.desktop.toDisplayMessages
import com.kzagent.kagent.llm.AgentMessage
import com.kzagent.kagent.llm.AssistantReply
import com.kzagent.kagent.llm.ChatModel
import com.kzagent.kagent.llm.ModelToolCall
import com.kzagent.kagent.llm.toOpenAiJson
import com.kzagent.kagent.tools.CommandTaskSnapshot
import com.kzagent.kagent.tools.CommandTaskStatus
import com.kzagent.kagent.tools.ToolDefinition
import com.kzagent.kagent.tools.ToolOutputGuard
import com.kzagent.kagent.tools.ToolOutputStore
import com.kzagent.kagent.tools.ToolRegistry
import com.kzagent.kagent.tools.ToolResult
import com.kzagent.kagent.tools.objectSchema
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class BackgroundEventAndGuardTest {
    @Test
    fun codingAgentGuardsHugeToolOutputAndSpoolsToDisk() = runBlocking {
        val workspace = Files.createTempDirectory("kagent-agent-guard-ws")
        val sessionsDir = Files.createTempDirectory("kagent-agent-guard-sessions")
        val outputsDir = Files.createTempDirectory("kagent-agent-guard-outputs")
        val store = ToolOutputStore(outputsDir)
        val guard = ToolOutputGuard(outputStore = store, contextWindowSize = 20_000, maxOutputTokens = 1_000)
        val hugeTool = ToolDefinition(
            name = "huge_tool",
            description = "Returns huge text",
            parameters = objectSchema(emptyMap(), emptyList()),
            requiresApproval = false,
            cost = 1,
        ) {
            ToolResult.ok("FIRST_LINE\n" + "M".repeat(guard.maxOutputChars + 2_000) + "\nLAST_ERROR_LINE")
        }

        val seenToolContents = mutableListOf<String>()
        var turn = 0
        val model = object : ChatModel {
            override suspend fun chat(messages: List<AgentMessage>, tools: List<JsonObject>): AssistantReply {
                turn++
                return if (turn == 1) {
                    AssistantReply(
                        content = null,
                        toolCalls = listOf(ModelToolCall("call-1", "huge_tool", "{}")),
                    )
                } else {
                    seenToolContents += messages.filterIsInstance<AgentMessage.Tool>().map { it.content }
                    AssistantReply(content = "done")
                }
            }
        }

        val agent = CodingAgent(
            model = model,
            tools = ToolRegistry(listOf(hugeTool)),
            promptBuilder = PromptBuilder(workspace),
            sessionWriter = SessionWriter.createNew(sessionsDir),
            contextWindowSize = 20_000,
            outputGuard = guard,
        )
        val result = agent.runConversation("run huge tool")
        assertEquals("done", result.answer)
        assertEquals(1, seenToolContents.size)
        assertContains(seenToolContents.first(), "FIRST_LINE")
        assertContains(seenToolContents.first(), "LAST_ERROR_LINE")
        assertContains(seenToolContents.first(), "output_id=\"out-1\"")
        assertEquals(1, store.inspect("out-1", query = "LAST_ERROR_LINE", mode = com.kzagent.kagent.tools.InspectMode.SEARCH).matchCount)
    }

    @Test
    fun queuedEventsAreInjectedAtSafeBoundaryAfterToolBatch() = runBlocking {
        val workspace = Files.createTempDirectory("kagent-agent-queue-ws")
        val sessionsDir = Files.createTempDirectory("kagent-agent-queue-sessions")
        val eventQueue = SessionEventQueue()
        val sampleSnapshot = CommandTaskSnapshot(
            taskId = "cmd-1",
            command = "echo done",
            status = CommandTaskStatus.COMPLETED,
            exitCode = 0,
            startedAtMillis = 1_000L,
            finishedAtMillis = 2_500L,
        )
        val slowTool = ToolDefinition(
            name = "step_tool",
            description = "Enqueues background event while running",
            parameters = objectSchema(emptyMap(), emptyList()),
            requiresApproval = false,
            cost = 1,
        ) {
            eventQueue.enqueue(SessionEvent.BackgroundCommandFinished(sampleSnapshot, "build ok"))
            ToolResult.ok("step done")
        }

        var turn = 0
        var secondTurnMessages: List<AgentMessage> = emptyList()
        val model = object : ChatModel {
            override suspend fun chat(messages: List<AgentMessage>, tools: List<JsonObject>): AssistantReply {
                turn++
                return if (turn == 1) {
                    AssistantReply(
                        content = null,
                        toolCalls = listOf(ModelToolCall("call-1", "step_tool", "{}")),
                    )
                } else {
                    secondTurnMessages = messages
                    AssistantReply(content = "saw background event")
                }
            }
        }

        val observedEvents = mutableListOf<AgentMessage.BackgroundEvent>()
        val observer = object : AgentObserver {
            override suspend fun onBackgroundEvent(event: AgentMessage.BackgroundEvent) {
                observedEvents += event
            }
        }
        val writer = SessionWriter.createNew(sessionsDir)
        val agent = CodingAgent(
            model = model,
            tools = ToolRegistry(listOf(slowTool)),
            promptBuilder = PromptBuilder(workspace),
            sessionWriter = writer,
            observer = observer,
            eventQueue = eventQueue,
        )
        val result = agent.runConversation("start work")
        assertEquals("saw background event", result.answer)
        assertEquals(1, observedEvents.size)
        // Tool result must come before BackgroundEvent so assistant -> tool pairing stays valid.
        val toolIndex = secondTurnMessages.indexOfLast { it is AgentMessage.Tool }
        val eventIndex = secondTurnMessages.indexOfLast { it is AgentMessage.BackgroundEvent }
        assertTrue(toolIndex >= 0 && eventIndex > toolIndex)

        // Verify JSONL persistence round-trip & display projection & OpenAI serialization
        val reloaded = SessionReader(sessionsDir).loadFile(writer.sessionPath)
        val reloadedEvent = reloaded.filterIsInstance<AgentMessage.BackgroundEvent>().single()
        assertEquals("command_task", reloadedEvent.source)
        assertContains(reloadedEvent.content, "build ok")

        val openAiJson = reloadedEvent.toOpenAiJson()
        assertEquals("user", openAiJson["role"]?.jsonPrimitive?.content)
        assertContains(openAiJson["content"]?.jsonPrimitive?.content.orEmpty(), "[Background Event:")

        val display = reloaded.toDisplayMessages()
        assertTrue(display.any { it.role == "background_event" && it.content.contains("build ok") })
        assertTrue(estimateContextTokens(listOf(reloadedEvent)) > 8)
    }

    @Test
    fun runBackgroundEventsWakesIdleSessionWithoutFakeUserMessage() = runBlocking {
        val workspace = Files.createTempDirectory("kagent-agent-wakeup-ws")
        val sessionsDir = Files.createTempDirectory("kagent-agent-wakeup-sessions")
        val seenMessages = mutableListOf<List<AgentMessage>>()
        val model = object : ChatModel {
            override suspend fun chat(messages: List<AgentMessage>, tools: List<JsonObject>): AssistantReply {
                seenMessages += messages
                return AssistantReply(content = "Handled background completion")
            }
        }
        val agent = CodingAgent(
            model = model,
            tools = ToolRegistry(emptyList()),
            promptBuilder = PromptBuilder(workspace),
            sessionWriter = SessionWriter.createNew(sessionsDir),
        )
        val event = SessionEvent.BackgroundCommandFinished(
            snapshot = CommandTaskSnapshot(
                taskId = "cmd-2",
                command = "./gradlew test",
                status = CommandTaskStatus.COMPLETED,
                exitCode = 0,
                startedAtMillis = 100L,
                finishedAtMillis = 5_100L,
            ),
            outputPreview = "BUILD SUCCESSFUL",
        )
        val result = agent.runBackgroundEvents(
            events = listOf(event),
            history = listOf(AgentMessage.User("run tests"), AgentMessage.Assistant("started")),
        )
        assertEquals("Handled background completion", result.answer)
        assertEquals(1, result.history.count { it is AgentMessage.User })
        val bgMsg = assertIs<AgentMessage.BackgroundEvent>(result.history[2])
        assertContains(bgMsg.content, "BUILD SUCCESSFUL")
    }
}
