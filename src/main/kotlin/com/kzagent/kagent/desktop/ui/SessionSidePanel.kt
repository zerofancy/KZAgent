package com.kzagent.kagent.desktop.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kzagent.kagent.desktop.ApprovalModeMenu
import com.kzagent.kagent.desktop.TodoPanel
import com.kzagent.kagent.desktop.TodoPanelWidth
import com.kzagent.kagent.todo.TodoSnapshot
import com.kzagent.kagent.tools.ApprovalMode
import com.kzagent.kagent.tools.CommandTaskManager
import com.kzagent.kagent.tools.CommandTaskSnapshot
import com.kzagent.kagent.tools.CommandTaskStatus
import io.github.composefluent.FluentTheme
import io.github.composefluent.background.Layer
import io.github.composefluent.component.SubtleButton
import io.github.composefluent.component.Text as FluentText

internal val SessionSidePanelWidth = TodoPanelWidth

/**
 * 会话工具侧边栏：收纳审批模式、上下文与 Todo 进度，由顶部按钮控制显隐。
 */
@Composable
internal fun SessionSidePanel(
    approvalMode: ApprovalMode,
    onApprovalModeChanged: (ApprovalMode) -> Unit,
    todoSnapshot: TodoSnapshot,
    contextPercent: Int,
    isBusy: Boolean,
    onCompressContext: () -> Unit,
    modifier: Modifier = Modifier,
    backgroundTasks: List<CommandTaskSnapshot> = emptyList(),
    onKillBackgroundTask: (String) -> Unit = {},
) {
    Column(
        modifier = modifier.width(SessionSidePanelWidth).fillMaxHeight(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SidePanelCard("审批模式") {
            ApprovalModeMenu(
                approvalMode = approvalMode,
                onApprovalModeChanged = onApprovalModeChanged,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        SidePanelCard("上下文") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                LinearProgressIndicator(
                    progress = { contextPercent.coerceIn(0, 100) / 100f },
                    modifier = Modifier.weight(1f),
                )
                Text("$contextPercent%", style = MaterialTheme.typography.labelMedium)
            }
            Spacer(Modifier.height(4.dp))
            Button(
                onClick = onCompressContext,
                enabled = !isBusy,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (contextPercent > 80) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                ),
            ) {
                Text("压缩上下文")
            }
        }
        if (backgroundTasks.isNotEmpty()) {
            BackgroundTasksCard(
                tasks = backgroundTasks,
                onKill = onKillBackgroundTask,
            )
        }
        TodoPanel(
            snapshot = todoSnapshot,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )
    }
}

@Composable
private fun BackgroundTasksCard(
    tasks: List<CommandTaskSnapshot>,
    onKill: (String) -> Unit,
) {
    val runningCount = tasks.count { it.isRunning }
    val scrollState = rememberScrollState()
    SidePanelCard(
        title = if (runningCount > 0) "后台任务（运行中 $runningCount）" else "后台任务",
    ) {
        Box(modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(end = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                tasks.asReversed().forEach { task ->
                    BackgroundTaskRow(task = task, onKill = { onKill(task.taskId) })
                }
            }
            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(scrollState),
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
            )
        }
    }
}

@Composable
private fun BackgroundTaskRow(
    task: CommandTaskSnapshot,
    onKill: () -> Unit,
) {
    val statusText = when (task.status) {
        CommandTaskStatus.RUNNING -> if (task.isDaemon) "守护运行中" else "运行中"
        CommandTaskStatus.COMPLETED -> "已完成 (0)"
        CommandTaskStatus.FAILED -> "失败 (${task.exitCode ?: -1})"
        CommandTaskStatus.KILLED -> "已终止"
    }
    val statusColor = when (task.status) {
        CommandTaskStatus.RUNNING -> FluentTheme.colors.system.attention
        CommandTaskStatus.COMPLETED -> FluentTheme.colors.system.success
        CommandTaskStatus.FAILED -> FluentTheme.colors.system.critical
        CommandTaskStatus.KILLED -> FluentTheme.colors.text.text.secondary
    }
    Layer(
        modifier = Modifier.fillMaxWidth(),
        shape = FluentTheme.shapes.control,
        color = FluentTheme.colors.background.layer.alt,
        border = BorderStroke(1.dp, FluentTheme.colors.stroke.card.default),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FluentText(
                    text = "${task.taskId} · $statusText",
                    style = FluentTheme.typography.caption,
                    color = statusColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (task.isRunning) {
                    SubtleButton(onClick = onKill) {
                        FluentText(
                            text = "终止",
                            style = FluentTheme.typography.caption,
                            color = FluentTheme.colors.system.critical,
                        )
                    }
                } else {
                    FluentText(
                        text = CommandTaskManager.formatDuration(task.elapsedMillis()),
                        style = FluentTheme.typography.caption,
                        color = FluentTheme.colors.text.text.secondary,
                    )
                }
            }
            FluentText(
                text = task.command,
                style = FluentTheme.typography.caption,
                color = FluentTheme.colors.text.text.primary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SidePanelCard(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surface, MaterialTheme.shapes.large)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.large)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        content()
    }
}
