package com.kzagent.kagent.agent

import com.kzagent.kagent.llm.ImageAttachment
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.Base64
import java.util.Locale
import java.util.UUID
import javax.imageio.ImageIO

object SessionAttachmentFiles {
    fun forSession(sessionFile: Path): Path =
        sessionFile.resolveSibling("${sessionFile.fileName}.attachments")
}

object SessionAttachmentStore {
    const val MAX_IMAGE_BYTES: Long = 20L * 1024L * 1024L
    const val MAX_IMAGES_PER_MESSAGE: Int = 10

    val SUPPORTED_EXTENSIONS: Set<String> = setOf("png", "jpg", "jpeg", "webp", "gif")

    val SUPPORTED_MIME_TYPES: Set<String> = setOf(
        "image/png",
        "image/jpeg",
        "image/webp",
        "image/gif",
    )

    fun isSupportedImagePath(path: Path): Boolean {
        val ext = extensionOf(path.fileName?.toString().orEmpty())
        return ext in SUPPORTED_EXTENSIONS
    }

    fun detectMimeType(fileName: String, headerBytes: ByteArray = ByteArray(0)): String? {
        detectMimeFromMagic(headerBytes)?.let { return it }
        return when (extensionOf(fileName)) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            else -> null
        }
    }

    fun extensionForMimeType(mimeType: String): String = when (mimeType.lowercase(Locale.ROOT)) {
        "image/png" -> "png"
        "image/jpeg" -> "jpg"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        else -> "png"
    }

    fun persistImageFile(
        sessionFile: Path,
        sourceFile: Path,
        displayName: String? = null,
    ): ImageAttachment {
        val normalized = sourceFile.toAbsolutePath().normalize()
        require(Files.isRegularFile(normalized)) { "图片文件不存在或不可读：${normalized.fileName ?: normalized}" }
        val sizeBytes = Files.size(normalized)
        require(sizeBytes > 0L) { "图片文件为空：${normalized.fileName ?: normalized}" }
        require(sizeBytes <= MAX_IMAGE_BYTES) {
            "图片「${normalized.fileName ?: normalized}」超过大小上限（最大 ${MAX_IMAGE_BYTES / (1024 * 1024)} MiB）。"
        }
        val header = readHeader(normalized)
        val fileName = displayName?.takeIf(String::isNotBlank) ?: normalized.fileName?.toString().orEmpty().ifBlank { "image" }
        val mimeType = detectMimeType(fileName, header)
            ?: throw IllegalArgumentException("不支持的图片格式：$fileName（仅支持 PNG、JPG、WebP、GIF）")

        val attachmentsDir = SessionAttachmentFiles.forSession(sessionFile)
        Files.createDirectories(attachmentsDir)
        val ext = extensionForMimeType(mimeType)
        val target = attachmentsDir.resolve("img-${UUID.randomUUID()}.$ext").toAbsolutePath().normalize()
        Files.copy(normalized, target, StandardCopyOption.REPLACE_EXISTING)
        val dimensions = probeDimensions(target)
        return ImageAttachment(
            path = target.toString(),
            mimeType = mimeType,
            fileName = fileName,
            sizeBytes = sizeBytes,
            width = dimensions?.first,
            height = dimensions?.second,
        )
    }

    fun persistImageBytes(
        sessionFile: Path,
        bytes: ByteArray,
        mimeType: String,
        fileName: String,
    ): ImageAttachment {
        require(bytes.isNotEmpty()) { "图片数据为空。" }
        require(bytes.size.toLong() <= MAX_IMAGE_BYTES) {
            "图片「$fileName」超过大小上限（最大 ${MAX_IMAGE_BYTES / (1024 * 1024)} MiB）。"
        }
        val resolvedMime = detectMimeType(fileName, bytes.copyOf(minOf(bytes.size, 16)))
            ?: mimeType.lowercase(Locale.ROOT).takeIf { it in SUPPORTED_MIME_TYPES }
            ?: throw IllegalArgumentException("不支持的图片格式：$mimeType（仅支持 PNG、JPG、WebP、GIF）")

        val attachmentsDir = SessionAttachmentFiles.forSession(sessionFile)
        Files.createDirectories(attachmentsDir)
        val ext = extensionForMimeType(resolvedMime)
        val safeName = fileName.ifBlank { "image.$ext" }
        val target = attachmentsDir.resolve("img-${UUID.randomUUID()}.$ext").toAbsolutePath().normalize()
        Files.write(
            target,
            bytes,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
        )
        val dimensions = probeDimensions(bytes)
        return ImageAttachment(
            path = target.toString(),
            mimeType = resolvedMime,
            fileName = safeName,
            sizeBytes = bytes.size.toLong(),
            width = dimensions?.first,
            height = dimensions?.second,
        )
    }

    fun toStoredPath(sessionFile: Path, attachmentPath: String): String {
        val attachmentsDir = SessionAttachmentFiles.forSession(sessionFile).toAbsolutePath().normalize()
        val candidate = runCatching { Path.of(attachmentPath).toAbsolutePath().normalize() }.getOrNull()
            ?: return attachmentPath
        return if (candidate.startsWith(attachmentsDir)) {
            attachmentsDir.relativize(candidate).toString().replace('\\', '/')
        } else {
            candidate.toString()
        }
    }

    fun resolveStoredPath(sessionFile: Path, storedPath: String): String {
        val trimmed = storedPath.trim()
        if (trimmed.isEmpty()) return ""
        val parsed = runCatching { Path.of(trimmed) }.getOrNull() ?: return trimmed
        if (parsed.isAbsolute) return parsed.normalize().toString()
        val attachmentsDir = SessionAttachmentFiles.forSession(sessionFile).toAbsolutePath().normalize()
        return attachmentsDir.resolve(parsed).normalize().toString()
    }

    fun readAsDataUrl(attachment: ImageAttachment): String? {
        val path = runCatching { Path.of(attachment.path) }.getOrNull() ?: return null
        if (!Files.isRegularFile(path)) return null
        val size = runCatching { Files.size(path) }.getOrNull() ?: return null
        if (size <= 0L || size > MAX_IMAGE_BYTES) return null
        val bytes = runCatching { Files.readAllBytes(path) }.getOrNull() ?: return null
        val mime = attachment.mimeType.takeIf { it.isNotBlank() }
            ?: detectMimeType(attachment.fileName, bytes.copyOf(minOf(bytes.size, 16)))
            ?: "image/png"
        val encoded = Base64.getEncoder().encodeToString(bytes)
        return "data:$mime;base64,$encoded"
    }

    fun probeDimensions(path: Path): Pair<Int, Int>? = runCatching {
        Files.newInputStream(path).use { input ->
            ImageIO.createImageInputStream(input)?.use { stream ->
                val readers = ImageIO.getImageReaders(stream)
                if (!readers.hasNext()) return@runCatching null
                val reader = readers.next()
                try {
                    reader.input = stream
                    reader.getWidth(0) to reader.getHeight(0)
                } finally {
                    reader.dispose()
                }
            }
        }
    }.getOrNull()

    fun probeDimensions(bytes: ByteArray): Pair<Int, Int>? = runCatching {
        ByteArrayInputStream(bytes).use { input ->
            ImageIO.createImageInputStream(input)?.use { stream ->
                val readers = ImageIO.getImageReaders(stream)
                if (!readers.hasNext()) return@runCatching null
                val reader = readers.next()
                try {
                    reader.input = stream
                    reader.getWidth(0) to reader.getHeight(0)
                } finally {
                    reader.dispose()
                }
            }
        }
    }.getOrNull()

    private fun readHeader(path: Path): ByteArray = runCatching {
        Files.newInputStream(path).use { input ->
            val buf = ByteArray(16)
            val count = input.read(buf)
            if (count <= 0) ByteArray(0) else buf.copyOf(count)
        }
    }.getOrDefault(ByteArray(0))

    private fun detectMimeFromMagic(bytes: ByteArray): String? {
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() &&
            bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() &&
            bytes[7] == 0x0A.toByte()
        ) {
            return "image/png"
        }
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()
        ) {
            return "image/jpeg"
        }
        if (bytes.size >= 6 &&
            bytes[0] == 'G'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == '8'.code.toByte() &&
            (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
            bytes[5] == 'a'.code.toByte()
        ) {
            return "image/gif"
        }
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() &&
            bytes[11] == 'P'.code.toByte()
        ) {
            return "image/webp"
        }
        return null
    }

    private fun extensionOf(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot < 0 || dot == name.lastIndex) return ""
        return name.substring(dot + 1).lowercase(Locale.ROOT)
    }
}
