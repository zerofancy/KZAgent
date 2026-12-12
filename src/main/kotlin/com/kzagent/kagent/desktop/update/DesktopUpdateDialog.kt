package com.kzagent.kagent.desktop.update

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import io.github.composefluent.FluentTheme
import io.github.composefluent.background.Layer
import io.github.composefluent.component.AccentButton
import io.github.composefluent.component.Button
import io.github.composefluent.component.DialogSize
import io.github.composefluent.component.FluentDialog
import io.github.composefluent.component.InfoBar
import io.github.composefluent.component.InfoBarSeverity
import io.github.composefluent.component.ProgressBar
import io.github.composefluent.component.Text
import top.ntutn.updater.DownloadPhase
import top.ntutn.updater.UpdateRelease
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection

internal data class UpdateSettingsButtonPresentation(
    val text: String,
    val disabled: Boolean,
    val showSpinner: Boolean,
    val openProgressDialog: Boolean,
)

internal fun updateSettingsButtonPresentation(snapshot: DesktopUpdateSnapshot): UpdateSettingsButtonPresentation {
    if (snapshot.platformSupport is DesktopUpdateTargetResolution.Unsupported) {
        return UpdateSettingsButtonPresentation(
            text = "检查更新",
            disabled = true,
            showSpinner = false,
            openProgressDialog = false,
        )
    }
    return when {
        snapshot.linuxInstallState is LinuxDebInstallUiState.Installing -> UpdateSettingsButtonPresentation(
            text = "正在安装更新...",
            disabled = false,
            showSpinner = true,
            openProgressDialog = true,
        )
        snapshot.downloadState is UpdateDownloadUiState.Downloading ||
            snapshot.downloadState is UpdateDownloadUiState.Cancelling -> UpdateSettingsButtonPresentation(
            text = "查看下载进度",
            disabled = false,
            showSpinner = true,
            openProgressDialog = true,
        )
        snapshot.checkState is UpdateCheckUiState.Checking -> UpdateSettingsButtonPresentation(
            text = "正在检查更新...",
            disabled = true,
            showSpinner = true,
            openProgressDialog = false,
        )
        else -> UpdateSettingsButtonPresentation(
            text = "检查更新",
            disabled = false,
            showSpinner = false,
            openProgressDialog = false,
        )
    }
}

internal fun downloadCompletionSummary(release: UpdateRelease, fileName: String, sizeBytes: Long): String {
    val sizeText = formatUpdateByteSize(sizeBytes)
    val checksum = release.checksum
    val checksumNote = if (checksum != null) {
        "已通过 ${formatChecksumAlgorithmLabel(checksum)} 完整性校验。"
    } else {
        "发布方未提供校验摘要，请确认来源后安装。"
    }
    return "文件：$fileName（$sizeText）。$checksumNote"
}

@Composable
internal fun DesktopUpdateDialog(
    snapshot: DesktopUpdateSnapshot,
    onStartDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onOpenInBrowser: () -> Unit,
    onInstallLinuxDeb: () -> Unit,
    onRevealFile: (String?) -> Unit,
    onOpenFile: (String?) -> Unit,
    onDismiss: () -> Unit,
    onExitApplication: () -> Unit,
) {
    val release = snapshot.activeRelease
    if (!snapshot.dialogVisible || release == null) return

    var urlCopied by remember(release.packageId, snapshot.browserError) { mutableStateOf(false) }

    FluentDialog(
        visible = true,
        size = DialogSize.Max,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .onPreviewKeyEvent { event ->
                    if (event.key == Key.Escape && event.type == KeyEventType.KeyDown && snapshot.canDismissDialog) {
                        onDismiss()
                        true
                    } else {
                        false
                    }
                },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(FluentTheme.colors.background.layer.alt)
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "发现新版本 ${release.version.name}",
                        style = FluentTheme.typography.subtitle,
                    )
                    Text(
                        "当前版本 ${snapshot.currentVersion.versionName}（Build ${snapshot.currentVersion.versionCode}）" +
                            " → 新版本 ${release.version.name}（Build ${release.version.code}）",
                        style = FluentTheme.typography.caption,
                        color = FluentTheme.colors.text.text.secondary,
                    )
                }

                UpdateReleaseMetadataCard(release)

                val releaseNotes = release.description?.trim().orEmpty()
                if (releaseNotes.isNotEmpty()) {
                    UpdateReleaseNotesBox(releaseNotes)
                }

                UpdateDownloadAndInstallStatus(
                    snapshot = snapshot,
                    release = release,
                    urlCopied = urlCopied,
                    onCopyUrl = {
                        copyTextToClipboard(release.downloadUrl)
                        urlCopied = true
                    },
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(FluentTheme.colors.stroke.divider.default),
            )

            UpdateDialogActionsBar(
                snapshot = snapshot,
                onStartDownload = onStartDownload,
                onCancelDownload = onCancelDownload,
                onOpenInBrowser = onOpenInBrowser,
                onInstallLinuxDeb = onInstallLinuxDeb,
                onRevealFile = onRevealFile,
                onOpenFile = onOpenFile,
                onDismiss = onDismiss,
                onExitApplication = onExitApplication,
            )
        }
    }
}

@Composable
private fun UpdateReleaseMetadataCard(release: UpdateRelease) {
    val sizeText = release.packageSize?.let(::formatUpdateByteSize) ?: "未知大小"
    val checksumText = release.checksum?.let { formatChecksumAlgorithmLabel(it) } ?: "未提供校验摘要"
    Layer(
        modifier = Modifier.fillMaxWidth(),
        shape = FluentTheme.shapes.control,
        color = FluentTheme.colors.background.layer.default,
        border = BorderStroke(1.dp, FluentTheme.colors.stroke.card.default),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                release.distributionTitle.ifBlank { release.packageName },
                style = FluentTheme.typography.bodyStrong,
            )
            Text(
                "${release.packageName} · ${release.target.os.name} ${release.target.arch.name} · ${release.packageType} · $sizeText · 校验：$checksumText",
                style = FluentTheme.typography.caption,
                color = FluentTheme.colors.text.text.secondary,
            )
        }
    }
}

@Composable
private fun UpdateReleaseNotesBox(notes: String) {
    val scrollState = rememberScrollState()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("更新说明", style = FluentTheme.typography.bodyStrong)
        Layer(
            modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp, max = 200.dp),
            shape = FluentTheme.shapes.control,
            color = FluentTheme.colors.background.layer.default,
            border = BorderStroke(1.dp, FluentTheme.colors.stroke.card.default),
        ) {
            Box(modifier = Modifier.fillMaxWidth()) {
                SelectionContainer {
                    Text(
                        text = notes,
                        style = FluentTheme.typography.body,
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(scrollState)
                            .padding(start = 12.dp, top = 10.dp, end = 22.dp, bottom = 10.dp),
                    )
                }
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(scrollState),
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .fillMaxHeight()
                        .padding(vertical = 4.dp, horizontal = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun UpdateDownloadAndInstallStatus(
    snapshot: DesktopUpdateSnapshot,
    release: UpdateRelease,
    urlCopied: Boolean,
    onCopyUrl: () -> Unit,
) {
    when (val download = snapshot.downloadState) {
        UpdateDownloadUiState.Idle -> Unit
        is UpdateDownloadUiState.Downloading -> {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val total = download.totalBytes?.takeIf { it > 0L }
                if (download.phase == DownloadPhase.Finalizing) {
                    ProgressBar(modifier = Modifier.fillMaxWidth())
                    Text(
                        "正在校验文件完整性并完成写入...",
                        style = FluentTheme.typography.caption,
                        color = FluentTheme.colors.text.text.secondary,
                    )
                } else if (total != null) {
                    val fraction = (download.downloadedBytes.toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f)
                    val percent = (fraction * 100f).toInt()
                    ProgressBar(progress = fraction, modifier = Modifier.fillMaxWidth())
                    Text(
                        "正在下载：${formatUpdateByteSize(download.downloadedBytes)} / ${formatUpdateByteSize(total)}（$percent%）",
                        style = FluentTheme.typography.caption,
                        color = FluentTheme.colors.text.text.secondary,
                    )
                } else {
                    ProgressBar(modifier = Modifier.fillMaxWidth())
                    Text(
                        "正在下载：已接收 ${formatUpdateByteSize(download.downloadedBytes)}",
                        style = FluentTheme.typography.caption,
                        color = FluentTheme.colors.text.text.secondary,
                    )
                }
            }
        }
        UpdateDownloadUiState.Cancelling -> {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ProgressBar(modifier = Modifier.fillMaxWidth())
                Text(
                    "正在取消下载并清理临时文件...",
                    style = FluentTheme.typography.caption,
                    color = FluentTheme.colors.text.text.secondary,
                )
            }
        }
        is UpdateDownloadUiState.Completed -> {
            if (snapshot.linuxInstallState is LinuxDebInstallUiState.Idle) {
                InfoBar(
                    title = { Text("安装包已下载完成") },
                    message = {
                        Text(downloadCompletionSummary(release, download.file.fileName, download.file.sizeBytes))
                    },
                    severity = InfoBarSeverity.Success,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        is UpdateDownloadUiState.Failed -> {
            InfoBar(
                title = { Text("应用内下载失败") },
                message = { Text(download.message) },
                severity = InfoBarSeverity.Critical,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    when (val install = snapshot.linuxInstallState) {
        LinuxDebInstallUiState.Idle -> Unit
        LinuxDebInstallUiState.Installing -> {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ProgressBar(modifier = Modifier.fillMaxWidth())
                Text(
                    "正在请求系统管理员授权并安装 DEB 更新，请在系统认证窗口中确认...",
                    style = FluentTheme.typography.caption,
                    color = FluentTheme.colors.text.text.secondary,
                )
            }
        }
        is LinuxDebInstallUiState.Installed -> {
            InfoBar(
                title = { Text("更新安装完成") },
                message = {
                    Text("已安装 ${install.packageName}（${install.installedVersion}）。请退出当前旧版本并重新启动应用以生效。")
                },
                severity = InfoBarSeverity.Success,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        is LinuxDebInstallUiState.SavedToDownloads -> {
            InfoBar(
                title = { Text("已保存到下载目录") },
                message = {
                    SelectionContainer {
                        Text(
                            "${formatLinuxDebFallbackReason(install.reason)}，已将安装包保存至：${install.savedPath}",
                        )
                    }
                },
                severity = InfoBarSeverity.Warning,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        LinuxDebInstallUiState.Cancelled -> {
            InfoBar(
                title = { Text("已取消安装") },
                message = { Text("系统管理员授权已取消。你可以重新点击安装，或打开所在目录手动安装。") },
                severity = InfoBarSeverity.Informational,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        is LinuxDebInstallUiState.Failed -> {
            InfoBar(
                title = { Text("DEB 安装失败") },
                message = { Text(install.message) },
                severity = InfoBarSeverity.Critical,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    if (snapshot.browserDispatched) {
        InfoBar(
            title = { Text("已交由系统浏览器下载") },
            message = { Text("请在浏览器中查看下载进度并在下载完成后手动安装。") },
            severity = InfoBarSeverity.Informational,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    snapshot.browserError?.let { error ->
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            InfoBar(
                title = { Text("打开浏览器失败") },
                message = { Text(error) },
                severity = InfoBarSeverity.Warning,
                modifier = Modifier.fillMaxWidth(),
            )
            Layer(
                modifier = Modifier.fillMaxWidth(),
                shape = FluentTheme.shapes.control,
                color = FluentTheme.colors.background.layer.default,
                border = BorderStroke(1.dp, FluentTheme.colors.stroke.card.default),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SelectionContainer(modifier = Modifier.weight(1f)) {
                        Text(
                            release.downloadUrl,
                            style = FluentTheme.typography.caption,
                            color = FluentTheme.colors.text.text.secondary,
                        )
                    }
                    Button(onClick = onCopyUrl) {
                        Text(if (urlCopied) "已复制" else "复制地址")
                    }
                }
            }
        }
    }

    snapshot.fileActionError?.let { error ->
        InfoBar(
            title = { Text("文件操作提示") },
            message = { Text(error) },
            severity = InfoBarSeverity.Warning,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun UpdateDialogActionsBar(
    snapshot: DesktopUpdateSnapshot,
    onStartDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onOpenInBrowser: () -> Unit,
    onInstallLinuxDeb: () -> Unit,
    onRevealFile: (String?) -> Unit,
    onOpenFile: (String?) -> Unit,
    onDismiss: () -> Unit,
    onExitApplication: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when (val download = snapshot.downloadState) {
            UpdateDownloadUiState.Idle,
            is UpdateDownloadUiState.Failed,
            -> {
                Button(onClick = onDismiss) {
                    Text("稍后")
                }
                Button(onClick = onOpenInBrowser) {
                    Text(if (snapshot.browserError != null) "重试浏览器下载" else "浏览器下载")
                }
                AccentButton(onClick = onStartDownload) {
                    Text(if (download is UpdateDownloadUiState.Failed) "重试下载" else "下载更新")
                }
            }
            is UpdateDownloadUiState.Downloading -> {
                Button(onClick = onCancelDownload) {
                    Text("取消下载")
                }
                AccentButton(onClick = onDismiss) {
                    Text("后台下载")
                }
            }
            UpdateDownloadUiState.Cancelling -> {
                Button(onClick = {}, disabled = true) {
                    Text("正在取消...")
                }
            }
            is UpdateDownloadUiState.Completed -> {
                if (snapshot.supportsLinuxDebInstall) {
                    when (val install = snapshot.linuxInstallState) {
                        LinuxDebInstallUiState.Installing -> {
                            Button(onClick = {}, disabled = true) {
                                Text("正在安装更新...")
                            }
                        }
                        is LinuxDebInstallUiState.Installed -> {
                            Button(onClick = onDismiss) {
                                Text("稍后重启")
                            }
                            AccentButton(onClick = onExitApplication) {
                                Text("立即退出应用")
                            }
                        }
                        is LinuxDebInstallUiState.SavedToDownloads -> {
                            Button(onClick = onDismiss) {
                                Text("关闭")
                            }
                            AccentButton(onClick = { onRevealFile(install.savedPath) }) {
                                Text("打开下载目录")
                            }
                        }
                        LinuxDebInstallUiState.Idle,
                        LinuxDebInstallUiState.Cancelled,
                        is LinuxDebInstallUiState.Failed,
                        -> {
                            Button(onClick = onDismiss) {
                                Text("关闭")
                            }
                            Button(onClick = { onRevealFile(null) }) {
                                Text("打开所在目录")
                            }
                            AccentButton(onClick = onInstallLinuxDeb) {
                                Text(
                                    if (install is LinuxDebInstallUiState.Idle) "安装更新" else "重试安装",
                                )
                            }
                        }
                    }
                } else {
                    Button(onClick = onDismiss) {
                        Text("关闭")
                    }
                    Button(onClick = { onOpenFile(null) }) {
                        Text("打开安装包")
                    }
                    AccentButton(onClick = { onRevealFile(null) }) {
                        Text("打开所在目录")
                    }
                }
            }
        }
    }
}

private fun copyTextToClipboard(text: String) {
    runCatching {
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
    }
}
