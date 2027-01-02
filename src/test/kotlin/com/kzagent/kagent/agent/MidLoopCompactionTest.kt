package com.kzagent.kagent.agent

import com.kzagent.kagent.llm.AgentMessage
import com.kzagent.kagent.llm.AssistantReply
import com.kzagent.kagent.llm.ChatModel
import com.kzagent.kagent.llm.ModelToolCall
import com.kzagent.kagent.tools.ToolDefinition
import com.kzagent.kagent.tools.ToolRegistry
import com.kzagent.kagent.tools.ToolResult
import com.kzagent.kagent.tools.objectSchema
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The loop has no built-in turn budget (aligned with DSH). Context growth is bounded by automatic
 * compaction, which must also run between requests of one user turn, not only before it starts.
 */
class MidLoopCompactionTest {
    @Test
    fun compressesHistoryBetweenRequestsWhenAToolRoundPushesContextOverThreshold() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("kagent-mid-loop-compression")
        val sessionFile = dir.resolve("session.jsonl")
        val promptBuilder = PromptBuilder(dir)
        val tools = ToolRegistry(listOf(bulkTool()))
        val systemTokens = estimateContextTokens(listOf(AgentMessage.System(promptBuilder.build())))
        val schemaTokens = tools.estimatedSchemaTokens()
        val incomingTokens = estimateContextTokens(listOf(AgentMessage.User("go")))
        val base = systemTokens + schemaTokens + incomingTokens

        // Fill history so the pre-run request sits below the 80% threshold of a 10k window but the
        // tool round that follows pushes the second request over it.
        val threshold = 10_000 * 80 / 100
        val history = mutableListOf<AgentMessage>()
        var historyTokens = 0
        var index = 0
        while (true) {
            val candidate = AgentMessage.User("old message $index " + "x".repeat(120))
            val candidateTokens = estimateContextTokens(listOf(candidate))
            if (base + historyTokens + candidateTokens > threshold - 600) break
            history += candidate
            historyTokens += candidateTokens
            index++
        }
        assertTrue(base + historyTokens < threshold)

        val requests = mutableListOf<List<AgentMessage>>()
        var conversationCalls = 0
        val model = object : ChatModel {
            override suspend fun chat(messages: List<AgentMessage>, tools: List<JsonObject>): AssistantReply {
                if (tools.isEmpty()) return AssistantReply(content = "mid-loop summary")
                conversationCalls++
                requests += messages
                return if (conversationCalls == 1) {
                    AssistantReply(
                        content = null,
                        toolCalls = listOf(ModelToolCall("call-1", "bulk_tool", "{}")),
                    )
                } else {
                    AssistantReply(content = "done")
                }
            }
        }
        val observer = object : AgentObserver {
            var started = 0
            var usagePercent = 0
            override suspend fun onContextCompressionStarted(usagePercent: Int) {
                started++
                this.usagePercent = usagePercent
            }
        }
        val agent = CodingAgent(
            model = model,
            tools = tools,
            promptBuilder = promptBuilder,
            sessionWriter = SessionWriter(sessionFile),
            observer = observer,
            contextWindowSize = 10_000,
            autoCompressionKeepLastN = 2,
        )

        val result = agent.runConversation("go", history)

        assertEquals("done", result.answer)
        assertEquals(1, observer.started)
        assertTrue(observer.usagePercent > 80)
        assertEquals(2, requests.size)
        val secondRequest = requests[1]
        assertTrue(secondRequest.any { it is AgentMessage.Summary && it.content == "mid-loop summary" })
        // The retained tail still pairs the assistant tool call with its tool result.
        val summaryIndex = secondRequest.indexOfFirst { it is AgentMessage.Summary }
        val assistantIndex = secondRequest.indexOfFirst { it is AgentMessage.Assistant && it.toolCalls.isNotEmpty() }
        assertTrue(summaryIndex >= 0 && assistantIndex > summaryIndex)
        assertIs<AgentMessage.Tool>(secondRequest[assistantIndex + 1])
        assertIs<AgentMessage.Summary>(result.history.first())
        // The compressed snapshot is durable: a fresh reader restores the summary.
        val reloaded = SessionReader(dir).loadFile(sessionFile)
        assertTrue(reloaded.any { it is AgentMessage.Summary && it.content == "mid-loop summary" })
        assertIs<AgentMessage.Assistant>(reloaded.last())
    }

    private fun bulkTool(): ToolDefinition = ToolDefinition(
        name = "bulk_tool",
        description = "Returns a large payload.",
        parameters = objectSchema(emptyMap(), emptyList()),
        requiresApproval = false,
        cost = 1,
        parallelizable = true,
    ) {
        ToolResult.ok("x".repeat(20_000))
    }
}
