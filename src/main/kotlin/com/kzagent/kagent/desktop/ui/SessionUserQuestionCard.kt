package com.kzagent.kagent.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import io.github.composefluent.FluentTheme
import io.github.composefluent.background.Layer
import io.github.composefluent.component.AccentButton
import io.github.composefluent.component.Button
import io.github.composefluent.component.Text
import io.github.composefluent.component.TextField

@Composable
internal fun UserQuestionCard(state: UserQuestionState) {
    var expanded by remember(state.requestId) { mutableStateOf(false) }
    Layer(
        modifier = Modifier.fillMaxWidth(),
        shape = FluentTheme.shapes.overlay,
        color = FluentTheme.colors.background.layer.default,
        border = BorderStroke(1.dp, FluentTheme.colors.stroke.card.default),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (state.waiting) {
                Text("需要你的回答 · ${state.index + 1} / ${state.questions.size}", style = FluentTheme.typography.subtitle)
                val question = state.questions[state.index]
                Text(question.question)
                question.options.forEach { option ->
                    val selected = state.draft.text == option.label
                    Layer(
                        modifier = Modifier.fillMaxWidth().clickable { state.selectOption(option.label) },
                        shape = FluentTheme.shapes.control,
                        color = if (selected) FluentTheme.colors.background.layer.alt else FluentTheme.colors.background.layer.default,
                        border = BorderStroke(1.dp, if (selected) FluentTheme.colors.fillAccent.default else FluentTheme.colors.stroke.card.default),
                    ) {
                        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text((if (selected) "● " else "○ ") + option.label, style = FluentTheme.typography.bodyStrong)
                            Text(option.description, color = FluentTheme.colors.text.text.secondary)
                        }
                    }
                }
                // Grow with the conversation instead of introducing an unscrollable nested viewport.
                TextField(
                    value = state.draft,
                    onValueChange = state::updateDraft,
                    singleLine = false,
                    modifier = Modifier.fillMaxWidth().onPreviewKeyEvent { event ->
                        if (shouldSubmitUserQuestion(event.key == Key.Enter, event.isCtrlPressed, event.isMetaPressed,
                                event.isAltPressed, event.isShiftPressed, event.type == KeyEventType.KeyDown,
                                state.draft.composition != null)) {
                            state.advance()
                            true
                        } else false
                    },
                    header = { Text("你的回答（可自由输入）") },
                )
                Text("Enter 换行 · Ctrl/Cmd + Enter 提交当前题", style = FluentTheme.typography.caption)
                // Vertical actions also fit narrow desktop windows without clipping labels.
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    AccentButton(onClick = { state.advance() }, disabled = state.draft.text.isBlank()) {
                        Text(if (state.index == state.questions.lastIndex) "提交回答" else "下一题")
                    }
                    if (state.index > 0) Button(onClick = state::previous) { Text("上一题") }
                    Button(onClick = { state.advance(skip = true) }) { Text("跳过此题") }
                }
            } else {
                Text(if (state.status == UserQuestionStatus.COMPLETED) "已回答 · ${state.questions.size} 个问题" else "提问已中断",
                    style = FluentTheme.typography.subtitle)
                if (state.status == UserQuestionStatus.INTERRUPTED) {
                    Text("此请求已结束，不能继续提交。", color = FluentTheme.colors.text.text.secondary)
                }
                Button(onClick = { expanded = !expanded }) { Text(if (expanded) "收起问答" else "查看问答") }
                if (expanded) state.questions.forEachIndexed { index, question ->
                    Text("${index + 1}. ${question.question}", style = FluentTheme.typography.bodyStrong)
                    Text(if (state.status == UserQuestionStatus.COMPLETED) state.answers.getOrNull(index)?.answer ?: "已跳过" else "未提交")
                }
            }
        }
    }
}
