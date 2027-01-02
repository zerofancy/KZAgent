package com.kzagent.kagent.llm

import com.kzagent.kagent.config.ProviderConfig
import com.kzagent.kagent.config.ProviderKind
import com.kzagent.kagent.config.SecretRedactor
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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
