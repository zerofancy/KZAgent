package com.kzagent.kagent.llm

import com.kzagent.kagent.config.AppConfig
import com.kzagent.kagent.config.ModelSelection
import com.kzagent.kagent.config.ProviderConfig
import com.kzagent.kagent.config.ProviderKind
import com.kzagent.kagent.config.SecretRedactor
import java.io.IOException
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

internal data class RetryPolicy(
    val maxAttempts: Int = 4,
    val initialDelayMs: Long = 500L,
    val maxDelayMs: Long = 30_000L,
    val jitterRatio: Double = 0.2,
    val nowMillis: () -> Long = System::currentTimeMillis,
    val randomDouble: () -> Double = { Random.nextDouble() },
) {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be at least 1." }
        require(initialDelayMs >= 0L) { "initialDelayMs must not be negative." }
        require(maxDelayMs >= 0L) { "maxDelayMs must not be negative." }
        require(jitterRatio in 0.0..1.0) { "jitterRatio must be between 0.0 and 1.0." }
    }

    fun delayMillisFor(attempt: Int, retryAfterMs: Long? = null): Long {
        if (retryAfterMs != null) {
            return retryAfterMs.coerceIn(0L, maxDelayMs)
        }
        val shift = (attempt - 1).coerceIn(0, 20)
        val exponential = if (initialDelayMs == 0L) 0L else {
            val factor = 1L shl shift
            if (initialDelayMs > maxDelayMs / factor) maxDelayMs else initialDelayMs * factor
        }
        val base = exponential.coerceAtMost(maxDelayMs)
        if (base == 0L || jitterRatio == 0.0) return base
        // Symmetric jitter in [-jitterRatio, +jitterRatio] reduces synchronized retries across clients.
        val delta = (randomDouble().coerceIn(0.0, 1.0) * 2.0 - 1.0) * jitterRatio
        return (base * (1.0 + delta)).roundToLong().coerceIn(0L, maxDelayMs)
    }

    companion object {
        val DEFAULT = RetryPolicy()
    }
}

class OpenAiCompatibleClient internal constructor(
    private val providerId: String,
    private val providerConfig: ProviderConfig,
    private val selection: ModelSelection,
    private val retryPolicy: RetryPolicy,
) : ChatModel, AutoCloseable {
    constructor(
        providerId: String,
        providerConfig: ProviderConfig,
        selection: ModelSelection,
    ) : this(providerId, providerConfig, selection, RetryPolicy.DEFAULT)

    private val streamClient: OkHttpClient
    private val json: Json
    // Runtime capability fallbacks so endpoints that reject stream_options or custom
    // temperature degrade cleanly once without failing the whole session.
    private val sendStreamOptions = AtomicBoolean(true)
    private val sendTemperature = AtomicBoolean(
        selection.supportsTemperature && !isFixedTemperatureModel(selection.modelId),
    )

    init {
        require(providerId == selection.provider) { "Provider and model selection must match." }
        this.json = providerJson()
        this.streamClient = createStreamOkHttpClient()
    }

    override suspend fun chat(messages: List<AgentMessage>, tools: List<JsonObject>): AssistantReply {
        // Only buffered calls are retried: callers never see partial text or execute
        // tool calls from a discarded attempt. Streaming callbacks retain one-shot semantics.
        for (attempt in 1..retryPolicy.maxAttempts) {
            try {
                return chatStreaming(messages, tools) { }
            } catch (error: ProviderApiException) {
                if (!error.retryable || attempt >= retryPolicy.maxAttempts) throw error
                currentCoroutineContext().ensureActive()
                delay(retryPolicy.delayMillisFor(attempt, error.retryAfterMs))
            } catch (error: IOException) {
                // Ensure coroutine cancellation propagates immediately instead of retrying a canceled call.
                currentCoroutineContext().ensureActive()
                if (!isRetryableNetworkError(error) || attempt >= retryPolicy.maxAttempts) throw error
                delay(retryPolicy.delayMillisFor(attempt))
            }
        }
        error("Unreachable")
    }

    override suspend fun chatStreaming(
        messages: List<AgentMessage>,
        tools: List<JsonObject>,
        onPartialContent: (String) -> Unit,
    ): AssistantReply = withContext(Dispatchers.IO) {
        val serializedMessages = messages.map {
            it.toOpenAiJson(includeReasoningContent = providerConfig.kind == ProviderKind.MIMOCODE)
        }
        val response = executeWithParameterFallback(serializedMessages, tools)

        response.use { resp ->
            val body = resp.body
            val contentBuilder = StringBuilder()
            val reasoningBuilder = StringBuilder()
            val toolCallBuilders = mutableMapOf<Int, ToolCallBuilder>()
            val citationsByUrl = linkedMapOf<String, UrlCitation>()
            var totalTokens: Int? = null
            var promptTokens: Int? = null
            var webSearchUsage: WebSearchUsage? = null

            val startedAt = System.nanoTime()
            var chunks = 0
            var finishReason: String? = null
            var sawChoice = false
            var sawDone = false
            body.source().use { source ->
                while (currentCoroutineContext().isActive) {
                    val line = source.readUtf8Line() ?: break
                    if (line.isEmpty() || line.startsWith(":") || !line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trimStart()
                    if (data.isEmpty()) continue
                    if (data == "[DONE]") {
                        sawDone = true
                        break
                    }

                    val chunk = try {
                        json.decodeFromString(ChatCompletionChunk.serializer(), data)
                    } catch (error: Exception) {
                        throw ProviderApiException(
                            "${providerConfig.name} API returned malformed streaming data.",
                            cause = error,
                        )
                    }
                    chunk.error?.let { streamError ->
                        val streamStatusCode = extractStreamErrorStatusCode(streamError.code)
                        throw ProviderApiException(
                            message = "${providerConfig.name} API streaming error: " +
                                SecretRedactor.redact(streamError.message),
                            statusCode = streamStatusCode,
                            retryable = streamStatusCode != null && isRetryableHttpStatus(streamStatusCode),
                        )
                    }

                    chunks++
                    sawChoice = sawChoice || chunk.choices.isNotEmpty()

                    chunk.usage?.let { usage ->
                        totalTokens = usage.totalTokens
                        promptTokens = usage.promptTokens
                        usage.webSearchUsage?.takeIf { it.hasUsage }?.let { webSearchUsage = it }
                    }

                    for (choice in chunk.choices) {
                        finishReason = choice.finishReason ?: finishReason
                        val delta = choice.delta
                        delta.reasoningContent?.let { reasoningBuilder.append(it) }
                        delta.content?.let { text ->
                            contentBuilder.append(text)
                            onPartialContent(text)
                        }
                        delta.toolCalls?.forEach { chunkTc ->
                            val builder = toolCallBuilders.getOrPut(chunkTc.index) { ToolCallBuilder() }
                            chunkTc.id?.let { builder.id = it }
                            chunkTc.type?.let { builder.type = it }
                            chunkTc.function?.name?.let { builder.name = it }
                            chunkTc.function?.arguments?.let { builder.argumentsBuilder.append(it) }
                        }
                        val chunkAnnotations = delta.annotations.orEmpty() + choice.message?.annotations.orEmpty()
                        chunkAnnotations.forEach { annotation ->
                            val citation = annotation.toUrlCitation() ?: return@forEach
                            val existing = citationsByUrl[citation.url]
                            citationsByUrl[citation.url] = existing?.mergeWith(citation) ?: citation
                        }
                    }
                }
            }

            currentCoroutineContext().ensureActive()
            if (!sawDone) {
                // Record metadata only; never persist prompts, response text, reasoning,
                // tool arguments, headers containing credentials, or the request body.
                val details = "status=${resp.code}, chunks=$chunks, " +
                    "contentChars=${contentBuilder.length}, reasoningChars=${reasoningBuilder.length}, " +
                    "toolCalls=${toolCallBuilders.size}, finishReason=${safeDiagnosticValue(finishReason)}, " +
                    "requestId=${safeDiagnosticValue(resp.header("x-request-id"))}, " +
                    "elapsedMs=${(System.nanoTime() - startedAt) / 1_000_000}"
                val message = "${providerConfig.name} API streaming response ended before [DONE]. $details"
                recordStreamFailure(message)
                throw ProviderApiException(
                    message,
                    statusCode = resp.code,
                    retryable = resp.code == 200 &&
                        resp.header("Content-Type").orEmpty().startsWith("text/event-stream"),
                )
            }
            if (!sawChoice) {
                throw ProviderApiException("${providerConfig.name} API streaming response contained no choices.")
            }

            val toolCalls = toolCallBuilders.entries
                .sortedBy { it.key }
                .map { it.value }
                // MiMo has streamed tool calls whose id/function.name are empty
                // strings. They are unusable and must not be persisted: re-sending
                // them makes the API reject the request with HTTP 400.
                .filter { !it.id.isNullOrBlank() && !it.name.isNullOrBlank() }
                .map { builder ->
                    ModelToolCall(
                        id = builder.id!!,
                        name = builder.name!!,
                        argumentsJson = builder.argumentsBuilder.toString(),
                    )
                }

            AssistantReply(
                content = contentBuilder.toString().takeIf { it.isNotBlank() },
                toolCalls = toolCalls,
                reasoningContent = reasoningBuilder.toString().takeIf { it.isNotBlank() },
                totalTokens = totalTokens,
                promptTokens = promptTokens,
                annotations = citationsByUrl.values.toList(),
                webSearchUsage = webSearchUsage,
            )
        }
    }

    private suspend fun executeWithParameterFallback(
        serializedMessages: List<JsonObject>,
        tools: List<JsonObject>,
    ): Response {
        while (true) {
            val useStreamOptions = sendStreamOptions.get()
            val useTemperature = sendTemperature.get()
            val requestBody = json.encodeToString(
                ChatCompletionRequest.serializer(),
                ChatCompletionRequest(
                    model = selection.modelId,
                    temperature = DEFAULT_TEMPERATURE.takeIf { useTemperature },
                    messages = serializedMessages,
                    tools = tools.takeIf { it.isNotEmpty() },
                    toolChoice = "auto".takeIf { tools.isNotEmpty() && selection.supportsToolChoice },
                    stream = true,
                    streamOptions = StreamOptions(includeUsage = true).takeIf { useStreamOptions },
                ),
            )
            val request = Request.Builder()
                .url("${providerConfig.baseUrl.trimEnd('/')}/chat/completions")
                .header("Authorization", "Bearer ${providerConfig.apiKey}")
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .post(requestBody.toRequestBody("application/json".toMediaType()))
                .build()

            val response = execute(request)
            if (response.isSuccessful) return response

            val statusCode = response.code
            val retryAfterHeader = response.header("Retry-After")
            val errorBody = response.body.let { body ->
                val source = body.source()
                source.request(MAX_ERROR_BODY_BYTES + 1L)
                val truncated = source.buffer.size > MAX_ERROR_BODY_BYTES
                val text = source.readUtf8(min(source.buffer.size, MAX_ERROR_BODY_BYTES.toLong()))
                if (truncated) "$text\n...[truncated]" else text
            }
            response.close()

            if (statusCode == 400) {
                var downgraded = false
                if (useStreamOptions && isUnsupportedParameterError(errorBody, "stream_options")) {
                    sendStreamOptions.set(false)
                    downgraded = true
                }
                if (useTemperature && isUnsupportedParameterError(errorBody, "temperature")) {
                    sendTemperature.set(false)
                    downgraded = true
                }
                if (downgraded) {
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }

            throw ProviderApiException(
                message = formatProviderHttpError(providerConfig, statusCode, errorBody),
                statusCode = statusCode,
                retryable = isRetryableHttpStatus(statusCode),
                retryAfterMs = parseRetryAfterMillis(retryAfterHeader, retryPolicy.nowMillis()),
            )
        }
    }

    private suspend fun execute(request: Request): Response = suspendCancellableCoroutine { continuation ->
        val call = streamClient.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!continuation.isCancelled) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response)
            }
        })
    }

    private fun createStreamOkHttpClient(): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(Duration.ofSeconds(30))
            .readTimeout(Duration.ofSeconds(300))
            .writeTimeout(Duration.ofSeconds(300))
            .callTimeout(Duration.ofSeconds(600))
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()

    override fun close() {
        streamClient.closeResources()
    }

    private class ToolCallBuilder {
        var id: String? = null
        var type: String? = null
        var name: String? = null
        val argumentsBuilder = StringBuilder()
    }

    private companion object {
        const val MAX_ERROR_BODY_BYTES = 16 * 1024
        const val DEFAULT_TEMPERATURE = 0.2
    }
}

/** Source-compatible wrapper retained while callers migrate to the provider-neutral client. */
class DeepSeekClient private constructor(
    private val delegate: OpenAiCompatibleClient,
) : ChatModel by delegate, AutoCloseable by delegate {
    constructor(config: AppConfig) : this(
        OpenAiCompatibleClient(
            providerId = "deepseek",
            providerConfig = requireNotNull(config.deepSeek) { "DeepSeek is not configured." },
            selection = if (config.defaultModel.provider == "deepseek") {
                config.defaultModel
            } else {
                ModelSelection("deepseek", AppConfig.DEFAULT_MODEL, config.contextWindowSize)
            },
        ),
    )

    internal constructor(config: AppConfig, retryPolicy: RetryPolicy) : this(
        OpenAiCompatibleClient(
            providerId = "deepseek",
            providerConfig = requireNotNull(config.deepSeek) { "DeepSeek is not configured." },
            selection = if (config.defaultModel.provider == "deepseek") {
                config.defaultModel
            } else {
                ModelSelection("deepseek", AppConfig.DEFAULT_MODEL, config.contextWindowSize)
            },
            retryPolicy = retryPolicy,
        ),
    )
}

internal fun AgentMessage.toOpenAiJson(includeReasoningContent: Boolean = false): JsonObject = buildJsonObject {
    put(
        "role",
        when (this@toOpenAiJson) {
            is AgentMessage.Summary, is AgentMessage.ScopedInstruction -> "system"
            is AgentMessage.BackgroundEvent -> "user"
            else -> role
        },
    )
    when (this@toOpenAiJson) {
        is AgentMessage.System -> put("content", content)
        is AgentMessage.Summary -> put("content", "## Conversation summary\n$content")
        is AgentMessage.ScopedInstruction -> put(
            "content",
            buildString {
                appendLine("## Directory-scoped project instructions")
                appendLine("Source: $sourcePath")
                appendLine("Applies to: $scopePath")
                appendLine()
                append(content)
            },
        )
        is AgentMessage.User -> {
            if (images.isEmpty()) {
                put("content", content)
            } else {
                put(
                    "content",
                    buildJsonArray {
                        if (content.isNotBlank()) {
                            add(
                                buildJsonObject {
                                    put("type", "text")
                                    put("text", content)
                                },
                            )
                        }
                        for (image in images) {
                            val dataUrl = com.kzagent.kagent.agent.SessionAttachmentStore.readAsDataUrl(image)
                            if (dataUrl != null) {
                                add(
                                    buildJsonObject {
                                        put("type", "image_url")
                                        put(
                                            "image_url",
                                            buildJsonObject {
                                                put("url", dataUrl)
                                            },
                                        )
                                    },
                                )
                            } else {
                                val label = image.fileName.ifBlank { image.path }
                                add(
                                    buildJsonObject {
                                        put("type", "text")
                                        put("text", "[Image unavailable: $label]")
                                    },
                                )
                            }
                        }
                    },
                )
            }
        }
        is AgentMessage.BackgroundEvent -> put(
            "content",
            buildString {
                appendLine("[Background Event: $title]")
                append(content)
            },
        )
        is AgentMessage.Assistant -> {
            put("content", content)
            // annotations and webSearchUsage are provider retrieval metadata and must not be sent back.
            if (includeReasoningContent) {
                reasoningContent?.takeIf { it.isNotBlank() }?.let {
                    put("reasoning_content", it)
                }
            }
            if (toolCalls.isNotEmpty()) {
                put(
                    "tool_calls",
                    buildJsonArray {
                        for (toolCall in toolCalls) {
                            add(
                                buildJsonObject {
                                    put("id", toolCall.id)
                                    put("type", "function")
                                    put(
                                        "function",
                                        buildJsonObject {
                                            put("name", toolCall.name)
                                            put("arguments", toolCall.argumentsJson)
                                        },
                                    )
                                },
                            )
                        }
                    },
                )
            }
        }
        is AgentMessage.Tool -> {
            put("tool_call_id", toolCallId)
            put("name", name)
            put("content", content)
        }
    }
}

internal fun mimoWebSearchToolDefinition(
    maxKeyword: Int = DEFAULT_MIMO_WEB_SEARCH_MAX_KEYWORD,
    limit: Int = DEFAULT_MIMO_WEB_SEARCH_LIMIT,
    forceSearch: Boolean = true,
): JsonObject = buildJsonObject {
    put("type", MIMO_WEB_SEARCH_TOOL_TYPE)
    put("force_search", forceSearch)
    put("max_keyword", maxKeyword.coerceIn(1, 5))
    put("limit", limit.coerceIn(1, 5))
}

internal fun formatProviderHttpError(
    providerConfig: ProviderConfig,
    statusCode: Int,
    errorBody: String,
): String {
    val redactedBody = errorBody.takeIf(String::isNotBlank)?.let(SecretRedactor::redact)
    if (
        providerConfig.kind == ProviderKind.MIMOCODE &&
        statusCode == 400 &&
        errorBody.contains(MIMO_WEB_SEARCH_DISABLED_MARKER, ignoreCase = true)
    ) {
        return buildString {
            append("${providerConfig.name} 联网搜索插件未开通（HTTP 400）：")
            append("调用 web_search 需要先在 MiMo 控制台开通 Web Search 插件（")
            append(MIMO_PLUGIN_CONSOLE_URL)
            append("，按调用次数独立计费）。")
            if (redactedBody != null) {
                append("原始响应：")
                append(redactedBody)
            }
        }
    }
    return "${providerConfig.name} API HTTP $statusCode" +
        redactedBody?.let { ": $it" }.orEmpty()
}

internal const val MIMO_WEB_SEARCH_TOOL_TYPE = "web_search"
internal const val MIMO_PLUGIN_CONSOLE_URL = "https://mimo.mi.com/platform/console/plugin"
internal const val DEFAULT_MIMO_WEB_SEARCH_MAX_KEYWORD = 3
internal const val DEFAULT_MIMO_WEB_SEARCH_LIMIT = 3
private const val MIMO_WEB_SEARCH_DISABLED_MARKER = "webSearchEnabled is false"

internal fun AgentMessage.toDeepSeekJson(): JsonObject = toOpenAiJson()

class ProviderApiException(
    message: String,
    val statusCode: Int? = null,
    cause: Throwable? = null,
    val retryable: Boolean = false,
    val retryAfterMs: Long? = null,
) : RuntimeException(message, cause)

typealias DeepSeekException = ProviderApiException

internal fun isRetryableHttpStatus(statusCode: Int): Boolean =
    statusCode == 408 ||
        statusCode == 429 ||
        statusCode == 500 ||
        statusCode == 502 ||
        statusCode == 503 ||
        statusCode == 504 ||
        statusCode == 529

internal fun isRetryableNetworkError(error: IOException): Boolean =
    error !is SSLException

internal fun extractStreamErrorStatusCode(code: kotlinx.serialization.json.JsonElement?): Int? =
    (code as? JsonPrimitive)?.let { primitive ->
        primitive.intOrNull ?: primitive.contentOrNull?.trim()?.toIntOrNull()
    }

internal fun parseRetryAfterMillis(
    headerValue: String?,
    nowMillis: Long = System.currentTimeMillis(),
): Long? {
    val trimmed = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    trimmed.toLongOrNull()?.let { seconds ->
        if (seconds < 0L) return null
        return seconds.coerceAtMost(Long.MAX_VALUE / 1000L) * 1000L
    }
    return runCatching {
        val targetMillis = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME)
            .toInstant()
            .toEpochMilli()
        (targetMillis - nowMillis).coerceAtLeast(0L)
    }.getOrNull()
}

private val FIXED_TEMPERATURE_MODEL_PATTERN = Regex("^o[134]($|[-._])")

internal fun isFixedTemperatureModel(modelId: String): Boolean {
    val bareName = modelId.trim()
        .substringAfterLast('/')
        .substringBefore(':')
        .lowercase()
    return FIXED_TEMPERATURE_MODEL_PATTERN.containsMatchIn(bareName)
}

private val UNSUPPORTED_PARAMETER_MARKERS = listOf(
    "unsupported",
    "not supported",
    "does not support",
    "unknown",
    "unrecognized",
    "extra_forbidden",
    "unexpected",
    "invalid",
    "only the default",
    "cannot be set",
    "not allowed",
    "forbidden",
)

internal fun isUnsupportedParameterError(errorBody: String, parameterName: String): Boolean {
    if (errorBody.isBlank()) return false
    if (!errorBody.contains(parameterName, ignoreCase = true)) return false
    return UNSUPPORTED_PARAMETER_MARKERS.any { marker ->
        errorBody.contains(marker, ignoreCase = true)
    }
}

private fun providerJson(): Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

private fun safeDiagnosticValue(value: String?): String =
    SecretRedactor.redact(value.orEmpty()).take(128).replace(Regex("[^a-zA-Z0-9_.:-]"), "_")
        .ifEmpty { "unknown" }

private fun recordStreamFailure(message: String) {
    // Logging failures must not replace the model error.
    runCatching {
        val path = com.kzagent.kagent.config.AppDataDir.appDir().resolve("provider-stream.log")
        java.nio.file.Files.createDirectories(path.parent)
        java.nio.file.Files.writeString(
            path,
            "${java.time.Instant.now()} ${SecretRedactor.redact(message)}\n",
            java.nio.file.StandardOpenOption.CREATE,
            java.nio.file.StandardOpenOption.APPEND,
        )
    }
}
