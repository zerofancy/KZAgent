package com.kzagent.kagent.agent

import com.kzagent.kagent.llm.AgentMessage
import com.kzagent.kagent.tools.CommandTaskManager
import com.kzagent.kagent.tools.CommandTaskSnapshot
import java.util.UUID
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * 会话级异步事件抽象。
 * 首期用于后台命令完成回灌；未来可扩展运行中插话（Steering）与延迟问答补答。
 */
sealed interface SessionEvent {
    val eventId: String
    val source: String
    val title: String
    fun toBackgroundEventMessage(): AgentMessage.BackgroundEvent

    data class BackgroundCommandFinished(
        val snapshot: CommandTaskSnapshot,
        val outputPreview: String,
        override val eventId: String = "evt-${UUID.randomUUID().toString().take(8)}",
    ) : SessionEvent {
        override val source: String = "command_task"
        override val title: String = buildString {
            append("后台命令")
            append(
                when (snapshot.status) {
                    com.kzagent.kagent.tools.CommandTaskStatus.COMPLETED -> "已完成"
                    com.kzagent.kagent.tools.CommandTaskStatus.FAILED -> "执行失败"
                    com.kzagent.kagent.tools.CommandTaskStatus.KILLED -> "已终止"
                    com.kzagent.kagent.tools.CommandTaskStatus.RUNNING -> "状态更新"
                },
            )
            append(" (${snapshot.taskId})")
        }

        override fun toBackgroundEventMessage(): AgentMessage.BackgroundEvent {
            val content = buildString {
                appendLine("Task ID: ${snapshot.taskId}")
                appendLine("Command: ${snapshot.command}")
                appendLine("Status: ${snapshot.status.name.lowercase()}")
                snapshot.exitCode?.let { appendLine("Exit code: $it") }
                appendLine("Elapsed: ${CommandTaskManager.formatDuration(snapshot.elapsedMillis())}")
                if (snapshot.isDaemon) appendLine("Mode: daemon")
                if (outputPreview.isNotBlank()) {
                    appendLine()
                    appendLine("Output:")
                    append(outputPreview)
                } else {
                    appendLine()
                    append("(no output)")
                }
            }.trimEnd()
            return AgentMessage.BackgroundEvent(
                eventId = eventId,
                source = source,
                title = title,
                content = content,
            )
        }
    }
}

/**
 * 线程安全的会话事件收件箱（Event Inbox）。
 *
 * - 当会话空闲时，监听 [signals] 的宿主可立即唤醒 Agent 处理队列中的事件。
 * - 当会话繁忙或等待用户交互时，事件暂存于队列，在下一个安全边界由 CodingAgent 排空并注入上下文。
 */
class SessionEventQueue {
    private val lock = Any()
    private val queue = ArrayDeque<SessionEvent>()
    private val mutableSignals = MutableSharedFlow<Unit>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val signals: SharedFlow<Unit> = mutableSignals.asSharedFlow()

    fun enqueue(event: SessionEvent) {
        synchronized(lock) {
            queue.addLast(event)
        }
        mutableSignals.tryEmit(Unit)
    }

    fun drainAll(): List<SessionEvent> = synchronized(lock) {
        if (queue.isEmpty()) return emptyList()
        val drained = queue.toList()
        queue.clear()
        drained
    }

    fun isEmpty(): Boolean = synchronized(lock) { queue.isEmpty() }

    fun size(): Int = synchronized(lock) { queue.size }

    fun clear() {
        synchronized(lock) { queue.clear() }
    }
}
