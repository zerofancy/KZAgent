package com.kzagent.kagent.tools

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

object ToolOutputFiles {
    fun forSession(sessionFile: Path): Path =
        sessionFile.resolveSibling("${sessionFile.fileName}.outputs")
}

enum class InspectMode {
    TAIL,
    RANGE,
    SEARCH,
}

data class StoredOutputMetadata(
    val id: String,
    val toolName: String,
    val path: Path,
    val totalBytes: Long,
    val truncatedOnDisk: Boolean,
)

data class OutputInspectResult(
    val id: String,
    val mode: InspectMode,
    val totalLines: Int,
    val totalBytes: Long,
    val truncatedOnDisk: Boolean,
    val content: String,
    val matchCount: Int? = null,
)

/**
 * 子进程输出编码解码器：先严格按 UTF-8 解码，遇到非法字节序列再回退到平台默认 charset 与常见中文代码页。
 */
object ProcessOutputDecoder {
    fun decode(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        decodeStrict(bytes, StandardCharsets.UTF_8)?.let { return it }
        val candidates = buildList {
            add(Charset.defaultCharset().name())
            addAll(listOf("gb18030", "gbk", "ms936"))
        }
        for (name in candidates) {
            val charset = runCatching { Charset.forName(name) }.getOrNull() ?: continue
            decodeStrict(bytes, charset)?.let { return it }
        }
        return String(bytes, StandardCharsets.ISO_8859_1)
    }

    private fun decodeStrict(bytes: ByteArray, charset: Charset): String? =
        runCatching {
            val decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        }.getOrNull()
}

/**
 * 写入单个落盘输出文件的受限流，防止死循环或海量输出写满磁盘。
 */
class SpoolWriter internal constructor(
    val id: String,
    val path: Path,
    private val maxBytes: Long,
) : AutoCloseable {
    private val writtenBytes = AtomicLong(0L)
    @Volatile
    var truncatedOnDisk: Boolean = false
        private set
    private val outputStream: OutputStream
    private val lock = Any()
    @Volatile
    private var closed = false

    init {
        path.parent?.let { Files.createDirectories(it) }
        outputStream = BufferedOutputStream(
            Files.newOutputStream(
                path,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE,
            ),
        )
    }

    val totalBytes: Long get() = writtenBytes.get()

    fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
        if (length <= 0) return
        synchronized(lock) {
            if (closed) return
            val current = writtenBytes.get()
            if (current >= maxBytes) {
                truncatedOnDisk = true
                return
            }
            val remaining = maxBytes - current
            val toWrite = minOf(length.toLong(), remaining).toInt()
            if (toWrite > 0) {
                outputStream.write(bytes, offset, toWrite)
                outputStream.flush()
                writtenBytes.addAndGet(toWrite.toLong())
            }
            if (toWrite < length) {
                truncatedOnDisk = true
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            runCatching { outputStream.flush() }
            runCatching { outputStream.close() }
        }
    }
}

/**
 * 会话级工具输出落盘存储，支持超限工具输出落盘、命令实时输出落盘与按需检索（tail / range / search）。
 */
class ToolOutputStore(
    val directory: Path,
    val maxSpoolBytes: Long = DEFAULT_MAX_SPOOL_BYTES,
) {
    private val sequence = AtomicInteger(0)
    private val entries = ConcurrentHashMap<String, OutputRecord>()

    private data class OutputRecord(
        val id: String,
        val toolName: String,
        val path: Path,
        val writer: SpoolWriter? = null,
        val fixedBytes: Long = 0L,
        val fixedTruncatedOnDisk: Boolean = false,
    ) {
        fun metadata(): StoredOutputMetadata = StoredOutputMetadata(
            id = id,
            toolName = toolName,
            path = path,
            totalBytes = writer?.totalBytes ?: fixedBytes,
            truncatedOnDisk = writer?.truncatedOnDisk ?: fixedTruncatedOnDisk,
        )
    }

    fun storeText(toolName: String, content: String, customId: String? = null): StoredOutputMetadata {
        val id = customId ?: "out-${sequence.incrementAndGet()}"
        val path = resolveOutputPath(id)
        val rawBytes = content.toByteArray(StandardCharsets.UTF_8)
        val truncatedOnDisk = rawBytes.size.toLong() > maxSpoolBytes
        val bytesToWrite = if (truncatedOnDisk) rawBytes.copyOf(maxSpoolBytes.toInt()) else rawBytes
        path.parent?.let { Files.createDirectories(it) }
        Files.write(
            path,
            bytesToWrite,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
        )
        val record = OutputRecord(
            id = id,
            toolName = toolName,
            path = path,
            fixedBytes = bytesToWrite.size.toLong(),
            fixedTruncatedOnDisk = truncatedOnDisk,
        )
        entries[id] = record
        return record.metadata()
    }

    fun openStream(toolName: String, customId: String? = null): SpoolWriter {
        val id = customId ?: "out-${sequence.incrementAndGet()}"
        val path = resolveOutputPath(id)
        val writer = SpoolWriter(id = id, path = path, maxBytes = maxSpoolBytes)
        entries[id] = OutputRecord(
            id = id,
            toolName = toolName,
            path = path,
            writer = writer,
        )
        return writer
    }

    fun metadata(id: String): StoredOutputMetadata? {
        entries[id]?.let { return it.metadata() }
        val sanitized = sanitizeId(id) ?: return null
        val path = directory.resolve("$sanitized.log")
        if (!Files.isRegularFile(path)) return null
        return StoredOutputMetadata(
            id = sanitized,
            toolName = "stored_output",
            path = path,
            totalBytes = runCatching { Files.size(path) }.getOrDefault(0L),
            truncatedOnDisk = false,
        )
    }

    fun readDecodedText(id: String): String? {
        val meta = metadata(id) ?: return null
        if (!Files.isRegularFile(meta.path)) return ""
        val bytes = Files.readAllBytes(meta.path)
        return ProcessOutputDecoder.decode(bytes)
    }

    fun inspect(
        id: String,
        mode: InspectMode = InspectMode.TAIL,
        startLine: Int = 1,
        limit: Int = DEFAULT_INSPECT_LINES,
        query: String? = null,
        regex: Boolean = false,
        contextLines: Int = DEFAULT_SEARCH_CONTEXT_LINES,
    ): OutputInspectResult {
        val meta = metadata(id) ?: throw IllegalArgumentException("Unknown output or task id: $id")
        val text = if (Files.isRegularFile(meta.path)) {
            ProcessOutputDecoder.decode(Files.readAllBytes(meta.path))
        } else {
            ""
        }
        val lines = splitLines(text)
        val clampedLimit = limit.coerceIn(1, MAX_INSPECT_LINES)
        val clampedContext = contextLines.coerceIn(0, MAX_SEARCH_CONTEXT_LINES)

        return when (mode) {
            InspectMode.TAIL -> {
                if (lines.isEmpty()) {
                    OutputInspectResult(
                        id = meta.id,
                        mode = mode,
                        totalLines = 0,
                        totalBytes = meta.totalBytes,
                        truncatedOnDisk = meta.truncatedOnDisk,
                        content = "(empty output)",
                    )
                } else {
                    val startIndex = (lines.size - clampedLimit).coerceAtLeast(0)
                    val selected = (startIndex until lines.size).joinToString("\n") { idx ->
                        "${idx + 1}: ${lines[idx]}"
                    }
                    OutputInspectResult(
                        id = meta.id,
                        mode = mode,
                        totalLines = lines.size,
                        totalBytes = meta.totalBytes,
                        truncatedOnDisk = meta.truncatedOnDisk,
                        content = selected,
                    )
                }
            }

            InspectMode.RANGE -> {
                require(startLine >= 1) { "start_line must be at least 1." }
                val startIndex = startLine - 1
                if (lines.isEmpty() || startIndex >= lines.size) {
                    OutputInspectResult(
                        id = meta.id,
                        mode = mode,
                        totalLines = lines.size,
                        totalBytes = meta.totalBytes,
                        truncatedOnDisk = meta.truncatedOnDisk,
                        content = "(no lines in requested range; total lines: ${lines.size})",
                    )
                } else {
                    val endExclusive = (startIndex + clampedLimit).coerceAtMost(lines.size)
                    val selected = (startIndex until endExclusive).joinToString("\n") { idx ->
                        "${idx + 1}: ${lines[idx]}"
                    }
                    OutputInspectResult(
                        id = meta.id,
                        mode = mode,
                        totalLines = lines.size,
                        totalBytes = meta.totalBytes,
                        truncatedOnDisk = meta.truncatedOnDisk,
                        content = selected,
                    )
                }
            }

            InspectMode.SEARCH -> {
                val patternText = query?.takeIf { it.isNotEmpty() }
                    ?: throw IllegalArgumentException("query is required when mode is 'search'.")
                val matcher: (String) -> Boolean = if (regex) {
                    val compiled = try {
                        Regex(patternText, RegexOption.IGNORE_CASE)
                    } catch (error: Exception) {
                        throw IllegalArgumentException("Invalid regex pattern: ${error.message}")
                    }
                    { line -> compiled.containsMatchIn(line) }
                } else {
                    { line -> line.contains(patternText, ignoreCase = true) }
                }
                val matchIndices = lines.indices.filter { matcher(lines[it]) }
                if (matchIndices.isEmpty()) {
                    OutputInspectResult(
                        id = meta.id,
                        mode = mode,
                        totalLines = lines.size,
                        totalBytes = meta.totalBytes,
                        truncatedOnDisk = meta.truncatedOnDisk,
                        content = "(no matches for '$patternText')",
                        matchCount = 0,
                    )
                } else {
                    val shownIndices = linkedSetOf<Int>()
                    var collectedMatches = 0
                    for (matchIndex in matchIndices) {
                        if (collectedMatches >= clampedLimit) break
                        collectedMatches++
                        val from = (matchIndex - clampedContext).coerceAtLeast(0)
                        val to = (matchIndex + clampedContext).coerceAtMost(lines.lastIndex)
                        for (idx in from..to) shownIndices.add(idx)
                    }
                    val sorted = shownIndices.sorted()
                    val rendered = buildString {
                        var prev = -2
                        for (idx in sorted) {
                            if (prev >= 0 && idx > prev + 1) appendLine("---")
                            val marker = if (matcher(lines[idx])) ">" else " "
                            appendLine("${idx + 1}$marker ${lines[idx]}")
                            prev = idx
                        }
                    }.trimEnd()
                    OutputInspectResult(
                        id = meta.id,
                        mode = mode,
                        totalLines = lines.size,
                        totalBytes = meta.totalBytes,
                        truncatedOnDisk = meta.truncatedOnDisk,
                        content = rendered,
                        matchCount = matchIndices.size,
                    )
                }
            }
        }
    }

    private fun resolveOutputPath(id: String): Path {
        val sanitized = sanitizeId(id) ?: throw IllegalArgumentException("Invalid output id: $id")
        return directory.resolve("$sanitized.log")
    }

    companion object {
        const val DEFAULT_MAX_SPOOL_BYTES: Long = 16L * 1024 * 1024
        const val DEFAULT_INSPECT_LINES: Int = 100
        const val MAX_INSPECT_LINES: Int = 500
        const val DEFAULT_SEARCH_CONTEXT_LINES: Int = 2
        const val MAX_SEARCH_CONTEXT_LINES: Int = 10

        internal fun sanitizeId(id: String): String? {
            val trimmed = id.trim()
            if (trimmed.isEmpty() || trimmed.length > 64) return null
            if (!trimmed.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return null
            return trimmed
        }

        internal fun splitLines(text: String): List<String> {
            if (text.isEmpty()) return emptyList()
            val normalized = text.replace("\r\n", "\n").replace("\r", "\n")
            val raw = normalized.split("\n")
            return if (raw.lastOrNull()?.isEmpty() == true) raw.dropLast(1) else raw
        }
    }
}

/**
 * 统一工具输出截断守卫：在任意工具返回结果写入对话历史前生效。
 *
 * 截断阈值默认约 10,000 tokens（约 30,000 字符），并按模型上下文窗口的 15% 动态封顶，
 * 采用 Head (30%) + Tail (70%) 保留策略以优先保留尾部报错与摘要，并将完整输出落盘以便按需 inspect。
 */
class ToolOutputGuard(
    private val outputStore: ToolOutputStore? = null,
    contextWindowSize: Int = 1_000_000,
    maxOutputTokens: Int = DEFAULT_MAX_OUTPUT_TOKENS,
) {
    val maxOutputChars: Int = computeMaxOutputChars(contextWindowSize, maxOutputTokens)

    fun guard(toolName: String, result: ToolResult, existingOutputId: String? = null): ToolResult {
        if (result.content.length <= maxOutputChars) return result
        val storedId = existingOutputId ?: outputStore?.storeText(toolName, result.content)?.id
        val truncated = truncateHeadTail(
            content = result.content,
            maxChars = maxOutputChars,
            referenceId = storedId,
            isTaskId = existingOutputId != null,
        )
        return result.copy(content = truncated)
    }

    companion object {
        const val DEFAULT_MAX_OUTPUT_TOKENS: Int = 10_000
        private const val CHARS_PER_TOKEN = 3
        private const val MIN_OUTPUT_CHARS = 2_000
        private const val MAX_CONTEXT_WINDOW_PERCENT = 15

        fun computeMaxOutputChars(
            contextWindowSize: Int,
            maxOutputTokens: Int = DEFAULT_MAX_OUTPUT_TOKENS,
        ): Int {
            val windowCapTokens = ((contextWindowSize.toLong() * MAX_CONTEXT_WINDOW_PERCENT) / 100L)
                .coerceAtLeast(1L)
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
            val effectiveTokens = minOf(maxOutputTokens, windowCapTokens)
            return (effectiveTokens.toLong() * CHARS_PER_TOKEN)
                .coerceAtLeast(MIN_OUTPUT_CHARS.toLong())
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
        }

        fun truncateHeadTail(
            content: String,
            maxChars: Int,
            referenceId: String? = null,
            isTaskId: Boolean = false,
        ): String {
            if (content.length <= maxChars) return content
            val totalLines = ToolOutputStore.splitLines(content).size
            val hint = if (referenceId != null) {
                val idParam = if (isTaskId) "task_id=\"$referenceId\"" else "output_id=\"$referenceId\""
                "\n\n... [output truncated: total ${content.length} chars, $totalLines lines; full output saved as $referenceId. " +
                    "Use inspect($idParam, mode=\"tail\"|\"range\"|\"search\") to read specific sections] ...\n\n"
            } else {
                "\n\n... [output truncated: total ${content.length} chars, $totalLines lines] ...\n\n"
            }
            val budget = (maxChars - hint.length).coerceAtLeast(200)
            val headChars = (budget * 30) / 100
            val tailChars = budget - headChars
            val head = content.take(headChars).trimEnd()
            val tail = content.takeLast(tailChars).trimStart()
            return head + hint + tail
        }
    }
}
