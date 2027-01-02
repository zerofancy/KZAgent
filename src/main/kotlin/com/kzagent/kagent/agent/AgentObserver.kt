package com.kzagent.kagent.agent

import com.kzagent.kagent.llm.AgentMessage
import com.kzagent.kagent.llm.UrlCitation
import com.kzagent.kagent.llm.WebSearchUsage
import com.kzagent.kagent.tools.ToolResult

data class AgentRunResult(
    val answer: String,
    val history: List<AgentMessage>,
    val totalTokens: Int = 0,
    val quotaConsumed: Int = 0,
    val annotations: List<UrlCitation> = emptyList(),
    val webSearchUsage: WebSearchUsage? = null,
)

interface AgentObserver {
    suspend fun onContextCompressionStarted(usagePercent: Int) = Unit
    suspend fun onContextCompressionCompleted(estimatedTokens: Int) = Unit
    suspend fun onModelRequest(turn: Int) = Unit
    suspend fun onAssistantMessage(content: String) = Unit
    suspend fun onAssistantMessage(
        content: String,
        annotations: List<UrlCitation>,
        webSearchUsage: WebSearchUsage?,
    ) = onAssistantMessage(content)

    /**
     * A streaming attempt starts (including retries) or the current assistant reply begins.
     * Observers must drop any partial assistant text they displayed for a previous attempt:
     * the client retries whole buffered requests, so text from a failed attempt is never final.
     */
    suspend fun onAssistantStreamReset() = Unit

    /** Incremental assistant text streamed for the current attempt. */
    suspend fun onAssistantDelta(delta: String) = Unit

    suspend fun onToolCallStarted(name: String, argsJson: String) = Unit
    suspend fun onToolResult(name: String, result: ToolResult) = Unit
    suspend fun onBackgroundEvent(event: AgentMessage.BackgroundEvent) = Unit
}

object NoOpAgentObserver : AgentObserver
