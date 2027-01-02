package com.kzagent.kagent.agent

import com.kzagent.kagent.llm.AgentMessage
import com.kzagent.kagent.llm.AssistantReply
import com.kzagent.kagent.llm.ChatModel
import com.kzagent.kagent.tools.ToolRegistry
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The agent asks the model for a buffered request that also streams partial text. Deltas must reach
 * the observer in order, and every attempt (including a retry) must first reset the partial text so
 * a failed attempt can never leak into the final answer.
 */
class AssistantStreamingTest {
    private class RecordingObserver : AgentObserver {
        val events = mutableListOf<String>()

        override suspend fun onAssistantStreamReset() {
            events += "reset"
        }

        override suspend fun onAssistantDelta(delta: String) {
            events += "delta:$delta"
        }

        override suspend fun onAssistantMessage(content: String) {
            events += "message:$content"
        }
    }

    private class StreamingModel(
        private val attempts: List<List<String>>,
        private val reply: AssistantReply,
    ) : ChatModel {
        override suspend fun chat(messages: List<AgentMessage>, tools: List<JsonObject>): AssistantReply {
            error("The agent must call the streaming-aware overload.")
        }

        override suspend fun chat(
            messages: List<AgentMessage>,
            tools: List<JsonObject>,
            onAttemptStarted: () -> Unit,
            onPartialContent: (String) -> Unit,
        ): AssistantReply {
            attempts.forEach { deltas ->
                onAttemptStarted()
                deltas.forEach(onPartialContent)
            }
            return reply
        }
    }

    private fun agent(dir: java.nio.file.Path, model: ChatModel, observer: AgentObserver): CodingAgent =
        CodingAgent(
            model = model,
            tools = ToolRegistry(emptyList()),
            promptBuilder = PromptBuilder(dir),
            sessionWriter = SessionWriter(dir.resolve("session.jsonl")),
            observer = observer,
        )

    @Test
    fun deltasReachTheObserverBeforeTheFinalMessage() = runBlocking {
        val dir = Files.createTempDirectory("kagent-streaming")
        val observer = RecordingObserver()
        val model = StreamingModel(
            attempts = listOf(listOf("Hel", "lo")),
            reply = AssistantReply(content = "Hello"),
        )

        val answer = agent(dir, model, observer).run("hi")

        assertEquals("Hello", answer)
        assertEquals(
            listOf("reset", "delta:Hel", "delta:lo", "message:Hello"),
            observer.events,
        )
    }

    @Test
    fun retryResetsPartialTextBeforeTheSuccessfulAttempt() = runBlocking {
        val dir = Files.createTempDirectory("kagent-streaming-retry")
        val observer = RecordingObserver()
        val model = StreamingModel(
            attempts = listOf(listOf("partial "), listOf("final answer")),
            reply = AssistantReply(content = "final answer"),
        )

        val answer = agent(dir, model, observer).run("retry")

        assertEquals("final answer", answer)
        assertEquals(
            listOf(
                "reset",
                "delta:partial ",
                "reset",
                "delta:final answer",
                "message:final answer",
            ),
            observer.events,
        )
    }
}
