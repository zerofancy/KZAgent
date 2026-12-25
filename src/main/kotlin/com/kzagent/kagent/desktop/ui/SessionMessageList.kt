package com.kzagent.kagent.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import kotlin.math.roundToInt
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.SubcomposeAsyncImage
import com.kzagent.kagent.desktop.ui.ImagePreviewState
import com.kzagent.kagent.desktop.ui.toPreviewItem
import com.kzagent.kagent.llm.ImageAttachment
import com.kzagent.kagent.llm.UrlCitation
import com.kzagent.kagent.llm.WebSearchUsage
import io.github.composefluent.FluentTheme
import io.github.composefluent.background.Layer
import io.github.composefluent.component.Icon as FluentIcon
import io.github.composefluent.component.SubtleButton
import io.github.composefluent.component.Text as FluentText
import io.github.composefluent.icons.Icons
import io.github.composefluent.icons.regular.ArrowDown
import io.github.composefluent.icons.regular.ArrowUp
import io.github.composefluent.icons.regular.Copy
import java.awt.Desktop
import kotlinx.coroutines.launch
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun MessageList(
    sessionId: String,
    messages: MutableList<DisplayMessage>,
    workspace: Path,
    modifier: Modifier = Modifier,
    locateQuestionRequest: Int = 0,
    onPreviewImage: (ImagePreviewState) -> Unit = {},
) {
    val scrollState = remember(sessionId) { ScrollState(initial = 0) }
    val pending = messages.firstOrNull { it.userQuestions?.waiting == true }?.userQuestions
    var questionTop by remember(sessionId) { mutableStateOf(0) }
    var followingBottom by remember(sessionId) { mutableStateOf(true) }
    LaunchedEffect(sessionId) {
        // Observe offset changes, not content height changes: inserting a card must not erase
        // whether the user was reading history immediately before it arrived.
        snapshotFlow { scrollState.value }.collect {
            followingBottom = scrollState.maxValue - it <= 48
        }
    }
    LaunchedEffect(sessionId, locateQuestionRequest) {
        if (locateQuestionRequest > 0 && pending != null) scrollState.animateScrollTo(questionTop)
    }
    val scope = rememberCoroutineScope()
    var displayedSessionId by remember { mutableStateOf<String?>(null) }
    var displayedMessageCount by remember { mutableStateOf(0) }
    LaunchedEffect(sessionId, messages.size) {
        val behavior = messageListScrollBehavior(displayedSessionId, sessionId, displayedMessageCount, messages.size,
            followingBottom = followingBottom, hasPendingQuestion = pending != null)
        displayedSessionId = sessionId
        displayedMessageCount = messages.size
        when (behavior) {
            MessageListScrollBehavior.JUMP_TO_BOTTOM -> {
                scrollState.scrollTo(Int.MAX_VALUE)
                scrollState.awaitStableMessageScrollRange()
                scrollState.scrollTo(if (pending != null) questionTop else scrollState.maxValue)
            }
            MessageListScrollBehavior.ANIMATE_TO_BOTTOM -> {
                withFrameNanos { }
                scrollState.animateScrollTo(if (pending != null) questionTop else scrollState.maxValue)
            }
            MessageListScrollBehavior.NONE -> Unit
        }
    }
    Box(modifier.background(MaterialTheme.colorScheme.surface, MaterialTheme.shapes.large)
        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.large)) {
        Column(Modifier.fillMaxSize().verticalScroll(scrollState)
            .padding(start = 22.dp, top = 22.dp, end = 70.dp, bottom = 70.dp)) {
            if (messages.isEmpty()) {
                Column(Modifier.fillMaxWidth().padding(vertical = 48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.size(42.dp).background(MaterialTheme.colorScheme.primaryContainer, androidx.compose.foundation.shape.CircleShape),
                        contentAlignment = Alignment.Center) { Text("✦", color = MaterialTheme.colorScheme.primary) }
                    Spacer(Modifier.height(12.dp))
                    Text("开始一个新会话", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(4.dp))
                    Text("描述你想在当前工作区完成的任务", style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                messages.forEachIndexed { index, message ->
                    val questions = message.userQuestions
                    if (questions != null) {
                        Box(Modifier.fillMaxWidth().onGloballyPositioned {
                            if (questions === pending) questionTop = it.positionInParent().y.roundToInt()
                        }) { UserQuestionCard(questions) }
                    } else MessageRow(index, message, messages, workspace, onPreviewImage)
                    if (index != messages.lastIndex) Spacer(Modifier.height(14.dp))
                }
            }
        }
        VerticalScrollbar(rememberScrollbarAdapter(scrollState),
            Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 4.dp))
        Column(Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SubtleButton(onClick = { scope.launch { scrollState.scrollTo(0) } }, modifier = Modifier.size(34.dp), iconOnly = true) {
                FluentIcon(Icons.Default.ArrowUp, contentDescription = "跳转到顶部")
            }
            SubtleButton(onClick = { scope.launch { scrollState.scrollTo(scrollState.maxValue) } },
                modifier = Modifier.size(34.dp), iconOnly = true) {
                FluentIcon(Icons.Default.ArrowDown, contentDescription = "跳转到底部")
            }
        }
    }
}

internal suspend fun ScrollState.awaitStableMessageScrollRange() {
    var previousMaxValue = Int.MIN_VALUE
    var stableFrames = 0
    while (stableFrames < 2) {
        withFrameNanos { }
        val currentMaxValue = maxValue
        if (!isMeasuredMessageScrollRange(currentMaxValue)) continue
        if (currentMaxValue == previousMaxValue) stableFrames++ else {
            previousMaxValue = currentMaxValue
            stableFrames = 0
        }
    }
}

internal fun isMeasuredMessageScrollRange(maxValue: Int): Boolean = maxValue != Int.MAX_VALUE

internal enum class MessageListScrollBehavior { NONE, JUMP_TO_BOTTOM, ANIMATE_TO_BOTTOM }

internal fun messageListScrollBehavior(previousSessionId: String?, activeSessionId: String,
    previousMessageCount: Int, currentMessageCount: Int,
    followingBottom: Boolean = true, hasPendingQuestion: Boolean = false): MessageListScrollBehavior = when {
    previousSessionId != activeSessionId -> MessageListScrollBehavior.JUMP_TO_BOTTOM
    hasPendingQuestion && !followingBottom -> MessageListScrollBehavior.NONE
    previousMessageCount != currentMessageCount -> MessageListScrollBehavior.ANIMATE_TO_BOTTOM
    else -> MessageListScrollBehavior.NONE
}

@Composable
@Suppress("DEPRECATION")
internal fun MessageRow(
    index: Int,
    message: DisplayMessage,
    messages: MutableList<DisplayMessage>,
    workspace: Path,
    onPreviewImage: (ImagePreviewState) -> Unit = {},
) {
    val (title, avatar) = when (message.role) {
        "user" -> "你" to "你"
        "assistant" -> "KZAgent" to "K"
        "tool_call" -> "工具调用" to "⌘"
        "tool_result" -> "执行结果" to "✓"
        "background_event" -> "后台事件" to "⚡"
        else -> message.role to "·"
    }
    val background = when (message.role) {
        "user" -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.48f)
        "background_event" -> FluentTheme.colors.background.layer.alt
        "tool_call", "tool_result" -> MaterialTheme.colorScheme.surfaceContainerHigh
        else -> MaterialTheme.colorScheme.surface
    }
    val borderColor = when (message.role) {
        "user" -> MaterialTheme.colorScheme.primary.copy(alpha = 0.24f)
        "background_event" -> FluentTheme.colors.stroke.controlStrong.default.copy(alpha = 0.45f)
        else -> MaterialTheme.colorScheme.outlineVariant
    }
    val avatarBackground = when (message.role) {
        "assistant" -> MaterialTheme.colorScheme.primary
        "user" -> MaterialTheme.colorScheme.secondary
        "background_event" -> FluentTheme.colors.system.attentionBackground
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val avatarForeground = when (message.role) {
        "assistant" -> MaterialTheme.colorScheme.onPrimary
        "user" -> MaterialTheme.colorScheme.onSecondary
        "background_event" -> FluentTheme.colors.system.attention
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val collapsedLabel = when (message.role) {
        "tool_call" -> "（展开查看工具调用详情）"
        "tool_result" -> "（展开查看执行结果）"
        "background_event" -> "（展开查看后台事件详情）"
        else -> ""
    }
    val clipboardManager = LocalClipboardManager.current
    Row(Modifier.fillMaxWidth().background(background, MaterialTheme.shapes.medium)
        .border(1.dp, borderColor, MaterialTheme.shapes.medium).padding(14.dp)
        .let { if (message.collapsible) it.clickable { toggleCollapse(index, messages) } else it }) {
        Box(Modifier.size(28.dp).background(avatarBackground, androidx.compose.foundation.shape.CircleShape),
            contentAlignment = Alignment.Center) {
            Text(avatar, color = avatarForeground, style = MaterialTheme.typography.labelMedium)
        }
        Spacer(Modifier.width(11.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleSmall)
                if (message.collapsible) {
                    Spacer(Modifier.width(8.dp))
                    Text(if (message.collapsed) "›" else "⌄", style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                message.timestampMillis?.let { timestamp ->
                    Spacer(Modifier.width(8.dp))
                    Text(
                        formatMessageTimestamp(timestamp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(7.dp))
            if (message.collapsible && message.collapsed) {
                Text(collapsedLabel, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                if (message.images.isNotEmpty()) {
                    MessageImageGallery(
                        images = message.images,
                        onPreviewImage = onPreviewImage,
                    )
                    if (message.content.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                    }
                }
                if (message.content.isNotBlank() || message.images.isEmpty()) {
                    MessageContent(message, workspace, onPreviewImage = onPreviewImage)
                }
                if (message.annotations.isNotEmpty() || message.webSearchUsage?.hasUsage == true) {
                    Spacer(Modifier.height(10.dp))
                    WebSearchCitationsSection(
                        annotations = message.annotations,
                        webSearchUsage = message.webSearchUsage,
                    )
                }
            }
        }
        Spacer(Modifier.width(8.dp))
        Column(Modifier.align(Alignment.Bottom)) {
            SubtleButton(
                onClick = { clipboardManager.setText(AnnotatedString(message.content)) },
                modifier = Modifier.size(28.dp),
                iconOnly = true,
            ) {
                FluentIcon(
                    Icons.Default.Copy,
                    contentDescription = "复制消息",
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun WebSearchCitationsSection(
    annotations: List<UrlCitation>,
    webSearchUsage: WebSearchUsage?,
) {
    val usageSummary = formatWebSearchUsageSummary(webSearchUsage)
    Layer(
        modifier = Modifier.fillMaxWidth(),
        shape = FluentTheme.shapes.control,
        color = FluentTheme.colors.background.layer.alt,
        border = BorderStroke(1.dp, FluentTheme.colors.stroke.card.default),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (annotations.isNotEmpty()) {
                    FluentText(
                        text = "参考来源（${annotations.size}）",
                        style = FluentTheme.typography.bodyStrong,
                        color = FluentTheme.colors.text.text.primary,
                    )
                } else {
                    Spacer(Modifier.width(1.dp))
                }
                if (usageSummary != null) {
                    FluentText(
                        text = usageSummary,
                        style = FluentTheme.typography.caption,
                        color = FluentTheme.colors.text.text.secondary,
                    )
                }
            }
            annotations.forEachIndexed { index, citation ->
                val safeUri = remember(citation.url) { parseSafeCitationUri(citation.url) }
                val meta = listOfNotNull(
                    citation.siteName?.takeIf(String::isNotBlank),
                    citation.publishTime?.takeIf(String::isNotBlank),
                ).joinToString(" · ")
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .let { mod ->
                            if (safeUri != null) {
                                mod.clickable {
                                    runCatching {
                                        if (
                                            Desktop.isDesktopSupported() &&
                                            Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)
                                        ) {
                                            Desktop.getDesktop().browse(safeUri)
                                        }
                                    }
                                }
                            } else {
                                mod
                            }
                        }
                        .padding(vertical = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        FluentText(
                            text = "[${index + 1}]",
                            style = FluentTheme.typography.caption,
                            color = FluentTheme.colors.fillAccent.default,
                        )
                        FluentText(
                            text = formatCitationDisplayTitle(citation),
                            style = FluentTheme.typography.body,
                            color = if (safeUri != null) {
                                FluentTheme.colors.fillAccent.default
                            } else {
                                FluentTheme.colors.text.text.primary
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (meta.isNotEmpty()) {
                        FluentText(
                            text = meta,
                            style = FluentTheme.typography.caption,
                            color = FluentTheme.colors.text.text.secondary,
                            modifier = Modifier.padding(start = 24.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    FluentText(
                        text = citation.url,
                        style = FluentTheme.typography.caption,
                        color = FluentTheme.colors.text.text.secondary,
                        modifier = Modifier.padding(start = 24.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MessageImageGallery(
    images: List<ImageAttachment>,
    onPreviewImage: (ImagePreviewState) -> Unit,
) {
    val previewItems = remember(images) { images.map { it.toPreviewItem() } }
    val cardShape = RoundedCornerShape(8.dp)
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        images.forEachIndexed { index, attachment ->
            val previewItem = previewItems[index]
            Column(
                modifier = Modifier
                    .width(152.dp)
                    .clip(cardShape)
                    .background(FluentTheme.colors.background.card.default, cardShape)
                    .border(1.dp, FluentTheme.colors.stroke.card.default, cardShape)
                    .clickable {
                        onPreviewImage(ImagePreviewState(items = previewItems, initialIndex = index))
                    }
                    .padding(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(104.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(FluentTheme.colors.background.layer.alt),
                    contentAlignment = Alignment.Center,
                ) {
                    SubcomposeAsyncImage(
                        model = previewItem.model,
                        contentDescription = previewItem.title,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                        loading = {
                            FluentText(
                                "加载中…",
                                style = FluentTheme.typography.caption,
                                color = FluentTheme.colors.text.text.secondary,
                            )
                        },
                        error = {
                            FluentText(
                                "图片不可用",
                                style = FluentTheme.typography.caption,
                                color = FluentTheme.colors.system.critical,
                            )
                        },
                    )
                }
                FluentText(
                    text = previewItem.title,
                    style = FluentTheme.typography.caption,
                    color = FluentTheme.colors.text.text.secondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

internal fun toggleCollapse(index: Int, messages: MutableList<DisplayMessage>) {
    messages[index] = messages[index].copy(collapsed = !messages[index].collapsed)
}

internal fun formatMessageTimestamp(timestampMillis: Long): String {
    return MESSAGE_TIMESTAMP_FORMATTER.format(Instant.ofEpochMilli(timestampMillis))
}

private val MESSAGE_TIMESTAMP_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())
