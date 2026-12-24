package com.kzagent.kagent.tools

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

enum class CommandTaskStatus {
    RUNNING,
    COMPLETED,
    FAILED,
    KILLED,
}

data class CommandTaskSnapshot(
    val taskId: String,
    val command: String,
    val status: CommandTaskStatus,
    val exitCode: Int? = null,
    val startedAtMillis: Long,
    val finishedAtMillis: Long? = null,
    val isDaemon: Boolean = false,
    val totalOutputBytes: Long = 0L,
    val truncatedOnDisk: Boolean = false,
    val movedToBackground: Boolean = false,
) {
    val isRunning: Boolean get() = status == CommandTaskStatus.RUNNING

    fun elapsedMillis(nowMillis: Long = System.currentTimeMillis()): Long =
        ((finishedAtMillis ?: nowMillis) - startedAtMillis).coerceAtLeast(0L)
}

data class CommandStartResult(
    val snapshot: CommandTaskSnapshot,
    val outputPreview: String,
    val completedWithinWait: Boolean,
)

/**
 * 会话级后台命令管理器。
 *
 * 负责启动子进程、将实时输出持续落盘到 [ToolOutputStore]、在前台等待超时后转入后台运行、
 * 提供按 task_id 的状态查询与进程树终止，并在会话关闭时统一清理所有子进程树。
 */
class CommandTaskManager(
    private val workspace: Path,
    val outputStore: ToolOutputStore,
    private val onBackgroundTaskFinished: ((CommandTaskSnapshot, String) -> Unit)? = null,
) : AutoCloseable {
    private val sequence = AtomicInteger(0)
    private val tasksById = ConcurrentHashMap<String, ManagedTask>()
    private val orderedIds = mutableListOf<String>()
    private val lock = Any()
    private val closed = AtomicBoolean(false)
    private val mutableTasks = MutableStateFlow<List<CommandTaskSnapshot>>(emptyList())
    val tasks: StateFlow<List<CommandTaskSnapshot>> = mutableTasks.asStateFlow()

    private class ManagedTask(
        val taskId: String,
        val command: String,
        val process: Process,
        val spoolWriter: SpoolWriter,
        val readerThread: Thread,
        val watcherThread: Thread,
        val startedAtMillis: Long,
        val isDaemon: Boolean,
    ) {
        @Volatile
        var status: CommandTaskStatus = CommandTaskStatus.RUNNING

        @Volatile
        var exitCode: Int? = null

        @Volatile
        var finishedAtMillis: Long? = null

        @Volatile
        var movedToBackground: Boolean = false

        val killedByUser = AtomicBoolean(false)
        val completionNotified = AtomicBoolean(false)

        fun snapshot(): CommandTaskSnapshot = CommandTaskSnapshot(
            taskId = taskId,
            command = command,
            status = status,
            exitCode = exitCode,
            startedAtMillis = startedAtMillis,
            finishedAtMillis = finishedAtMillis,
            isDaemon = isDaemon,
            totalOutputBytes = spoolWriter.totalBytes,
            truncatedOnDisk = spoolWriter.truncatedOnDisk,
            movedToBackground = movedToBackground,
        )
    }

    fun hasRunningTasks(): Boolean = tasksById.values.any { it.status == CommandTaskStatus.RUNNING }

    fun hasRunningNonDaemonTasks(): Boolean =
        tasksById.values.any { it.status == CommandTaskStatus.RUNNING && !it.isDaemon }

    fun getTask(taskId: String): CommandTaskSnapshot? = tasksById[taskId]?.snapshot()

    fun listTasks(): List<CommandTaskSnapshot> = synchronized(lock) {
        orderedIds.mapNotNull { tasksById[it]?.snapshot() }
    }

    suspend fun startAndWait(
        command: String,
        waitDuration: Duration,
        isDaemon: Boolean = false,
        previewMaxChars: Int = DEFAULT_PREVIEW_CHARS,
    ): CommandStartResult = withContext(Dispatchers.IO) {
        check(!closed.get()) { "CommandTaskManager has been closed." }
        val taskId = "cmd-${sequence.incrementAndGet()}"
        val spoolWriter = outputStore.openStream("run_command", customId = taskId)
        val process = try {
            val isWindows = System.getProperty("os.name").lowercase().contains("windows")
            val shellCommand = if (isWindows) {
                listOf("cmd.exe", "/c", command)
            } else {
                listOf("/bin/sh", "-lc", command)
            }
            ProcessBuilder(shellCommand)
                .directory(workspace.toFile())
                .redirectErrorStream(true)
                .start()
        } catch (error: Throwable) {
            spoolWriter.close()
            throw error
        }

        val startedAt = System.currentTimeMillis()
        val readerThread = Thread({
            // 持续读空子进程输出管道并写入受限落盘流，避免缓冲区写满阻塞进程。
            try {
                val input = process.inputStream
                val buffer = ByteArray(4096)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    spoolWriter.write(buffer, 0, read)
                }
            } catch (_: Exception) {
                // 进程被强制终止或管道关闭时正常结束读取线程
            } finally {
                spoolWriter.close()
            }
        }, "kzagent-cmd-reader-$taskId").apply {
            this.isDaemon = true
        }

        lateinit var managed: ManagedTask
        val watcherThread = Thread({
            try {
                val exit = process.waitFor()
                runCatching { readerThread.join(1_000) }
                spoolWriter.close()
                finalizeTask(managed, exit)
            } catch (_: InterruptedException) {
                // close() 时可能中断等待线程
            }
        }, "kzagent-cmd-watcher-$taskId").apply {
            this.isDaemon = true
        }

        managed = ManagedTask(
            taskId = taskId,
            command = command,
            process = process,
            spoolWriter = spoolWriter,
            readerThread = readerThread,
            watcherThread = watcherThread,
            startedAtMillis = startedAt,
            isDaemon = isDaemon,
        )

        synchronized(lock) {
            if (closed.get()) {
                destroyProcessTree(process)
                spoolWriter.close()
                error("CommandTaskManager has been closed.")
            }
            tasksById[taskId] = managed
            orderedIds += taskId
        }
        publishTasks()
        readerThread.start()
        watcherThread.start()

        val waitNanos = waitDuration.toNanos().coerceAtLeast(0L)
        val deadline = System.nanoTime() + waitNanos
        try {
            while (waitNanos > 0L && managed.status == CommandTaskStatus.RUNNING && System.nanoTime() < deadline) {
                delay(50)
            }
        } catch (error: CancellationException) {
            // 取消前台等待时保留后台任务，用户可在后台任务面板中查看或手动终止；
            // 若会话关闭则由 close() 统一清理。
            if (managed.status == CommandTaskStatus.RUNNING) {
                managed.movedToBackground = true
                publishTasks()
            }
            throw error
        }

        if (managed.status == CommandTaskStatus.RUNNING) {
            managed.movedToBackground = true
            publishTasks()
            val preview = readOutputPreview(taskId, previewMaxChars)
            return@withContext CommandStartResult(
                snapshot = managed.snapshot(),
                outputPreview = preview,
                completedWithinWait = false,
            )
        }

        // 在前台等待期间已完成：等待 reader 刷盘完毕后直接返回，不触发额外后台唤醒事件。
        managed.completionNotified.set(true)
        runCatching { readerThread.join(1_000) }
        val output = readOutputPreview(taskId, previewMaxChars)
        CommandStartResult(
            snapshot = managed.snapshot(),
            outputPreview = output,
            completedWithinWait = true,
        )
    }

    fun kill(taskId: String, previewMaxChars: Int = DEFAULT_KILL_PREVIEW_CHARS): Pair<CommandTaskSnapshot, String> {
        val managed = tasksById[taskId]
            ?: throw IllegalArgumentException("Unknown command task id: $taskId")
        if (managed.status == CommandTaskStatus.RUNNING) {
            managed.killedByUser.set(true)
            managed.completionNotified.set(true)
            destroyProcessTree(managed.process)
            runCatching { managed.readerThread.join(1_000) }
            managed.spoolWriter.close()
            synchronized(lock) {
                if (managed.status == CommandTaskStatus.RUNNING) {
                    managed.status = CommandTaskStatus.KILLED
                    managed.exitCode = runCatching { managed.process.exitValue() }.getOrNull()
                    managed.finishedAtMillis = System.currentTimeMillis()
                }
            }
            publishTasks()
        }
        val preview = readOutputPreview(taskId, previewMaxChars)
        return managed.snapshot() to preview
    }

    private fun finalizeTask(managed: ManagedTask, exitCode: Int) {
        val shouldNotify: Boolean
        val snapshot: CommandTaskSnapshot
        synchronized(lock) {
            if (managed.status == CommandTaskStatus.RUNNING) {
                managed.exitCode = exitCode
                managed.finishedAtMillis = System.currentTimeMillis()
                managed.status = when {
                    managed.killedByUser.get() -> CommandTaskStatus.KILLED
                    exitCode == 0 -> CommandTaskStatus.COMPLETED
                    else -> CommandTaskStatus.FAILED
                }
            }
            snapshot = managed.snapshot()
            // 仅对已转入后台且非主动 kill、非关闭态的任务发送完成事件；
            // daemon 任务仅在非正常退出（exitCode != 0）时通知。
            shouldNotify = !closed.get() &&
                managed.movedToBackground &&
                !managed.killedByUser.get() &&
                (!managed.isDaemon || exitCode != 0) &&
                managed.completionNotified.compareAndSet(false, true)
        }
        publishTasks()
        if (shouldNotify) {
            val preview = readOutputPreview(managed.taskId, DEFAULT_NOTIFICATION_PREVIEW_CHARS)
            onBackgroundTaskFinished?.invoke(snapshot, preview)
        }
    }

    private fun readOutputPreview(taskId: String, maxChars: Int): String {
        val full = outputStore.readDecodedText(taskId).orEmpty()
        if (full.length <= maxChars) return full
        return ToolOutputGuard.truncateHeadTail(
            content = full,
            maxChars = maxChars,
            referenceId = taskId,
            isTaskId = true,
        )
    }

    private fun publishTasks() {
        mutableTasks.value = listTasks()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val activeTasks = synchronized(lock) { tasksById.values.toList() }
        for (managed in activeTasks) {
            if (managed.status == CommandTaskStatus.RUNNING) {
                managed.killedByUser.set(true)
                managed.completionNotified.set(true)
                runCatching { destroyProcessTree(managed.process) }
                managed.status = CommandTaskStatus.KILLED
                managed.finishedAtMillis = System.currentTimeMillis()
            }
            managed.watcherThread.interrupt()
            runCatching { managed.spoolWriter.close() }
        }
        publishTasks()
    }

    companion object {
        const val DEFAULT_WAIT_SECONDS: Int = 15
        const val MIN_WAIT_SECONDS: Int = 0
        const val MAX_WAIT_SECONDS: Int = 300
        private const val DEFAULT_PREVIEW_CHARS: Int = 24_000
        private const val DEFAULT_NOTIFICATION_PREVIEW_CHARS: Int = 6_000
        private const val DEFAULT_KILL_PREVIEW_CHARS: Int = 4_000

        fun destroyProcessTree(process: Process) {
            runCatching {
                process.descendants().use { descendants ->
                    descendants.forEach { handle -> runCatching { handle.destroyForcibly() } }
                }
            }
            runCatching { process.destroyForcibly() }
        }

        fun formatDuration(elapsedMillis: Long): String {
            val seconds = elapsedMillis / 1000.0
            return if (seconds < 60.0) {
                String.format(java.util.Locale.US, "%.1fs", seconds)
            } else {
                val mins = elapsedMillis / 60_000
                val remSecs = (elapsedMillis % 60_000) / 1000
                "${mins}m${remSecs}s"
            }
        }
    }
}
