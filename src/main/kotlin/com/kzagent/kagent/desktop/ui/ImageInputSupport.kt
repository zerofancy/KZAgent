package com.kzagent.kagent.desktop.ui

import androidx.compose.foundation.HorizontalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.awtTransferable
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.SubcomposeAsyncImage
import com.kzagent.kagent.agent.SessionAttachmentStore
import com.kzagent.kagent.llm.ImageAttachment
import io.github.composefluent.FluentTheme
import io.github.composefluent.component.Icon as FluentIcon
import io.github.composefluent.component.Text as FluentText
import io.github.composefluent.icons.Icons
import io.github.composefluent.icons.regular.Dismiss
import io.github.vinceglb.filekit.FileKit
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.dialogs.FileKitDialogSettings
import io.github.vinceglb.filekit.dialogs.FileKitMode
import io.github.vinceglb.filekit.dialogs.FileKitType
import io.github.vinceglb.filekit.dialogs.openFilePicker
import java.awt.Graphics2D
import java.awt.Image
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.UUID
import javax.imageio.ImageIO

internal data class PendingImageAttachment(
    val id: String = UUID.randomUUID().toString(),
    val path: Path,
    val mimeType: String,
    val fileName: String,
    val sizeBytes: Long,
    val width: Int? = null,
    val height: Int? = null,
    val isTemporary: Boolean = false,
) {
    fun toPreviewItem(): ImagePreviewItem = ImagePreviewItem(
        model = path.toFile(),
        title = fileName.ifBlank { path.fileName?.toString().orEmpty().ifBlank { "图片" } },
        subtitle = formatImageMetadataSubtitle(width, height, sizeBytes),
        localPath = path,
    )
}

internal data class PendingImageImportResult(
    val attachments: List<PendingImageAttachment>,
    val error: String? = null,
)

internal fun isPasteShortcut(
    key: Key,
    isCtrlPressed: Boolean,
    isMetaPressed: Boolean,
    isAltPressed: Boolean,
    isMacOs: Boolean,
    eventType: KeyEventType,
): Boolean {
    if (key != Key.V || isAltPressed || eventType != KeyEventType.KeyDown) return false
    return if (isMacOs) isMetaPressed && !isCtrlPressed else isCtrlPressed && !isMetaPressed
}

internal suspend fun chooseImageFiles(initialDirectory: Path? = null): List<Path> {
    val selected = FileKit.openFilePicker(
        type = FileKitType.File(SessionAttachmentStore.SUPPORTED_EXTENSIONS),
        mode = FileKitMode.Multiple(),
        directory = initialDirectory?.takeIf { Files.isDirectory(it) }?.let { PlatformFile(it.toFile()) },
        dialogSettings = FileKitDialogSettings(title = "选择图片"),
    ) ?: return emptyList()
    return selected.map { it.file.toPath().toAbsolutePath().normalize() }
}

internal fun importImagePaths(
    paths: List<Path>,
    currentCount: Int,
): PendingImageImportResult {
    if (paths.isEmpty()) return PendingImageImportResult(emptyList())
    val remaining = (SessionAttachmentStore.MAX_IMAGES_PER_MESSAGE - currentCount).coerceAtLeast(0)
    if (remaining == 0) {
        return PendingImageImportResult(
            attachments = emptyList(),
            error = "单条消息最多附加 ${SessionAttachmentStore.MAX_IMAGES_PER_MESSAGE} 张图片。",
        )
    }

    val accepted = mutableListOf<PendingImageAttachment>()
    val errors = mutableListOf<String>()
    var truncatedByLimit = false
    for (rawPath in paths) {
        if (accepted.size >= remaining) {
            truncatedByLimit = true
            break
        }
        val normalized = rawPath.toAbsolutePath().normalize()
        val displayName = normalized.fileName?.toString().orEmpty().ifBlank { normalized.toString() }
        if (!Files.isRegularFile(normalized)) {
            errors += "无法读取图片「$displayName」"
            continue
        }
        val sizeBytes = runCatching { Files.size(normalized) }.getOrDefault(-1L)
        if (sizeBytes <= 0L) {
            errors += "图片「$displayName」为空"
            continue
        }
        if (sizeBytes > SessionAttachmentStore.MAX_IMAGE_BYTES) {
            errors += "图片「$displayName」超过 ${SessionAttachmentStore.MAX_IMAGE_BYTES / (1024 * 1024)} MiB 上限"
            continue
        }
        val header = readHeaderBytes(normalized)
        val mimeType = SessionAttachmentStore.detectMimeType(displayName, header)
        if (mimeType == null) {
            errors += "不支持的图片格式：$displayName（仅支持 PNG、JPG、WebP、GIF）"
            continue
        }
        val dimensions = SessionAttachmentStore.probeDimensions(normalized)
        accepted += PendingImageAttachment(
            path = normalized,
            mimeType = mimeType,
            fileName = displayName,
            sizeBytes = sizeBytes,
            width = dimensions?.first,
            height = dimensions?.second,
            isTemporary = false,
        )
    }
    if (truncatedByLimit) {
        errors += "单条消息最多附加 ${SessionAttachmentStore.MAX_IMAGES_PER_MESSAGE} 张图片，超出部分已忽略"
    }
    return PendingImageImportResult(
        attachments = accepted,
        error = errors.takeIf { it.isNotEmpty() }?.joinToString("；"),
    )
}

internal fun readClipboardImages(currentCount: Int): PendingImageImportResult? {
    val transferable = runCatching {
        Toolkit.getDefaultToolkit().systemClipboard.getContents(null)
    }.getOrNull() ?: return null
    return importImagesFromTransferable(transferable, currentCount)
}

internal fun importImagesFromTransferable(
    transferable: Transferable,
    currentCount: Int,
): PendingImageImportResult? {
    if (transferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
        val files = runCatching {
            @Suppress("UNCHECKED_CAST")
            transferable.getTransferData(DataFlavor.javaFileListFlavor) as? List<File>
        }.getOrNull().orEmpty()
        val imagePaths = files.map { it.toPath().toAbsolutePath().normalize() }
            .filter { Files.isRegularFile(it) && SessionAttachmentStore.isSupportedImagePath(it) }
        if (imagePaths.isNotEmpty()) {
            return importImagePaths(imagePaths, currentCount)
        }
        // Only treat non-image file drops as an error when there are files and no plain text fallback.
        if (files.isNotEmpty() && !transferable.isDataFlavorSupported(DataFlavor.stringFlavor)) {
            return PendingImageImportResult(
                attachments = emptyList(),
                error = "仅支持添加 PNG、JPG、WebP、GIF 图片文件。",
            )
        }
    }

    if (transferable.isDataFlavorSupported(DataFlavor.imageFlavor)) {
        if (currentCount >= SessionAttachmentStore.MAX_IMAGES_PER_MESSAGE) {
            return PendingImageImportResult(
                attachments = emptyList(),
                error = "单条消息最多附加 ${SessionAttachmentStore.MAX_IMAGES_PER_MESSAGE} 张图片。",
            )
        }
        val awtImage = runCatching {
            transferable.getTransferData(DataFlavor.imageFlavor) as? Image
        }.getOrNull() ?: return null
        return runCatching {
            val buffered = toBufferedImage(awtImage)
            val bytes = ByteArrayOutputStream().use { out ->
                check(ImageIO.write(buffered, "png", out)) { "无法编码剪贴板图片。" }
                out.toByteArray()
            }
            if (bytes.size.toLong() > SessionAttachmentStore.MAX_IMAGE_BYTES) {
                return PendingImageImportResult(
                    attachments = emptyList(),
                    error = "剪贴板图片超过 ${SessionAttachmentStore.MAX_IMAGE_BYTES / (1024 * 1024)} MiB 上限。",
                )
            }
            val fileName = "clipboard-${Instant.now().toEpochMilli()}.png"
            val tempFile = createTempClipboardImageFile(fileName, bytes)
            PendingImageImportResult(
                attachments = listOf(
                    PendingImageAttachment(
                        path = tempFile,
                        mimeType = "image/png",
                        fileName = fileName,
                        sizeBytes = bytes.size.toLong(),
                        width = buffered.width,
                        height = buffered.height,
                        isTemporary = true,
                    ),
                ),
            )
        }.getOrElse { error ->
            PendingImageImportResult(
                attachments = emptyList(),
                error = "读取剪贴板图片失败：${error.message ?: error.toString()}",
            )
        }
    }

    return null
}

internal fun persistPendingImages(
    sessionFile: Path,
    pending: List<PendingImageAttachment>,
): List<ImageAttachment> {
    val persisted = mutableListOf<ImageAttachment>()
    for (item in pending) {
        persisted += SessionAttachmentStore.persistImageFile(
            sessionFile = sessionFile,
            sourceFile = item.path,
            displayName = item.fileName,
        )
    }
    cleanupTemporaryImages(pending)
    return persisted
}

internal fun cleanupTemporaryImages(pending: List<PendingImageAttachment>) {
    pending.filter { it.isTemporary }.forEach { item ->
        runCatching { Files.deleteIfExists(item.path) }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
internal fun Modifier.imageDropTarget(
    enabled: Boolean,
    onDraggingChanged: (Boolean) -> Unit,
    onDropTransferable: (Transferable) -> Unit,
): Modifier = this.dragAndDropTarget(
    shouldStartDragAndDrop = { event ->
        if (!enabled) return@dragAndDropTarget false
        runCatching {
            val t = event.awtTransferable
            t.isDataFlavorSupported(DataFlavor.javaFileListFlavor) ||
                t.isDataFlavorSupported(DataFlavor.imageFlavor)
        }.getOrDefault(false)
    },
    target = object : DragAndDropTarget {
        override fun onEntered(event: DragAndDropEvent) {
            if (enabled) onDraggingChanged(true)
        }

        override fun onExited(event: DragAndDropEvent) {
            onDraggingChanged(false)
        }

        override fun onEnded(event: DragAndDropEvent) {
            onDraggingChanged(false)
        }

        override fun onDrop(event: DragAndDropEvent): Boolean {
            onDraggingChanged(false)
            if (!enabled) return false
            val transferable = runCatching { event.awtTransferable }.getOrNull() ?: return false
            onDropTransferable(transferable)
            return true
        }
    },
)

@Composable
internal fun PendingImagesStrip(
    attachments: List<PendingImageAttachment>,
    enabled: Boolean,
    onRemove: (PendingImageAttachment) -> Unit,
    onPreview: (index: Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (attachments.isEmpty()) return
    val scrollState = rememberScrollState()
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(scrollState)
                .padding(bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            attachments.forEachIndexed { index, attachment ->
                PendingImageThumbnailCard(
                    attachment = attachment,
                    enabled = enabled,
                    onClick = { onPreview(index) },
                    onRemove = { onRemove(attachment) },
                )
            }
        }
        if (scrollState.maxValue > 0) {
            HorizontalScrollbar(
                adapter = rememberScrollbarAdapter(scrollState),
                modifier = Modifier.fillMaxWidth().height(10.dp),
            )
        }
    }
}

@Composable
private fun PendingImageThumbnailCard(
    attachment: PendingImageAttachment,
    enabled: Boolean,
    onClick: () -> Unit,
    onRemove: () -> Unit,
) {
    val shape = RoundedCornerShape(8.dp)
    val model = remember(attachment.path) { attachment.path.toFile() }
    Column(
        modifier = Modifier
            .width(88.dp)
            .clip(shape)
            .background(FluentTheme.colors.background.card.default, shape)
            .border(1.dp, FluentTheme.colors.stroke.card.default, shape)
            .clickable(onClick = onClick)
            .padding(4.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(FluentTheme.colors.background.layer.alt),
        ) {
            SubcomposeAsyncImage(
                model = model,
                contentDescription = attachment.fileName,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
                loading = {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        FluentText("…", style = FluentTheme.typography.caption)
                    }
                },
                error = {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        FluentText("!", style = FluentTheme.typography.caption, color = FluentTheme.colors.system.critical)
                    }
                },
            )
            if (enabled) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(3.dp)
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(FluentTheme.colors.background.solid.base.copy(alpha = 0.85f))
                        .clickable(onClick = onRemove),
                    contentAlignment = Alignment.Center,
                ) {
                    FluentIcon(
                        Icons.Default.Dismiss,
                        contentDescription = "移除图片",
                        modifier = Modifier.size(12.dp),
                    )
                }
            }
        }
        FluentText(
            text = attachment.fileName,
            style = FluentTheme.typography.caption,
            color = FluentTheme.colors.text.text.secondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun toBufferedImage(image: Image): BufferedImage {
    if (image is BufferedImage) return image
    val width = image.getWidth(null).coerceAtLeast(1)
    val height = image.getHeight(null).coerceAtLeast(1)
    val buffered = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
    val g: Graphics2D = buffered.createGraphics()
    try {
        g.drawImage(image, 0, 0, null)
    } finally {
        g.dispose()
    }
    return buffered
}

private fun createTempClipboardImageFile(fileName: String, bytes: ByteArray): Path {
    val tempDir = Path.of(System.getProperty("java.io.tmpdir"), "kzagent-clipboard-images")
    Files.createDirectories(tempDir)
    val target = tempDir.resolve("${UUID.randomUUID()}-$fileName").toAbsolutePath().normalize()
    Files.write(
        target,
        bytes,
        StandardOpenOption.CREATE,
        StandardOpenOption.TRUNCATE_EXISTING,
        StandardOpenOption.WRITE,
    )
    target.toFile().deleteOnExit()
    return target
}

private fun readHeaderBytes(path: Path): ByteArray = runCatching {
    Files.newInputStream(path).use { input ->
        val buf = ByteArray(16)
        val count = input.read(buf)
        if (count <= 0) ByteArray(0) else buf.copyOf(count)
    }
}.getOrDefault(ByteArray(0))
