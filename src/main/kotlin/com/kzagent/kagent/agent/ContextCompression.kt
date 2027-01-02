package com.kzagent.kagent.agent

import com.kzagent.kagent.llm.AgentMessage
import com.kzagent.kagent.llm.ChatModel

internal data class CompressionOutcome(
    val history: List<AgentMessage>,
    val estimatedTokens: Int,
)

/**
 * Summarizes older conversation messages with the model and returns a durable summary plus the
 * most recent messages. The compressed snapshot is written to the session file immediately so a
 * crash or restart restores the compressed history instead of the discarded prefix.
 */
internal class ContextCompressor(
    private val model: ChatModel,
    private val sessionWriter: SessionWriter,
) {
    /**
     * Returns null when the history cannot be compressed (too short or nothing to summarize).
     * This mirrors the previous behavior of returning the input history unchanged.
     */
    suspend fun compress(
        history: List<AgentMessage>,
        keepLastN: Int,
    ): CompressionOutcome? {
        val splitIndex = compressionSplitIndex(history, keepLastN) ?: return null
        val toSummarize = history.take(splitIndex)
        val recentMessages = history.drop(splitIndex)

        val conversationText = buildString {
            for (msg in toSummarize) {
                when (msg) {
                    is AgentMessage.User -> {
                        appendLine("--- User ---")
                        if (msg.content.isNotBlank()) {
                            appendLine(msg.content.take(2000))
                        }
                        if (msg.images.isNotEmpty()) {
                            val names = msg.images.joinToString(", ") { it.fileName.ifBlank { "image" } }
                            appendLine("[Attached ${msg.images.size} image(s): $names]")
                        }
                    }
                    is AgentMessage.BackgroundEvent -> {
                        appendLine("--- BackgroundEvent[${msg.title}] ---")
                        appendLine(msg.content.take(1000))
                    }
                    is AgentMessage.Assistant -> {
                        if (!msg.content.isNullOrBlank()) {
                            appendLine("--- Assistant ---")
                            appendLine(msg.content.take(2000))
                        }
                        if (msg.annotations.isNotEmpty()) {
                            val sources = msg.annotations.take(5).joinToString("; ") { citation ->
                                val label = citation.title?.takeIf(String::isNotBlank)
                                if (label != null) "$label (${citation.url})" else citation.url
                            }
                            appendLine("[Web sources: $sources]")
                        }
                        if (msg.toolCalls.isNotEmpty()) {
                            appendLine("[Tool calls: ${msg.toolCalls.joinToString(", ") { it.name }}]")
                        }
                    }
                    is AgentMessage.Tool -> {
                        val short = if (msg.content.length > 300) {
                            msg.content.take(300) + "..."
                        } else {
                            msg.content
                        }
                        appendLine("--- Tool[${msg.name}] ---")
                        appendLine(short)
                    }
                    is AgentMessage.System -> { /* skip system prompts in summary */ }
                    is AgentMessage.ScopedInstruction -> {
                        /* Directory instructions in the summarized region are intentionally discarded. */
                    }
                    is AgentMessage.Summary -> {
                        appendLine("--- Previous summary ---")
                        appendLine(msg.content)
                    }
                }
            }
        }
        if (conversationText.isBlank()) return null

        val summaryMessages = listOf(
            AgentMessage.System(
                "You are a helpful assistant that creates concise conversation summaries. " +
                    "Capture key decisions, file changes, findings, and current task state. " +
                    "Preserve the most recent user request verbatim. Keep the summary under 400 words.",
            ),
            AgentMessage.User("Please summarise this AI coding session:\n\n$conversationText"),
        )

        val reply = model.chatStreaming(summaryMessages, emptyList()) { }
        val summary = reply.content?.trim().orEmpty()
        check(summary.isNotBlank()) { "The model returned an empty context summary." }

        val compressed = listOf(AgentMessage.Summary(summary)) + recentMessages
        val compressedTokens = estimateContextTokens(compressed)
        sessionWriter.appendContextSnapshot(compressed, compressedTokens)
        return CompressionOutcome(compressed, compressedTokens)
    }
}

/**
 * Chooses where to split [history] so the compressed prefix can be summarized while the retained
 * tail never starts with an orphaned tool result.
 */
internal fun compressionSplitIndex(history: List<AgentMessage>, keepLastN: Int): Int? {
    if (history.size <= keepLastN) return null

    var splitIndex = history.size - keepLastN
    // Never start the retained window with an orphaned tool result. Move the
    // boundary back to the assistant message that issued the tool call(s).
    while (splitIndex > 0 && history[splitIndex] is AgentMessage.Tool) splitIndex--
    val candidate = history[splitIndex]
    if (candidate !is AgentMessage.Assistant || candidate.toolCalls.isEmpty()) {
        while (splitIndex > 0 && history[splitIndex - 1] is AgentMessage.Tool) splitIndex--
        if (splitIndex > 0) {
            val previous = history[splitIndex - 1]
            if (previous is AgentMessage.Assistant && previous.toolCalls.isNotEmpty()) splitIndex--
        }
    }
    return splitIndex.takeIf { it > 0 }
}
