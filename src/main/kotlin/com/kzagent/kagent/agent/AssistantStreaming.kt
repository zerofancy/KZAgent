package com.kzagent.kagent.agent

import com.kzagent.kagent.llm.AgentMessage
import com.kzagent.kagent.llm.AssistantReply
import com.kzagent.kagent.llm.ChatModel
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

private sealed interface AssistantStreamSignal {
    data object AttemptStarted : AssistantStreamSignal
    data class Delta(val text: String) : AssistantStreamSignal
}

/**
 * Buffered model request that also relays incremental assistant text to [observer].
 *
 * The client retries whole buffered requests, so every attempt begins with a reset signal and the
 * observer drops partial text from the failed attempt before new deltas arrive. Client callbacks
 * come from the network thread, so signals are funneled through a channel and consumed on the
 * caller's dispatcher: observer callbacks (and UI state they mutate) keep running where they did
 * before, never on the streaming thread.
 */
internal suspend fun ChatModel.chatWithStreaming(
    messages: List<AgentMessage>,
    tools: List<JsonObject>,
    observer: AgentObserver,
): AssistantReply = coroutineScope {
    val signals = Channel<AssistantStreamSignal>(Channel.UNLIMITED)
    val relay = launch {
        for (signal in signals) {
            when (signal) {
                AssistantStreamSignal.AttemptStarted -> observer.onAssistantStreamReset()
                is AssistantStreamSignal.Delta -> observer.onAssistantDelta(signal.text)
            }
        }
    }
    try {
        chat(
            messages = messages,
            tools = tools,
            onAttemptStarted = { signals.trySend(AssistantStreamSignal.AttemptStarted) },
            onPartialContent = { text ->
                if (text.isNotEmpty()) signals.trySend(AssistantStreamSignal.Delta(text))
            },
        )
    } finally {
        signals.close()
        withContext(NonCancellable) { relay.join() }
    }
}
