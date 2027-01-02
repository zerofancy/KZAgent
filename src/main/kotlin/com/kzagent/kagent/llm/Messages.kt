package com.kzagent.kagent.llm

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

sealed class AgentMessage {
    abstract val role: String

    data class System(val content: String) : AgentMessage() {
        override val role: String = "system"
    }

    /** Durable memory produced by context compression. Sent to the model as a system message. */
    data class Summary(val content: String) : AgentMessage() {
        override val role: String = "summary"
    }

    /**
     * Directory-scoped project guidance discovered after reading a file.
     * It is persisted in conversation history but may be removed by context compression.
     */
    data class ScopedInstruction(
        val sourcePath: String,
        val scopePath: String,
        val content: String,
    ) : AgentMessage() {
        override val role: String = "project_instruction"
    }

    data class User(
        val content: String,
        val images: List<ImageAttachment> = emptyList(),
    ) : AgentMessage() {
        override val role: String = "user"
    }

    /**
     * System-generated asynchronous event delivered to the session (e.g. background command completion).
     * Persisted with its own role so UI can render it distinctly from human user messages.
     */
    data class BackgroundEvent(
        val eventId: String,
        val source: String,
        val title: String,
        val content: String,
    ) : AgentMessage() {
        override val role: String = "background_event"
    }

    data class Assistant(
        val content: String?,
        val toolCalls: List<ModelToolCall> = emptyList(),
        /** Thinking-mode chain-of-thought; MiMo requires passing it back in later requests. */
        val reasoningContent: String? = null,
        /** Server-side web search citations returned alongside the assistant response. */
        val annotations: List<UrlCitation> = emptyList(),
        /** Provider-reported server-side web search usage for this response. */
        val webSearchUsage: WebSearchUsage? = null,
    ) : AgentMessage() {
        override val role: String = "assistant"
    }

    data class Tool(
        val toolCallId: String,
        val name: String,
        val content: String,
        val isError: Boolean,
    ) : AgentMessage() {
        override val role: String = "tool"
    }
}

@Serializable
data class ImageAttachment(
    val path: String,
    val mimeType: String,
    val fileName: String = "",
    val sizeBytes: Long = 0L,
    val width: Int? = null,
    val height: Int? = null,
)

data class ModelToolCall(
    val id: String,
    val name: String,
    val argumentsJson: String,
)

@Serializable
data class UrlCitation(
    val url: String,
    val title: String? = null,
    val summary: String? = null,
    @SerialName("site_name")
    val siteName: String? = null,
    @SerialName("publish_time")
    val publishTime: String? = null,
    @SerialName("logo_url")
    val logoUrl: String? = null,
    @SerialName("start_index")
    val startIndex: Int? = null,
    @SerialName("end_index")
    val endIndex: Int? = null,
) {
    /** Fills missing metadata when later streaming chunks repeat the same URL. */
    fun mergeWith(other: UrlCitation): UrlCitation = UrlCitation(
        url = url,
        title = title?.takeIf(String::isNotBlank) ?: other.title?.takeIf(String::isNotBlank),
        summary = summary?.takeIf(String::isNotBlank) ?: other.summary?.takeIf(String::isNotBlank),
        siteName = siteName?.takeIf(String::isNotBlank) ?: other.siteName?.takeIf(String::isNotBlank),
        publishTime = publishTime?.takeIf(String::isNotBlank) ?: other.publishTime?.takeIf(String::isNotBlank),
        logoUrl = logoUrl?.takeIf(String::isNotBlank) ?: other.logoUrl?.takeIf(String::isNotBlank),
        startIndex = startIndex ?: other.startIndex,
        endIndex = endIndex ?: other.endIndex,
    )
}

@Serializable
data class WebSearchUsage(
    @SerialName("tool_usage")
    val toolUsage: Int = 0,
    @SerialName("page_usage")
    val pageUsage: Int = 0,
) {
    val hasUsage: Boolean
        get() = toolUsage > 0 || pageUsage > 0

    operator fun plus(other: WebSearchUsage): WebSearchUsage = WebSearchUsage(
        toolUsage = toolUsage + other.toolUsage,
        pageUsage = pageUsage + other.pageUsage,
    )
}

data class AssistantReply(
    val content: String?,
    val toolCalls: List<ModelToolCall> = emptyList(),
    val reasoningContent: String? = null,
    val totalTokens: Int? = null,
    val promptTokens: Int? = null,
    val annotations: List<UrlCitation> = emptyList(),
    val webSearchUsage: WebSearchUsage? = null,
)

interface ChatModel {
    suspend fun chat(messages: List<AgentMessage>, tools: List<JsonObject>): AssistantReply

    /**
     * Buffered request that may report streaming partial text. [onAttemptStarted] fires before
     * every attempt (including retries) so callers can discard output from a failed attempt.
     * Implementations that cannot stream simply ignore both callbacks.
     */
    suspend fun chat(
        messages: List<AgentMessage>,
        tools: List<JsonObject>,
        onAttemptStarted: () -> Unit,
        onPartialContent: (String) -> Unit,
    ): AssistantReply = chat(messages, tools)

    suspend fun chatStreaming(
        messages: List<AgentMessage>,
        tools: List<JsonObject>,
        onPartialContent: (String) -> Unit,
    ): AssistantReply = chat(messages, tools)
}

@Serializable
internal data class StreamOptions(
    @SerialName("include_usage")
    val includeUsage: Boolean,
)

@Serializable
internal data class ChatCompletionRequest(
    val model: String,
    val temperature: Double? = null,
    val messages: List<JsonObject>,
    val tools: List<JsonObject>? = null,
    @SerialName("tool_choice")
    val toolChoice: String? = null,
    val stream: Boolean = false,
    @SerialName("stream_options")
    val streamOptions: StreamOptions? = null,
)

@Serializable
data class ChatCompletionResponse(
    val choices: List<Choice> = emptyList(),
    val usage: ResponseUsage? = null,
)

@Serializable
data class ResponseUsage(
    @SerialName("prompt_tokens")
    val promptTokens: Int = 0,
    @SerialName("completion_tokens")
    val completionTokens: Int = 0,
    @SerialName("total_tokens")
    val totalTokens: Int = 0,
    @SerialName("web_search_usage")
    val webSearchUsage: WebSearchUsage? = null,
)

@Serializable
data class Choice(
    val message: ResponseMessage,
)

@Serializable
data class ResponseMessage(
    val content: String? = null,
    @SerialName("tool_calls")
    val toolCalls: List<ResponseToolCall>? = null,
    val annotations: List<ResponseAnnotation>? = null,
)

@Serializable
data class ResponseAnnotation(
    val type: String? = null,
    val url: String? = null,
    val title: String? = null,
    val summary: String? = null,
    @SerialName("site_name")
    val siteName: String? = null,
    @SerialName("publish_time")
    val publishTime: String? = null,
    @SerialName("logo_url")
    val logoUrl: String? = null,
    @SerialName("start_index")
    val startIndex: Int? = null,
    @SerialName("end_index")
    val endIndex: Int? = null,
    @SerialName("url_citation")
    val urlCitation: ResponseUrlCitation? = null,
) {
    /**
     * Supports both MiMo's flat url_citation shape and OpenAI's nested url_citation shape.
     */
    fun toUrlCitation(): UrlCitation? {
        if (type != null && type != "url_citation") return null
        val nested = urlCitation
        val resolvedUrl = (url ?: nested?.url)?.trim()?.takeIf(String::isNotEmpty) ?: return null
        return UrlCitation(
            url = resolvedUrl,
            title = (title ?: nested?.title)?.trim()?.takeIf(String::isNotEmpty),
            summary = (summary ?: nested?.summary)?.trim()?.takeIf(String::isNotEmpty),
            siteName = (siteName ?: nested?.siteName)?.trim()?.takeIf(String::isNotEmpty),
            publishTime = (publishTime ?: nested?.publishTime)?.trim()?.takeIf(String::isNotEmpty),
            logoUrl = (logoUrl ?: nested?.logoUrl)?.trim()?.takeIf(String::isNotEmpty),
            startIndex = startIndex ?: nested?.startIndex,
            endIndex = endIndex ?: nested?.endIndex,
        )
    }
}

@Serializable
data class ResponseUrlCitation(
    val url: String? = null,
    val title: String? = null,
    val summary: String? = null,
    @SerialName("site_name")
    val siteName: String? = null,
    @SerialName("publish_time")
    val publishTime: String? = null,
    @SerialName("logo_url")
    val logoUrl: String? = null,
    @SerialName("start_index")
    val startIndex: Int? = null,
    @SerialName("end_index")
    val endIndex: Int? = null,
)

@Serializable
data class ResponseToolCall(
    val id: String,
    val type: String,
    val function: ResponseToolFunction,
)

@Serializable
data class ResponseToolFunction(
    val name: String,
    val arguments: String = "{}",
)

@Serializable
internal data class ChatCompletionChunk(
    val choices: List<ChunkChoice> = emptyList(),
    val usage: ResponseUsage? = null,
    val error: StreamError? = null,
)

@Serializable
internal data class StreamError(
    val code: kotlinx.serialization.json.JsonElement? = null,
    val message: String = "Unknown streaming error",
)

@Serializable
internal data class ChunkChoice(
    val delta: ChunkDelta = ChunkDelta(),
    val message: ResponseMessage? = null,
    @SerialName("finish_reason")
    val finishReason: String? = null,
)

@Serializable
internal data class ChunkDelta(
    val content: String? = null,
    @SerialName("reasoning_content")
    val reasoningContent: String? = null,
    @SerialName("tool_calls")
    val toolCalls: List<ChunkToolCallDelta>? = null,
    val annotations: List<ResponseAnnotation>? = null,
)

@Serializable
internal data class ChunkToolCallDelta(
    val index: Int = 0,
    val id: String? = null,
    val type: String? = null,
    val function: ChunkToolFunctionDelta? = null,
)

@Serializable
internal data class ChunkToolFunctionDelta(
    val name: String? = null,
    val arguments: String? = null,
)
