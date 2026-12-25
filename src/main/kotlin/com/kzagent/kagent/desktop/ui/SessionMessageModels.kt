package com.kzagent.kagent.desktop

import com.kzagent.kagent.llm.AgentMessage
import com.kzagent.kagent.llm.ImageAttachment
import com.kzagent.kagent.llm.UrlCitation
import com.kzagent.kagent.llm.WebSearchUsage
import com.kzagent.kagent.agent.SessionEntry
import com.kzagent.kagent.tools.AskUserTools
import com.kzagent.kagent.tools.UserQuestionAnswer
import java.net.URI
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.int
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class DisplayMessage(val role: String, val content: String, val collapsible: Boolean = false,
    val collapsed: Boolean = true, val timestampMillis: Long? = null,
    val userQuestions: UserQuestionState? = null,
    val annotations: List<UrlCitation> = emptyList(),
    val webSearchUsage: WebSearchUsage? = null,
    val images: List<ImageAttachment> = emptyList())

fun List<AgentMessage>.toDisplayMessages(): List<DisplayMessage> =
    map { it to null }.projectDisplayMessages()

fun List<SessionEntry>.toDisplayMessagesWithTimestamps(): List<DisplayMessage> =
    map { it.message to it.timestampMillis }.projectDisplayMessages()

/** Rebuild read-only question cards from existing tool calls/results, without changing JSONL or model messages. */
private fun List<Pair<AgentMessage, Long?>>.projectDisplayMessages(): List<DisplayMessage> {
    val results = mapNotNull { it.first as? AgentMessage.Tool }.associateBy { it.toolCallId }
    val cards = mutableMapOf<String, UserQuestionState>()
    for ((message, _) in this) if (message is AgentMessage.Assistant) {
        for (call in message.toolCalls.filter { it.name == "ask_user" }) {
            val questions = runCatching { AskUserTools.parseQuestions(Json.parseToJsonElement(call.argumentsJson).jsonObject) }
                .getOrNull() ?: continue
            val result = results[call.id]?.takeIf { it.name == "ask_user" && !it.isError }
            val answers = result?.let { parseQuestionAnswers(it.content, questions.size) }
            cards[call.id] = UserQuestionState("", questions, requestId = call.id,
                initialStatus = if (answers != null) UserQuestionStatus.COMPLETED else UserQuestionStatus.INTERRUPTED,
                initialAnswers = answers.orEmpty())
        }
    }
    return buildList {
        for ((message, timestamp) in this@projectDisplayMessages) when (message) {
            is AgentMessage.Assistant -> {
                message.copy(toolCalls = message.toolCalls.filter { it.id !in cards }).toDisplayMessage(timestamp)?.let(::add)
                message.toolCalls.forEach { call -> cards[call.id]?.let { state ->
                    add(DisplayMessage("user_question", "向用户提问", timestampMillis = timestamp, userQuestions = state))
                } }
            }
            is AgentMessage.Tool -> {
                if (cards[message.toolCallId]?.status != UserQuestionStatus.COMPLETED) message.toDisplayMessage(timestamp)?.let(::add)
            }
            else -> message.toDisplayMessage(timestamp)?.let(::add)
        }
    }
}

private fun parseQuestionAnswers(content: String, count: Int): List<UserQuestionAnswer>? = runCatching {
    val items = Json.parseToJsonElement(content).jsonObject["answers"] as JsonArray
    require(items.size == count)
    // Use the saved question index rather than the array order, and reject incomplete/corrupt histories.
    val indexed = items.associate { raw ->
        val item = raw.jsonObject
        val index = item.getValue("question_index").jsonPrimitive.int
        val answer = when (item.getValue("status").jsonPrimitive.content) {
            "skipped" -> null
            "answered" -> item.getValue("answer").jsonPrimitive.content.also { require(it.isNotBlank()) }
            else -> error("Invalid answer status")
        }
        index to UserQuestionAnswer(answer)
    }
    require(indexed.keys == (1..count).toSet())
    (1..count).map { indexed.getValue(it) }
}.getOrNull()

internal fun AgentMessage.toDisplayMessage(timestampMillis: Long?): DisplayMessage? = when (this) {
    is AgentMessage.User -> DisplayMessage("user", content, timestampMillis = timestampMillis, images = images)
    is AgentMessage.BackgroundEvent -> DisplayMessage(
        role = "background_event",
        content = if (title.isNotBlank()) "$title\n\n$content" else content,
        collapsible = true,
        collapsed = true,
        timestampMillis = timestampMillis,
    )
    is AgentMessage.Assistant -> when {
        !content.isNullOrBlank() -> DisplayMessage(
            role = "assistant",
            content = content,
            timestampMillis = timestampMillis,
            annotations = annotations,
            webSearchUsage = webSearchUsage?.takeIf { it.hasUsage },
        )
        toolCalls.isNotEmpty() -> DisplayMessage(
            "tool_call",
            toolCalls.joinToString("\n") { formatToolCallSummary(it.name, it.argumentsJson) },
            collapsible = true,
            timestampMillis = timestampMillis,
        )
        else -> null
    }
    is AgentMessage.Tool -> DisplayMessage(
        "tool_result",
        if (isError) "错误: $content" else content,
        collapsible = true,
        timestampMillis = timestampMillis,
    )
    is AgentMessage.System, is AgentMessage.ScopedInstruction, is AgentMessage.Summary -> null
}

internal fun formatToolCallSummary(name: String, argsJson: String): String = when (name) {
    "run_command" -> "运行命令: ${extractArg(argsJson, "command")}"
    "inspect" -> {
        val target = extractArg(argsJson, "task_id") ?: extractArg(argsJson, "output_id") ?: ""
        val mode = extractArg(argsJson, "mode") ?: "tail"
        "查看输出: $target ($mode)"
    }
    "kill" -> "终止后台命令: ${extractArg(argsJson, "task_id")}"
    "read_file" -> "读取文件: ${extractArg(argsJson, "path")}"
    "list_files" -> "查看目录: ${extractArg(argsJson, "path") ?: "."}"
    "search_text" -> "搜索: ${extractArg(argsJson, "query")}"
    "apply_patch" -> "应用文件补丁 " + extractPatchedFiles(argsJson).joinToString(", ")
    "fetch_web_page" -> "获取网页: ${extractArg(argsJson, "url")}"
    "web_search" -> "联网搜索: ${extractArg(argsJson, "query")}"
    "todo_read" -> "查看 Todo"
    "todo_write" -> {
        val count = runCatching {
            (Json.parseToJsonElement(argsJson).jsonObject["operations"] as? kotlinx.serialization.json.JsonArray)?.size
        }.getOrNull()
        if (count == null) "更新 Todo" else "更新 Todo（$count 项操作）"
    }
    "ask_user" -> "向用户提问"
    else -> "$name($argsJson)"
}

internal fun extractArg(json: String, key: String): String? = runCatching {
    Json.parseToJsonElement(json).jsonObject[key]?.jsonPrimitive?.contentOrNull
}.getOrNull()

internal fun extractPatchedFiles(argsJson: String): List<String> {
    val patch = extractArg(argsJson, "patch") ?: return listOf("(patch)")
    return patch.lineSequence().mapNotNull { line ->
        if (!line.startsWith("diff --git a/")) return@mapNotNull null
        val paths = line.removePrefix("diff --git a/")
        val separator = paths.indexOf(" b/")
        paths.takeIf { separator > 0 }?.substring(0, separator)
    }.distinct().take(20).toList().ifEmpty { listOf("(patch)") }
}

internal fun formatWebSearchUsageSummary(usage: WebSearchUsage?): String? {
    val active = usage?.takeIf { it.hasUsage } ?: return null
    return "本次联网搜索：${active.toolUsage} 次调用 / ${active.pageUsage} 页"
}

internal fun formatCitationDisplayTitle(citation: UrlCitation): String =
    citation.title?.takeIf(String::isNotBlank)
        ?: citation.siteName?.takeIf(String::isNotBlank)
        ?: citation.url

internal fun parseSafeCitationUri(rawUrl: String): URI? {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return null
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    if (scheme != "http" && scheme != "https") return null
    if (uri.host.isNullOrBlank()) return null
    return uri
}
