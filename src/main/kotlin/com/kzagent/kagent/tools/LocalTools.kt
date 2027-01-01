package com.kzagent.kagent.tools

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.stream.Collectors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

class LocalTools(
    private val pathGuard: PathGuard,
    private val approvalPolicy: ApprovalPolicy,
    private val maxToolOutputChars: Int = 48_000,
    private val sensitivePathProtection: Boolean = false,
    private val webPageService: WebPageService? = null,
    private val outputStore: ToolOutputStore? = null,
    private val commandTaskManager: CommandTaskManager? = null,
) {
    private val fallbackOutputStore: ToolOutputStore by lazy {
        outputStore ?: ToolOutputStore(Files.createTempDirectory("kzagent-tool-outputs"))
    }

    private val effectiveCommandTaskManager: CommandTaskManager by lazy {
        commandTaskManager ?: CommandTaskManager(
            workspace = pathGuard.root,
            outputStore = fallbackOutputStore,
        )
    }

    private val ownsCommandTaskManager: Boolean
        get() = commandTaskManager == null

    fun registry(): ToolRegistry = ToolRegistry(
        buildList {
            addAll(
                listOf(
                    listFilesTool(),
                    readFileTool(),
                    searchTextTool(),
                    applyPatchTool(),
                    runCommandTool(),
                    inspectTool(),
                    killTool(),
                ),
            )
            webPageService?.let { add(fetchWebPageTool(it)) }
        },
    )

    private fun fetchWebPageTool(service: WebPageService): ToolDefinition = ToolDefinition(
        name = "fetch_web_page",
        description = "Fetch and extract the main content of a public static HTTP(S) page. Returns metadata, Markdown content, and key links; it cannot execute JavaScript, authenticate, or access private networks.",
        parameters = objectSchema(
            properties = mapOf(
                "url" to stringSchema("Complete public http:// or https:// URL to fetch."),
            ),
            required = listOf("url"),
        ),
        requiresApproval = false,
        cost = 5,
    ) { args ->
        service.fetch(args.requiredString("url"))
    }

    private fun listFilesTool(): ToolDefinition = ToolDefinition(
        name = "list_files",
        description = "List files under a workspace path. Use this to inspect project structure.",
        parameters = objectSchema(
            properties = mapOf(
                "path" to stringSchema("Workspace-relative path. Defaults to current workspace."),
                "max_depth" to intSchema("Maximum directory depth, 1 to 8. Defaults to 3."),
            ),
            required = emptyList(),
        ),
        requiresApproval = false,
        cost = 1,
    ) { args ->
        safeToolResult {
            withContext(Dispatchers.IO) {
                val start = pathGuard.resolveExisting(args.string("path") ?: ".")
                val maxDepth = (args.int("max_depth") ?: 3).coerceIn(1, 8)
                if (!Files.isDirectory(start)) {
                    throw IllegalArgumentException("Path is not a directory: ${pathGuard.display(start)}")
                }

                val lines = Files.walk(start, maxDepth).use { stream ->
                    stream
                        .filter { it != start }
                        .filter { !isIgnoredPath(it) }
                        .sorted()
                        .limit(500)
                        .map { path ->
                            val suffix = if (Files.isDirectory(path)) "/" else ""
                            pathGuard.display(path) + suffix
                        }
                        .collect(Collectors.toList())
                }
                ToolResult.ok(truncate(lines.joinToString("\n").ifBlank { "(empty)" }))
            }
        }
    }

    private fun readFileTool(): ToolDefinition = ToolDefinition(
        name = "read_file",
        description = "Read a bounded range from a text file. Workspace files are read directly; external or protected sensitive files use the configured approval mode.",
        parameters = objectSchema(
            properties = mapOf(
                "path" to stringSchema("Workspace-relative file path."),
                "start_line" to intSchema("1-based start line. Defaults to 1."),
                "max_lines" to intSchema("Maximum lines to read (no hard cap; output truncated by character limit). Defaults to 200."),
            ),
            required = listOf("path"),
        ),
        requiresApproval = false,
        cost = 1,
    ) { args ->
        safeToolResult {
            val startLine = args.int("start_line") ?: 1
            val maxLines = args.int("max_lines") ?: 200
            require(startLine >= 1) { "start_line must be at least 1." }
            require(maxLines >= 1) { "max_lines must be at least 1." }
            val resolved = withContext(Dispatchers.IO) {
                pathGuard.resolveReadableExistingFile(args.requiredString("path")).also {
                    rejectLargeFile(it.path)
                }
            }
            val path = resolved.path
            val sensitive = sensitivePathProtection && isSensitivePath(path)
            var approvalSource: ApprovalSource? = null
            if (!resolved.insideWorkspace || sensitive) {
                val reasons = buildList {
                    if (!resolved.insideWorkspace) add("目标文件位于工作区外")
                    if (sensitive) add("目标是受保护的敏感文件")
                }
                val approval = approvalPolicy.approve(
                    ApprovalRequest.ExternalFileRead(
                        path = path,
                        startLine = startLine,
                        maxLines = maxLines,
                        outsideWorkspace = !resolved.insideWorkspace,
                        sensitive = sensitive,
                        workspace = pathGuard.root,
                        risk = RiskAssessment(reasons),
                    ),
                )
                approvalSource = approval.source
                if (!approval.allowed) {
                    return@safeToolResult ToolResult.error(
                        approval.denialMessage("read_file"),
                        approval.source,
                    )
                }
            }
            val lines = withContext(Dispatchers.IO) { readTextLines(path) }
            val selected = lines.drop(startLine - 1).take(maxLines)
            val numbered = selected.mapIndexed { index, line -> "${startLine + index}: $line" }
            ToolResult.ok(
                truncate(
                    if (numbered.isEmpty()) {
                        "(no lines in requested range)"
                    } else {
                        numbered.joinToString("\n")
                    },
                ),
                // External paths must never participate in scoped AGENTS.md discovery.
                readPaths = if (resolved.insideWorkspace) listOf(path) else emptyList(),
                approvalSource = approvalSource,
            )
        }
    }

    private fun searchTextTool(): ToolDefinition = ToolDefinition(
        name = "search_text",
        description = "Search text files in the workspace for a case-insensitive substring.",
        parameters = objectSchema(
            properties = mapOf(
                "query" to stringSchema("Text to search for."),
                "path" to stringSchema("Workspace-relative directory or file. Defaults to current workspace."),
                "max_results" to intSchema("Maximum matches, 1 to 200. Defaults to 50."),
            ),
            required = listOf("query"),
        ),
        requiresApproval = false,
        cost = 1,
    ) { args ->
        safeToolResult {
            withContext(Dispatchers.IO) {
                val query = args.requiredString("query")
                val start = pathGuard.resolveExisting(args.string("path") ?: ".")
                val maxResults = (args.int("max_results") ?: 50).coerceIn(1, 200)
                val files = if (Files.isRegularFile(start)) {
                    rejectSensitivePath(start)
                    listOf(start)
                } else {
                    Files.walk(start, 12).use { stream ->
                        stream
                            .filter { Files.isRegularFile(it) }
                            .filter { !isIgnoredPath(it) }
                            .limit(2_000)
                            .collect(Collectors.toList())
                    }
                }

                val matches = mutableListOf<String>()
                for (file in files) {
                    if (matches.size >= maxResults) break
                    if (Files.size(file) > MAX_TEXT_FILE_BYTES) continue
                    val lines = runCatching { readTextLines(file) }.getOrNull() ?: continue
                    lines.forEachIndexed { index, line ->
                        if (matches.size < maxResults && line.contains(query, ignoreCase = true)) {
                            matches += "${pathGuard.display(file)}:${index + 1}: $line"
                        }
                    }
                }
                ToolResult.ok(truncate(matches.joinToString("\n").ifBlank { "(no matches)" }))
            }
        }
    }

    private fun applyPatchTool(): ToolDefinition = ToolDefinition(
        name = "apply_patch",
        description = "Apply a standard git unified diff to workspace text files. Preserves detected encoding, BOM, and line endings. Does not require approval.",
        parameters = objectSchema(
            properties = mapOf(
                "patch" to stringSchema("A complete git-style unified diff beginning with 'diff --git'."),
            ),
            required = listOf("patch"),
        ),
        requiresApproval = false,
        cost = 2,
    ) { args ->
        safeToolResult {
            withContext(Dispatchers.IO) {
                data class PendingChange(val path: Path, val content: TextFile?)
                val changes = UnifiedPatch.parse(args.requiredString("patch")).map { filePatch ->
                    require(filePatch.oldPath == null || filePatch.newPath == null || filePatch.oldPath == filePatch.newPath) {
                        "File renames are not supported by apply_patch."
                    }
                    val relativePath = filePatch.newPath ?: filePatch.oldPath!!
                    val path = pathGuard.resolveWritableFile(relativePath)
                    rejectSensitivePath(path)
                    if (filePatch.newPath == null) {
                        require(Files.isRegularFile(path)) { "Cannot delete missing file: $relativePath" }
                        rejectLargeFile(path)
                        applyFilePatch(relativePath, TextFileCodec.read(path).text, filePatch)
                        PendingChange(path, null)
                    } else {
                        val original = if (Files.exists(path)) {
                            rejectLargeFile(path)
                            TextFileCodec.read(path)
                        } else {
                            require(filePatch.oldPath == null) { "File does not exist: $relativePath" }
                            TextFile("", StandardCharsets.UTF_8, byteArrayOf())
                        }
                        PendingChange(path, original.copy(text = applyFilePatch(relativePath, original.text, filePatch)))
                    }
                }
                changes.forEach { change ->
                    if (change.content == null) Files.delete(change.path)
                    else {
                        change.path.parent?.let { Files.createDirectories(it) }
                        TextFileCodec.write(change.path, change.content)
                    }
                }
                ToolResult.ok("Applied patch to ${changes.size} file(s): ${changes.joinToString { pathGuard.display(it.path) }}")
            }
        }
    }

    private fun applyFilePatch(relativePath: String, original: String, patch: FilePatch): String =
        try {
            UnifiedPatch.apply(original, patch)
        } catch (error: IllegalArgumentException) {
            throw IllegalArgumentException("Patch failed for $relativePath:\n${error.message}", error)
        }

    private fun runCommandTool(): ToolDefinition = ToolDefinition(
        name = "run_command",
        description = "Run a shell command from the workspace using the configured approval mode. Waits up to wait_seconds (default 15s); if still running, returns status=pending with a task_id without killing the process. Use inspect to check output and kill to terminate.",
        parameters = objectSchema(
            properties = mapOf(
                "command" to stringSchema("Shell command to run from the workspace root."),
                "wait_seconds" to intSchema("Seconds to wait in foreground before moving to background, 0 to 300. Defaults to 15. Use 0 to start in background immediately."),
                "timeout_seconds" to intSchema("Deprecated alias for wait_seconds."),
                "daemon" to booleanSchema("Set true for long-lived servers/watchers that are not expected to exit on their own. Defaults to false."),
            ),
            required = listOf("command"),
        ),
        requiresApproval = true,
        cost = 5,
    ) { args ->
        safeToolResult {
            val command = args.requiredString("command")
            val waitSeconds = args.int("wait_seconds")
                ?: args.int("timeout_seconds")
                ?: CommandTaskManager.DEFAULT_WAIT_SECONDS
            val isDaemon = args.boolean("daemon") ?: false
            validateBasicCommand(command, waitSeconds)
            val waitDuration = Duration.ofSeconds(waitSeconds.toLong())
            val approval = approvalPolicy.approve(
                ApprovalRequest.CommandExecution(
                    command = command,
                    timeout = waitDuration,
                    workspace = pathGuard.root,
                    risk = CommandRiskAnalyzer.assess(command, sensitivePathProtection, pathGuard.root),
                ),
            )
            if (!approval.allowed) {
                return@safeToolResult ToolResult.error(
                    approval.denialMessage("run_command"),
                    approval.source,
                )
            }
            val manager = effectiveCommandTaskManager
            val result = try {
                manager.startAndWait(
                    command = command,
                    waitDuration = waitDuration,
                    isDaemon = isDaemon,
                )
            } catch (error: CancellationException) {
                if (ownsCommandTaskManager) {
                    manager.close()
                }
                throw error
            }
            val formatted = if (result.completedWithinWait) {
                buildString {
                    appendLine("Task ID: ${result.snapshot.taskId}")
                    appendLine("Exit code: ${result.snapshot.exitCode ?: -1}")
                    append(result.outputPreview)
                }
            } else {
                buildString {
                    appendLine("Status: pending (still running in background)")
                    appendLine("Task ID: ${result.snapshot.taskId}")
                    appendLine("Elapsed: ${CommandTaskManager.formatDuration(result.snapshot.elapsedMillis())}")
                    appendLine("Mode: ${if (result.snapshot.isDaemon) "daemon" else "background"}")
                    appendLine(
                        "Guidance: Do NOT poll inspect in a loop. If you have no other independent work, " +
                            "finish your turn now and the system will automatically notify you when this command completes. " +
                            "Use inspect(task_id=\"${result.snapshot.taskId}\") only when needed, or kill(task_id=\"${result.snapshot.taskId}\") to terminate it.",
                    )
                    if (result.outputPreview.isNotBlank()) {
                        appendLine()
                        appendLine("Current output:")
                        append(result.outputPreview)
                    }
                }.trimEnd()
            }
            ToolResult.ok(
                content = formatted,
                approvalSource = approval.source,
                outputRefId = result.snapshot.taskId,
            )
        }
    }

    private fun inspectTool(): ToolDefinition = ToolDefinition(
        name = "inspect",
        description = "Read-only inspection of a background/completed command task (by task_id) or a truncated tool output (by output_id). Supports tail, range (line numbers), and search modes.",
        parameters = objectSchema(
            properties = mapOf(
                "task_id" to stringSchema("Command task ID returned by run_command (e.g. cmd-1)."),
                "output_id" to stringSchema("Truncated tool output ID returned by any tool (e.g. out-1)."),
                "mode" to stringSchema("Read mode: 'tail' (default), 'range', or 'search'."),
                "start_line" to intSchema("1-based start line for mode='range'. Defaults to 1."),
                "limit" to intSchema("Maximum lines (for tail/range) or matches (for search), 1 to 500. Defaults to 100."),
                "query" to stringSchema("Substring or regex pattern for mode='search'."),
                "regex" to booleanSchema("Interpret query as regex when mode='search'. Defaults to false."),
                "context_lines" to intSchema("Context lines around each match when mode='search', 0 to 10. Defaults to 2."),
            ),
            required = emptyList(),
        ),
        requiresApproval = false,
        cost = 1,
    ) { args ->
        safeToolResult {
            withContext(Dispatchers.IO) {
                val taskId = args.string("task_id")?.trim()?.takeIf { it.isNotEmpty() }
                val outputId = args.string("output_id")?.trim()?.takeIf { it.isNotEmpty() }
                require(taskId != null || outputId != null) {
                    "Either task_id or output_id must be provided."
                }
                require(taskId == null || outputId == null) {
                    "Provide only one of task_id or output_id, not both."
                }
                val mode = when (args.string("mode")?.trim()?.lowercase() ?: "tail") {
                    "tail" -> InspectMode.TAIL
                    "range" -> InspectMode.RANGE
                    "search" -> InspectMode.SEARCH
                    else -> throw IllegalArgumentException("mode must be 'tail', 'range', or 'search'.")
                }
                val startLine = args.int("start_line") ?: 1
                val limit = args.int("limit") ?: ToolOutputStore.DEFAULT_INSPECT_LINES
                val query = args.string("query")
                val regex = args.boolean("regex") ?: false
                val contextLines = args.int("context_lines") ?: ToolOutputStore.DEFAULT_SEARCH_CONTEXT_LINES

                val targetId = taskId ?: outputId!!
                val taskSnapshot = taskId?.let {
                    effectiveCommandTaskManager.getTask(it)
                        ?: throw IllegalArgumentException("Unknown command task id: $it")
                }
                val inspected = fallbackOutputStore.inspect(
                    id = targetId,
                    mode = mode,
                    startLine = startLine,
                    limit = limit,
                    query = query,
                    regex = regex,
                    contextLines = contextLines,
                )
                val body = buildString {
                    if (taskSnapshot != null) {
                        appendLine("Task ID: ${taskSnapshot.taskId}")
                        appendLine("Command: ${taskSnapshot.command}")
                        appendLine("Status: ${taskSnapshot.status.name.lowercase()}")
                        taskSnapshot.exitCode?.let { appendLine("Exit code: $it") }
                        appendLine("Elapsed: ${CommandTaskManager.formatDuration(taskSnapshot.elapsedMillis())}")
                        if (taskSnapshot.isDaemon) appendLine("Mode: daemon")
                    } else {
                        appendLine("Output ID: ${inspected.id}")
                    }
                    appendLine("Total lines: ${inspected.totalLines}, Total bytes: ${inspected.totalBytes}")
                    if (inspected.truncatedOnDisk) {
                        appendLine("Note: Output exceeded disk spool limit and was capped on disk.")
                    }
                    inspected.matchCount?.let { appendLine("Total matches: $it") }
                    appendLine()
                    append(inspected.content)
                }.trimEnd()
                ToolResult.ok(body, outputRefId = targetId)
            }
        }
    }

    private fun killTool(): ToolDefinition = ToolDefinition(
        name = "kill",
        description = "Terminate a running background shell command task started by run_command in this session.",
        parameters = objectSchema(
            properties = mapOf(
                "task_id" to stringSchema("Command task ID to terminate (e.g. cmd-1)."),
            ),
            required = listOf("task_id"),
        ),
        requiresApproval = false,
        cost = 1,
    ) { args ->
        safeToolResult {
            withContext(Dispatchers.IO) {
                val taskId = args.requiredString("task_id")
                val (snapshot, preview) = effectiveCommandTaskManager.kill(taskId)
                val content = buildString {
                    appendLine("Task ID: ${snapshot.taskId}")
                    appendLine("Status: ${snapshot.status.name.lowercase()}")
                    snapshot.exitCode?.let { appendLine("Exit code: $it") }
                    appendLine("Elapsed: ${CommandTaskManager.formatDuration(snapshot.elapsedMillis())}")
                    if (preview.isNotBlank()) {
                        appendLine()
                        appendLine("Last output:")
                        append(preview)
                    }
                }.trimEnd()
                ToolResult.ok(content, outputRefId = snapshot.taskId)
            }
        }
    }

    internal fun decodeProcessOutput(bytes: ByteArray): String = ProcessOutputDecoder.decode(bytes)

    private fun validateBasicCommand(command: String, waitSeconds: Int) {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) throw IllegalArgumentException("command must not be empty.")
        require(waitSeconds in CommandTaskManager.MIN_WAIT_SECONDS..CommandTaskManager.MAX_WAIT_SECONDS) {
            "wait_seconds must be between ${CommandTaskManager.MIN_WAIT_SECONDS} and ${CommandTaskManager.MAX_WAIT_SECONDS}."
        }
    }

    private suspend fun safeToolResult(block: suspend () -> ToolResult): ToolResult =
        try {
            block()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            ToolResult.error(error.message ?: error.toString())
        }

    private fun readTextLines(path: Path): List<String> {
        try {
            return TextFileCodec.read(path).text.split("\r\n", "\n", "\r").let {
                if (it.lastOrNull()?.isEmpty() == true) it.dropLast(1) else it
            }
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Unable to read text file ${pathGuard.display(path)}: ${e.message}")
        }
    }

    private fun rejectLargeFile(path: Path) {
        if (Files.size(path) > MAX_TEXT_FILE_BYTES) {
            throw IllegalArgumentException("File is too large for this MVP tool: ${pathGuard.display(path)}")
        }
    }

    private fun rejectSensitivePath(path: Path) {
        if (!sensitivePathProtection) return
        if (isSensitivePath(path)) {
            throw IllegalArgumentException("Access to sensitive local config is blocked: ${pathGuard.display(path)}")
        }
    }

    private fun isSensitivePath(path: Path): Boolean =
        path.any { part -> SENSITIVE_NAMES.any { it.equals(part.toString(), ignoreCase = true) } }

    private fun isIgnoredPath(path: Path): Boolean {
        val parts = path.map { it.toString() }.toSet()
        if (parts.any { it in IGNORED_NAMES }) return true
        if (sensitivePathProtection && parts.any { it in SENSITIVE_NAMES }) return true
        return false
    }

    private fun truncate(value: String): String =
        if (outputStore != null || value.length <= maxToolOutputChars) {
            value
        } else {
            ToolOutputGuard.truncateHeadTail(value, maxToolOutputChars)
        }

    private fun JsonObject.string(name: String): String? =
        (this[name] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.requiredString(name: String): String =
        string(name)?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("Missing required string argument: $name")

    private fun JsonObject.int(name: String): Int? =
        (this[name] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.boolean(name: String): Boolean? =
        (this[name] as? JsonPrimitive)?.booleanOrNull

    private fun ApprovalResult.denialMessage(operation: String): String =
        when (source) {
            ApprovalSource.APPROVAL_AGENT -> "Approval agent denied $operation: $reason"
            else -> "User denied $operation: $reason"
        }

    companion object {
        private const val MAX_TEXT_FILE_BYTES = 1_000_000L
        private val IGNORED_NAMES = setOf(".git", ".gradle", "build", "out", ".kagent")
        internal val SENSITIVE_NAMES = setOf("local.properties", ".env", ".env.local", ".envrc")
    }
}

fun objectSchema(properties: Map<String, JsonObject>, required: List<String>): JsonObject =
    buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            for ((name, schema) in properties) {
                put(name, schema)
            }
        })
        put("required", kotlinx.serialization.json.JsonArray(required.map { JsonPrimitive(it) }))
        put("additionalProperties", false)
    }

fun stringSchema(description: String): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
}

fun intSchema(description: String): JsonObject = buildJsonObject {
    put("type", "integer")
    put("description", description)
}

fun booleanSchema(description: String): JsonObject = buildJsonObject {
    put("type", "boolean")
    put("description", description)
}
