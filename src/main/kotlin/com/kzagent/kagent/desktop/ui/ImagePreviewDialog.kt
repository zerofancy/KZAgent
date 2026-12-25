package com.kzagent.kagent.desktop.ui

import androidx.compose.foundation.HorizontalScrollbar
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.SubcomposeAsyncImage
import com.kzagent.kagent.desktop.update.formatUpdateByteSize
import com.kzagent.kagent.desktop.update.openLocalInstallerFile
import com.kzagent.kagent.desktop.update.revealFileInFileManager
import com.kzagent.kagent.llm.ImageAttachment
import io.github.composefluent.FluentTheme
import io.github.composefluent.component.Button
import io.github.composefluent.component.DialogSize
import io.github.composefluent.component.FluentDialog
import io.github.composefluent.component.SubtleButton
import io.github.composefluent.component.Text
import java.awt.Desktop
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.roundToInt

internal data class ImagePreviewItem(
    val model: Any,
    val title: String,
    val subtitle: String? = null,
    val localPath: Path? = null,
    val remoteUrl: String? = null,
)

internal data class ImagePreviewState(
    val items: List<ImagePreviewItem>,
    val initialIndex: Int = 0,
) {
    init {
        require(items.isNotEmpty()) { "ImagePreviewState requires at least one item." }
    }
}

internal fun ImageAttachment.toPreviewItem(): ImagePreviewItem {
    val filePath = runCatching { Path.of(path) }.getOrNull()
    val displayTitle = fileName.ifBlank { filePath?.fileName?.toString().orEmpty().ifBlank { "图片" } }
    return ImagePreviewItem(
        model = filePath?.toFile() ?: path,
        title = displayTitle,
        subtitle = formatImageMetadataSubtitle(width, height, sizeBytes),
        localPath = filePath,
    )
}

internal fun formatImageMetadataSubtitle(
    width: Int?,
    height: Int?,
    sizeBytes: Long,
): String? {
    val parts = buildList {
        if (width != null && height != null && width > 0 && height > 0) {
            add("${width} × ${height}")
        }
        if (sizeBytes > 0L) {
            add(formatUpdateByteSize(sizeBytes))
        }
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

@Composable
internal fun ImagePreviewDialog(
    state: ImagePreviewState,
    onDismiss: () -> Unit,
) {
    var currentIndex by remember(state) {
        mutableIntStateOf(state.initialIndex.coerceIn(0, state.items.lastIndex))
    }
    var zoom by remember(state, currentIndex) { mutableFloatStateOf(1f) }
    var actionFeedback by remember(state, currentIndex) { mutableStateOf<String?>(null) }
    val focusRequester = remember { FocusRequester() }
    val item = state.items[currentIndex]

    LaunchedEffect(state) {
        runCatching { focusRequester.requestFocus() }
    }

    FluentDialog(
        visible = true,
        size = DialogSize.Max,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focusRequester)
                .background(FluentTheme.colors.background.layer.alt)
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.Escape -> {
                            onDismiss()
                            true
                        }
                        Key.DirectionLeft -> {
                            if (currentIndex > 0) currentIndex--
                            true
                        }
                        Key.DirectionRight -> {
                            if (currentIndex < state.items.lastIndex) currentIndex++
                            true
                        }
                        else -> false
                    }
                }
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    val counterPrefix = if (state.items.size > 1) "${currentIndex + 1} / ${state.items.size} · " else ""
                    Text(
                        text = "$counterPrefix${item.title}",
                        style = FluentTheme.typography.subtitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    item.subtitle?.let { subtitle ->
                        Text(
                            text = subtitle,
                            style = FluentTheme.typography.caption,
                            color = FluentTheme.colors.text.text.secondary,
                        )
                    }
                }
                // Zoom controls
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SubtleButton(
                        onClick = { zoom = (zoom - 0.25f).coerceAtLeast(0.5f) },
                        disabled = zoom <= 0.5f,
                    ) { Text("−") }
                    SubtleButton(onClick = { zoom = 1f }) {
                        Text("${(zoom * 100f).roundToInt()}%")
                    }
                    SubtleButton(
                        onClick = { zoom = (zoom + 0.25f).coerceAtMost(3f) },
                        disabled = zoom >= 3f,
                    ) { Text("+") }
                }
            }

            // Image viewport
            val vScroll = rememberScrollState()
            val hScroll = rememberScrollState()
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 260.dp, max = 520.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(FluentTheme.colors.background.card.default)
                    .border(1.dp, FluentTheme.colors.stroke.card.default, RoundedCornerShape(8.dp)),
            ) {
                val viewportWidth = maxWidth
                val viewportHeight = maxHeight
                val isZoomed = zoom > 1.01f
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(end = if (isZoomed) 12.dp else 0.dp, bottom = if (isZoomed) 12.dp else 0.dp)
                        .let { base ->
                            if (isZoomed) base.verticalScroll(vScroll).horizontalScroll(hScroll) else base
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    val imageModifier = if (isZoomed) {
                        Modifier.size(width = viewportWidth * zoom, height = viewportHeight * zoom)
                    } else {
                        Modifier.fillMaxSize().padding(12.dp)
                    }
                    SubcomposeAsyncImage(
                        model = item.model,
                        contentDescription = item.title,
                        modifier = imageModifier,
                        contentScale = ContentScale.Fit,
                        loading = {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text("图片加载中…", color = FluentTheme.colors.text.text.secondary)
                            }
                        },
                        error = {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text("无法加载图片：${item.title}", color = FluentTheme.colors.system.critical)
                            }
                        },
                    )
                }
                if (isZoomed && vScroll.maxValue > 0) {
                    VerticalScrollbar(
                        adapter = rememberScrollbarAdapter(vScroll),
                        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(bottom = 12.dp),
                    )
                }
                if (isZoomed && hScroll.maxValue > 0) {
                    HorizontalScrollbar(
                        adapter = rememberScrollbarAdapter(hScroll),
                        modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(end = 12.dp),
                    )
                }
            }

            actionFeedback?.let { msg ->
                Text(
                    text = msg,
                    style = FluentTheme.typography.caption,
                    color = FluentTheme.colors.text.text.secondary,
                )
            }

            // Footer actions
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (state.items.size > 1) {
                    Button(
                        onClick = { if (currentIndex > 0) currentIndex-- },
                        disabled = currentIndex <= 0,
                    ) { Text("上一张") }
                    Button(
                        onClick = { if (currentIndex < state.items.lastIndex) currentIndex++ },
                        disabled = currentIndex >= state.items.lastIndex,
                    ) { Text("下一张") }
                }

                Spacer(Modifier.weight(1f))

                val localPath = item.localPath?.takeIf { Files.isRegularFile(it) }
                if (localPath != null) {
                    Button(onClick = {
                        val opened = openLocalInstallerFile(localPath)
                        actionFeedback = if (opened) null else "未能使用系统应用打开该图片。"
                    }) { Text("系统打开") }
                    Button(onClick = {
                        val revealed = revealFileInFileManager(localPath)
                        actionFeedback = if (revealed) null else "未能打开图片所在文件夹。"
                    }) { Text("所在文件夹") }
                } else if (!item.remoteUrl.isNullOrBlank()) {
                    Button(onClick = {
                        val opened = runCatching {
                            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                                Desktop.getDesktop().browse(URI(item.remoteUrl))
                                true
                            } else {
                                false
                            }
                        }.getOrDefault(false)
                        actionFeedback = if (opened) null else "未能打开浏览器查看该图片。"
                    }) { Text("浏览器打开") }
                }

                val copyTarget = localPath?.toAbsolutePath()?.normalize()?.toString() ?: item.remoteUrl
                if (!copyTarget.isNullOrBlank()) {
                    Button(onClick = {
                        runCatching {
                            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(copyTarget), null)
                        }.onSuccess {
                            actionFeedback = if (localPath != null) "已复制图片路径" else "已复制图片链接"
                        }.onFailure {
                            actionFeedback = "复制失败"
                        }
                    }) { Text(if (localPath != null) "复制路径" else "复制链接") }
                }

                Button(onClick = onDismiss) { Text("关闭") }
            }
        }
    }
}
