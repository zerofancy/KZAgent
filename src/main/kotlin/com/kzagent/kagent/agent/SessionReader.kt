package com.kzagent.kagent.agent

import com.kzagent.kagent.llm.AgentMessage
import com.kzagent.kagent.llm.ImageAttachment
import com.kzagent.kagent.llm.ModelToolCall
import com.kzagent.kagent.llm.UrlCitation
import com.kzagent.kagent.llm.WebSearchUsage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.Comparator
import java.util.stream.Collectors

data class SessionEntry(val message: AgentMessage, val timestampMillis: Long?)

class SessionReader(private val sessionsDir: Path) {
    private val json = Json { ignoreUnknownKeys = true }

    fun loadLatest(): List<AgentMessage>? {
        if (!Files.isDirectory(sessionsDir)) return null
        val files = Files.list(sessionsDir).use { stream ->
            stream
                .filter { it.toString().endsWith(".jsonl") }
                .sorted(Comparator.reverseOrder())
                .collect(Collectors.toList())
        }
        val latest = files.firstOrNull() ?: return null
        return loadFile(latest)
    }

    fun loadFile(path: Path): List<AgentMessage> {
        return loadEntries(path).map { it.message }
    }

    fun loadEntries(path: Path): List<SessionEntry> {
        val lines = Files.readAllLines(path, StandardCharsets.UTF_8)
        val history = mutableListOf<SessionEntry>()
        for (line in lines.filter { it.isNotBlank() }) {
            val obj = json.parseToJsonElement(line).jsonObject
            if (obj["role"]?.jsonPrimitive?.content == "context_snapshot") {
                history.clear()
                history += obj["messages"]?.jsonArray.orEmpty().map { messageElement ->
                    val messageObj = messageElement.jsonObject
                    SessionEntry(parseObject(messageObj, path), parseTime(messageObj))
                }
            } else {
                history += SessionEntry(parseObject(obj, path), parseTime(obj))
            }
        }
        return sanitizeEntries(history)
    }

    /**
     * Guards against corrupted or provider-malformed tool calls in persisted
     * history (e.g. MiMo has streamed tool calls whose id/function.name are
     * empty strings). Such entries must never be re-sent to the API, which
     * rejects them with HTTP 400. Also drops orphaned tool results whose
     * tool_call_id no longer matches any kept assistant tool call, keeping the
     * assistant -> tool-result pairing valid.
     */
    private fun sanitizeEntries(entries: List<SessionEntry>): List<SessionEntry> {
        val validToolCallIds = mutableSetOf<String>()
        val sanitized = mutableListOf<SessionEntry>()
        for (entry in entries) {
            when (val message = entry.message) {
                is AgentMessage.Assistant -> {
                    val keptCalls = message.toolCalls.filter {
                        it.id.isNotBlank() && it.name.isNotBlank()
                    }
                    when {
                        keptCalls.isNotEmpty() -> {
                            validToolCallIds += keptCalls.map { it.id }
                            sanitized += entry.copy(message = message.copy(toolCalls = keptCalls))
                        }
                        message.content.isNullOrBlank() -> {
                            // Neither content nor a usable tool call: nothing to send.
                        }
                        else -> sanitized += entry.copy(message = message.copy(toolCalls = emptyList()))
                    }
                }
                is AgentMessage.Tool -> {
                    if (message.toolCallId.isNotBlank() && message.toolCallId in validToolCallIds) {
                        sanitized += entry
                    }
                }
                else -> sanitized += entry
            }
        }
        return completeToolEntries(sanitized)
    }

    private fun parseObject(obj: JsonObject, sessionFile: Path): AgentMessage {
        val role = obj["role"]?.jsonPrimitive?.content
            ?: throw IllegalArgumentException("Missing role in session line.")
        return when (role) {
            "system" -> AgentMessage.System(content = obj["content"]?.jsonPrimitive?.content.orEmpty())
            "summary" -> AgentMessage.Summary(content = obj["content"]?.jsonPrimitive?.content.orEmpty())
            "project_instruction" -> AgentMessage.ScopedInstruction(
                sourcePath = obj["source_path"]?.jsonPrimitive?.content.orEmpty(),
                scopePath = obj["scope_path"]?.jsonPrimitive?.content.orEmpty(),
                content = obj["content"]?.jsonPrimitive?.content.orEmpty(),
            )
            "user" -> AgentMessage.User(
                content = obj["content"]?.jsonPrimitive?.content.orEmpty(),
                images = parseImageAttachments(obj, sessionFile),
            )
            "background_event" -> AgentMessage.BackgroundEvent(
                eventId = obj["event_id"]?.jsonPrimitive?.content.orEmpty(),
                source = obj["source"]?.jsonPrimitive?.content.orEmpty(),
                title = obj["title"]?.jsonPrimitive?.content.orEmpty(),
                content = obj["content"]?.jsonPrimitive?.content.orEmpty(),
            )
            "assistant" -> {
                val content = obj["content"]?.jsonPrimitive?.contentOrNull
                val reasoningContent = obj["reasoning_content"]?.jsonPrimitive?.contentOrNull
                val toolCalls = obj["tool_calls"]?.jsonArray?.map { tc ->
                    val tcObj = tc.jsonObject
                    ModelToolCall(
                        id = tcObj["id"]?.jsonPrimitive?.content.orEmpty(),
                        name = tcObj["name"]?.jsonPrimitive?.content.orEmpty(),
                        argumentsJson = tcObj["arguments"]?.jsonPrimitive?.content.orEmpty(),
                    )
                } ?: emptyList()
                val annotations = parseAnnotations(obj)
                val webSearchUsage = parseWebSearchUsage(obj)
                AgentMessage.Assistant(
                    content = content,
                    toolCalls = toolCalls,
                    reasoningContent = reasoningContent,
                    annotations = annotations,
                    webSearchUsage = webSearchUsage,
                )
            }
            "tool" -> AgentMessage.Tool(
                toolCallId = obj["tool_call_id"]?.jsonPrimitive?.content.orEmpty(),
                name = obj["name"]?.jsonPrimitive?.content.orEmpty(),
                content = obj["content"]?.jsonPrimitive?.content.orEmpty(),
                isError = obj["is_error"]?.jsonPrimitive?.booleanOrNull ?: false,
            )
            else -> throw IllegalArgumentException("Unknown role in session: $role")
        }
    }

    private fun parseImageAttachments(obj: JsonObject, sessionFile: Path): List<ImageAttachment> {
        val raw = runCatching { obj["images"]?.jsonArray }.getOrNull() ?: return emptyList()
        return raw.mapNotNull { element ->
            runCatching {
                val item = element.jsonObject
                val storedPath = item["path"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
                val resolvedPath = SessionAttachmentStore.resolveStoredPath(sessionFile, storedPath)
                val fileName = item["file_name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val mimeType = item["mime_type"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?.takeIf(String::isNotEmpty)
                    ?: SessionAttachmentStore.detectMimeType(fileName.ifBlank { storedPath })
                    ?: "image/png"
                ImageAttachment(
                    path = resolvedPath,
                    mimeType = mimeType,
                    fileName = fileName,
                    sizeBytes = item["size_bytes"]?.jsonPrimitive?.longOrNull ?: 0L,
                    width = item["width"]?.jsonPrimitive?.intOrNull,
                    height = item["height"]?.jsonPrimitive?.intOrNull,
                )
            }.getOrNull()
        }
    }

    private fun parseAnnotations(obj: JsonObject): List<UrlCitation> {
        val raw = runCatching { obj["annotations"]?.jsonArray }.getOrNull() ?: return emptyList()
        return raw.mapNotNull { element ->
            runCatching {
                val item = element.jsonObject
                val type = item["type"]?.jsonPrimitive?.contentOrNull
                if (type != null && type != "url_citation") return@mapNotNull null
                val nested = runCatching { item["url_citation"]?.jsonObject }.getOrNull()
                val url = (item["url"]?.jsonPrimitive?.contentOrNull
                    ?: nested?.get("url")?.jsonPrimitive?.contentOrNull)
                    ?.trim()?.takeIf(String::isNotEmpty)
                    ?: return@mapNotNull null
                UrlCitation(
                    url = url,
                    title = (item["title"]?.jsonPrimitive?.contentOrNull
                        ?: nested?.get("title")?.jsonPrimitive?.contentOrNull)?.trim()?.takeIf(String::isNotEmpty),
                    summary = (item["summary"]?.jsonPrimitive?.contentOrNull
                        ?: nested?.get("summary")?.jsonPrimitive?.contentOrNull)?.trim()?.takeIf(String::isNotEmpty),
                    siteName = (item["site_name"]?.jsonPrimitive?.contentOrNull
                        ?: nested?.get("site_name")?.jsonPrimitive?.contentOrNull)?.trim()?.takeIf(String::isNotEmpty),
                    publishTime = (item["publish_time"]?.jsonPrimitive?.contentOrNull
                        ?: nested?.get("publish_time")?.jsonPrimitive?.contentOrNull)?.trim()?.takeIf(String::isNotEmpty),
                    logoUrl = (item["logo_url"]?.jsonPrimitive?.contentOrNull
                        ?: nested?.get("logo_url")?.jsonPrimitive?.contentOrNull)?.trim()?.takeIf(String::isNotEmpty),
                    startIndex = item["start_index"]?.jsonPrimitive?.intOrNull
                        ?: nested?.get("start_index")?.jsonPrimitive?.intOrNull,
                    endIndex = item["end_index"]?.jsonPrimitive?.intOrNull
                        ?: nested?.get("end_index")?.jsonPrimitive?.intOrNull,
                )
            }.getOrNull()
        }
    }

    private fun parseWebSearchUsage(obj: JsonObject): WebSearchUsage? {
        val usageObj = runCatching { obj["web_search_usage"]?.jsonObject }.getOrNull() ?: return null
        val toolUsage = usageObj["tool_usage"]?.jsonPrimitive?.intOrNull ?: 0
        val pageUsage = usageObj["page_usage"]?.jsonPrimitive?.intOrNull ?: 0
        return WebSearchUsage(toolUsage = toolUsage, pageUsage = pageUsage).takeIf { it.hasUsage }
    }

    private fun parseTime(obj: JsonObject): Long? {
        val text = obj["time"]?.jsonPrimitive?.content ?: return null
        return runCatching { Instant.parse(text).toEpochMilli() }.getOrNull()
    }

    fun loadLatestHistory(): List<AgentMessage>? {
        return loadLatest()?.filter { it !is AgentMessage.System }
    }

    fun loadTokenCount(path: Path): Int {
        if (!Files.isRegularFile(path)) return 0
        val lines = Files.readAllLines(path, StandardCharsets.UTF_8)
        // 从后往前找最后一条有 context_tokens（或旧的 cumulative_tokens）的行
        var lastTokens = 0
        for (i in lines.indices.reversed()) {
            val line = lines[i].trim()
            if (line.isBlank()) continue
            try {
                val obj = json.parseToJsonElement(line).jsonObject
                val role = obj["role"]?.jsonPrimitive?.content.orEmpty()
                if (role != "assistant" && role != "context_snapshot") continue
                val tokens = obj["context_tokens"]?.jsonPrimitive?.content?.toIntOrNull()
                    ?: obj["cumulative_tokens"]?.jsonPrimitive?.content?.toIntOrNull()
                    ?: 0
                if (tokens > 0) return tokens
                if (lastTokens == 0) lastTokens = tokens
            } catch (_: Exception) { continue }
        }
        return lastTokens
    }
}

/** Repairs interrupted turns without repeating any operation on the external system. */
internal fun completeToolResults(messages: List<AgentMessage>): List<AgentMessage> =
    completeToolEntries(messages.map { SessionEntry(it, null) }).map { it.message }

private fun completeToolEntries(entries: List<SessionEntry>): List<SessionEntry> {
    // Keep original entries by position: equal messages may have different timestamps.
    val result = mutableListOf<SessionEntry>()
    val pending = linkedMapOf<String, ModelToolCall>()
    fun finishPending() {
        pending.values.forEach { call ->
            result += SessionEntry(AgentMessage.Tool(call.id, call.name,
                "操作中断，未记录业务结果；完成情况未知，不会自动重放。", true), null)
        }
        pending.clear()
    }
    entries.forEach { entry ->
        val message = entry.message
        if (message !is AgentMessage.Tool) finishPending()
        when (message) {
            is AgentMessage.Assistant -> {
                result += entry
                message.toolCalls.forEach { pending[it.id] = it }
            }
            is AgentMessage.Tool -> if (pending.remove(message.toolCallId) != null) result += entry
            else -> result += entry
        }
    }
    finishPending()
    return result
}
