package com.kzagent.kagent.agent

import com.kzagent.kagent.llm.AgentMessage
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class SessionWriter(
    val sessionPath: Path,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    suspend fun append(message: AgentMessage, tokens: Int = 0) {
        writeLine(messageJson(message, tokens))
    }

    suspend fun appendContextSnapshot(history: List<AgentMessage>, tokens: Int) {
        writeLine(buildJsonObject {
            put("time", Instant.now().toString())
            put("role", "context_snapshot")
            put("context_tokens", tokens)
            put("messages", JsonArray(history.map { messageJson(it) }))
        })
    }

    private fun messageJson(message: AgentMessage, tokens: Int = 0): JsonObject =
        buildJsonObject {
            put("time", Instant.now().toString())
            put("role", message.role)
            if (tokens > 0) {
                put("context_tokens", tokens)
            }
            when (message) {
                is AgentMessage.System -> put("content", message.content)
                is AgentMessage.Summary -> put("content", message.content)
                is AgentMessage.ScopedInstruction -> {
                    put("source_path", message.sourcePath)
                    put("scope_path", message.scopePath)
                    put("content", message.content)
                }
                is AgentMessage.User -> {
                    put("content", message.content)
                    if (message.images.isNotEmpty()) {
                        put("images", JsonArray(message.images.map { image ->
                            buildJsonObject {
                                put("path", SessionAttachmentStore.toStoredPath(sessionPath, image.path))
                                put("mime_type", image.mimeType)
                                if (image.fileName.isNotBlank()) put("file_name", image.fileName)
                                if (image.sizeBytes > 0L) put("size_bytes", image.sizeBytes)
                                image.width?.let { put("width", it) }
                                image.height?.let { put("height", it) }
                            }
                        }))
                    }
                }
                is AgentMessage.BackgroundEvent -> {
                    put("event_id", message.eventId)
                    put("source", message.source)
                    put("title", message.title)
                    put("content", message.content)
                }
                is AgentMessage.Assistant -> {
                    put("content", message.content)
                    put("tool_calls", JsonArray(message.toolCalls.map {
                        buildJsonObject {
                            put("id", it.id)
                            put("name", it.name)
                            put("arguments", it.argumentsJson)
                        }
                    }))
                    message.reasoningContent?.let { put("reasoning_content", it) }
                    if (message.annotations.isNotEmpty()) {
                        put("annotations", JsonArray(message.annotations.map { citation ->
                            buildJsonObject {
                                put("type", "url_citation")
                                put("url", citation.url)
                                citation.title?.let { put("title", it) }
                                citation.summary?.let { put("summary", it) }
                                citation.siteName?.let { put("site_name", it) }
                                citation.publishTime?.let { put("publish_time", it) }
                                citation.logoUrl?.let { put("logo_url", it) }
                                citation.startIndex?.let { put("start_index", it) }
                                citation.endIndex?.let { put("end_index", it) }
                            }
                        }))
                    }
                    message.webSearchUsage?.takeIf { it.hasUsage }?.let { usage ->
                        put("web_search_usage", buildJsonObject {
                            put("tool_usage", usage.toolUsage)
                            put("page_usage", usage.pageUsage)
                        })
                    }
                }
                is AgentMessage.Tool -> {
                    put("tool_call_id", message.toolCallId)
                    put("name", message.name)
                    put("content", message.content)
                    put("is_error", message.isError)
                }
            }
        }

    private suspend fun writeLine(value: JsonObject) {
        withContext(ioDispatcher) {
            Files.writeString(
                sessionPath,
                value.toString() + "\n",
                StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND,
            )
        }
    }

    companion object {
        fun createNew(sessionsDir: Path): SessionWriter {
            Files.createDirectories(sessionsDir)
            val timestamp = DateTimeFormatter.ISO_INSTANT.format(Instant.now())
                .replace(":", "")
                .replace(".", "")
            return SessionWriter(sessionsDir.resolve("session-$timestamp.jsonl"))
        }
    }
}
