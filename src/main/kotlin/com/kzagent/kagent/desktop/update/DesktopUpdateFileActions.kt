package com.kzagent.kagent.desktop.update

import top.ntutn.updater.DownloadError
import top.ntutn.updater.DownloadErrorKind
import top.ntutn.updater.LinuxDebFallbackReason
import top.ntutn.updater.LinuxDebInstallError
import top.ntutn.updater.UpdateChecksum
import top.ntutn.updater.UpdateChecksumAlgorithm
import top.ntutn.updater.UpdateError
import top.ntutn.updater.UpdateErrorKind
import java.awt.Desktop
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.time.Instant

internal fun revealFileInFileManager(
    path: Path,
    osName: String = System.getProperty("os.name").orEmpty(),
): Boolean {
    val normalized = path.toAbsolutePath().normalize()
    val exists = Files.exists(normalized)
    val directory = if (Files.isDirectory(normalized)) normalized else normalized.parent ?: return false
    if (!Files.exists(directory)) return false

    val os = osName.lowercase(Locale.ROOT)
    return when {
        os.contains("win") -> {
            if (exists && !Files.isDirectory(normalized)) {
                runNonBlockingCommand(listOf("explorer.exe", "/select,${normalized}"))
            } else {
                openWithDesktopApi(directory) || runNonBlockingCommand(listOf("explorer.exe", directory.toString()))
            }
        }
        os.contains("mac") -> {
            val command = if (exists && !Files.isDirectory(normalized)) {
                listOf("open", "-R", normalized.toString())
            } else {
                listOf("open", directory.toString())
            }
            runNonBlockingCommand(command) || openWithDesktopApi(directory)
        }
        else -> {
            // Linux 上优先 xdg-open / Desktop.open 打开所在目录，避免仅聚焦失败时无响应。
            openWithDesktopApi(directory) || runNonBlockingCommand(listOf("xdg-open", directory.toString()))
        }
    }
}

internal fun openLocalInstallerFile(
    path: Path,
    osName: String = System.getProperty("os.name").orEmpty(),
): Boolean {
    val normalized = path.toAbsolutePath().normalize()
    if (!Files.isRegularFile(normalized)) return false
    if (openWithDesktopApi(normalized)) return true
    val os = osName.lowercase(Locale.ROOT)
    return when {
        os.contains("mac") -> runNonBlockingCommand(listOf("open", normalized.toString()))
        os.contains("win") -> runNonBlockingCommand(listOf("explorer.exe", normalized.toString()))
        else -> runNonBlockingCommand(listOf("xdg-open", normalized.toString()))
    }
}

private fun openWithDesktopApi(path: Path): Boolean = runCatching {
    if (!Desktop.isDesktopSupported()) return false
    val desktop = Desktop.getDesktop()
    if (!desktop.isSupported(Desktop.Action.OPEN)) return false
    desktop.open(path.toFile())
    true
}.getOrDefault(false)

private fun runNonBlockingCommand(command: List<String>): Boolean = runCatching {
    val process = ProcessBuilder(command)
        .redirectErrorStream(true)
        .start()
    // 短暂等待以捕获立即可见的启动失败（例如可执行文件退出非 0），不阻塞等待文件管理器退出。
    if (process.waitFor(250, TimeUnit.MILLISECONDS)) {
        process.exitValue() == 0
    } else {
        true
    }
}.getOrDefault(false)

internal fun formatUpdateByteSize(bytes: Long): String {
    if (bytes < 0L) return "0 B"
    if (bytes < 1024L) return "$bytes B"
    val kib = bytes / 1024.0
    if (kib < 1024.0) return String.format(Locale.ROOT, "%.1f KiB", kib)
    val mib = kib / 1024.0
    if (mib < 1024.0) return String.format(Locale.ROOT, "%.1f MiB", mib)
    val gib = mib / 1024.0
    return String.format(Locale.ROOT, "%.2f GiB", gib)
}

internal fun formatChecksumAlgorithmLabel(checksum: UpdateChecksum): String = when (checksum.algorithm) {
    UpdateChecksumAlgorithm.Sha256 -> "SHA-256"
    UpdateChecksumAlgorithm.Sha512 -> "SHA-512"
}

internal fun formatCooldownSuffix(retryAt: Instant?, now: Instant): String {
    if (retryAt == null) return ""
    val seconds = (retryAt - now).inWholeSeconds
    return if (seconds > 0L) "，请约 $seconds 秒后再试。" else ""
}

internal fun formatUpdateError(error: UpdateError, now: Instant): String {
    val cooldown = formatCooldownSuffix(error.retryAt, now)
    return when (error.kind) {
        UpdateErrorKind.Network -> "无法连接到更新服务器，请检查网络后重试。"
        UpdateErrorKind.Timeout -> "检查更新超时，请稍后重试。"
        UpdateErrorKind.ServiceUnavailable -> "更新服务暂不可用，请稍后重试$cooldown"
        UpdateErrorKind.AmbiguousLatest -> "更新服务返回了多个最高版本包，请联系管理员修正发布数据。"
        UpdateErrorKind.ServiceConfiguration -> {
            if (error.serviceCode == "SOFTWARE_NOT_FOUND") {
                "更新服务中尚未注册该软件（SOFTWARE_NOT_FOUND），请待服务端建档发布后再试。"
            } else {
                val detail = error.serviceCode?.let { "（$it）" }.orEmpty()
                "更新请求参数无效$detail，请联系维护者检查配置。"
            }
        }
        UpdateErrorKind.InvalidResponse -> "更新服务返回了无法解析或校验不合法的响应，请稍后重试。"
        UpdateErrorKind.UnsafeDownloadUrl -> "更新服务返回了不安全的下载地址，已拒绝该更新。"
        UpdateErrorKind.Closed -> "更新检查器已关闭。"
        UpdateErrorKind.Http -> {
            val statusText = error.httpStatus?.let { "HTTP $it" } ?: "请求失败"
            if (error.httpStatus == 429) {
                "请求过于频繁（HTTP 429）${cooldown.ifEmpty { "，请稍后重试。" }}"
            } else {
                "检查更新失败（$statusText）${cooldown.ifEmpty { "。" }}"
            }
        }
    }
}

internal fun formatDownloadError(error: DownloadError, now: Instant): String {
    val cooldown = formatCooldownSuffix(error.retryAt, now)
    return when (error.kind) {
        DownloadErrorKind.Network -> "下载中断或网络异常，请重试或改用浏览器下载。"
        DownloadErrorKind.Timeout -> "下载连接或读取超时，请重试或改用浏览器下载。"
        DownloadErrorKind.Http -> {
            if (error.httpStatus == 429) {
                "下载请求过于频繁（HTTP 429）${cooldown.ifEmpty { "，请稍后重试。" }}"
            } else {
                val statusText = error.httpStatus?.let { "HTTP $it" } ?: "请求失败"
                "下载失败（$statusText），请重试或改用浏览器下载。"
            }
        }
        DownloadErrorKind.UnsafeUrl -> "下载地址不符合安全要求，已阻止下载。"
        DownloadErrorKind.TooManyRedirects -> "下载跳转次数过多，建议改用浏览器下载。"
        DownloadErrorKind.UnsupportedContent -> "下载链接返回了网页或非安装包内容，建议改用浏览器下载。"
        DownloadErrorKind.EmptyFile -> "下载到的文件为空，请重试或改用浏览器下载。"
        DownloadErrorKind.SizeMismatch -> "下载文件大小与服务端声明不一致，已清理临时文件，请重试。"
        DownloadErrorKind.TooLarge -> "安装包体积超过应用内下载限制，请改用浏览器下载。"
        DownloadErrorKind.InsufficientSpace -> "磁盘可用空间不足，请清理空间后重试。"
        DownloadErrorKind.FileIo -> "写入本地更新文件失败，请检查目录权限后重试。"
        DownloadErrorKind.ChecksumMismatch -> "文件摘要校验失败，安装包可能已损坏或被篡改，已清理临时文件。"
        DownloadErrorKind.Busy -> "当前已有下载任务在进行中。"
        DownloadErrorKind.Closed -> "下载器已关闭。"
    }
}

internal fun formatLinuxDebInstallError(error: LinuxDebInstallError, exitCode: Int?): String {
    val codeSuffix = exitCode?.let { "（退出码 $it）" }.orEmpty()
    return when (error) {
        LinuxDebInstallError.UnsupportedFile -> "当前文件不是有效的 DEB 安装包。"
        LinuxDebInstallError.FileUnavailable -> "已下载的安装包已不存在或无法读取，请重新下载。"
        LinuxDebInstallError.InvalidDeb -> "安装包校验失败，不是合法的 DEB 归档。"
        LinuxDebInstallError.ArchitectureMismatch -> "安装包架构与当前系统不兼容。"
        LinuxDebInstallError.AuthorizationDenied -> "未获得系统管理员授权，无法安装更新。"
        LinuxDebInstallError.PackageManagerBusy -> "系统包管理器（apt/dpkg）正被其他进程占用，请稍后重试。"
        LinuxDebInstallError.InstallFailed -> "系统安装 DEB 失败$codeSuffix，你可以打开下载目录手动安装。"
        LinuxDebInstallError.FallbackSaveFailed -> "无法自动安装，且保存到下载目录失败，请尝试浏览器下载。"
        LinuxDebInstallError.Busy -> "已有安装任务正在进行中。"
    }
}

internal fun formatLinuxDebFallbackReason(reason: LinuxDebFallbackReason): String = when (reason) {
    LinuxDebFallbackReason.UnsupportedPlatform -> "当前系统不支持直接安装 DEB"
    LinuxDebFallbackReason.InstallerUnavailable -> "未检测到系统 DEB 安装工具（apt-get / dpkg）"
    LinuxDebFallbackReason.ElevationUnavailable -> "未检测到可用的图形提权认证代理（pkexec / polkit）"
}
