package com.kzagent.kagent.desktop.update

import com.kzagent.kagent.config.AppDataDir
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.ntutn.updater.BrowserOpenError
import top.ntutn.updater.BrowserOpenResult
import top.ntutn.updater.BrowserOpener
import top.ntutn.updater.DownloadPhase
import top.ntutn.updater.DownloadResult
import top.ntutn.updater.DownloadedFile
import top.ntutn.updater.LinuxDebFallbackReason
import top.ntutn.updater.LinuxDebInstallOptions
import top.ntutn.updater.LinuxDebInstallResult
import top.ntutn.updater.UpdateCheckResult
import top.ntutn.updater.UpdateChecker
import top.ntutn.updater.UpdateDownloader
import top.ntutn.updater.UpdateOs
import top.ntutn.updater.UpdateRelease
import top.ntutn.updater.UpdateVersion
import top.ntutn.updater.UpdaterConfig
import top.ntutn.updater.createDesktopBrowserOpener
import top.ntutn.updater.createDesktopUpdateDownloader
import top.ntutn.updater.createUpdateChecker
import top.ntutn.updater.requestLinuxDebUpdateInstall
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Instant

sealed interface UpdateCheckUiState {
    data object Idle : UpdateCheckUiState
    data object Checking : UpdateCheckUiState
    data class UpToDate(val latestVersion: UpdateVersion) : UpdateCheckUiState
    data object NoMatchingPackage : UpdateCheckUiState
    data class Available(val release: UpdateRelease) : UpdateCheckUiState
    data class Failed(
        val message: String,
        val retryAt: Instant? = null,
    ) : UpdateCheckUiState
}

sealed interface UpdateDownloadUiState {
    data object Idle : UpdateDownloadUiState
    data class Downloading(
        val downloadedBytes: Long,
        val totalBytes: Long?,
        val phase: DownloadPhase,
    ) : UpdateDownloadUiState

    data object Cancelling : UpdateDownloadUiState
    data class Completed(val file: DownloadedFile) : UpdateDownloadUiState
    data class Failed(
        val message: String,
        val retryAt: Instant? = null,
    ) : UpdateDownloadUiState
}

sealed interface LinuxDebInstallUiState {
    data object Idle : LinuxDebInstallUiState
    data object Installing : LinuxDebInstallUiState
    data class Installed(
        val packageName: String,
        val installedVersion: String,
    ) : LinuxDebInstallUiState

    data class SavedToDownloads(
        val savedPath: String,
        val fileName: String,
        val reason: LinuxDebFallbackReason,
    ) : LinuxDebInstallUiState

    data object Cancelled : LinuxDebInstallUiState
    data class Failed(
        val message: String,
        val exitCode: Int? = null,
    ) : LinuxDebInstallUiState
}

data class DesktopUpdateSnapshot(
    val currentVersion: AppBuildVersion,
    val platformSupport: DesktopUpdateTargetResolution,
    val checkState: UpdateCheckUiState = UpdateCheckUiState.Idle,
    val downloadState: UpdateDownloadUiState = UpdateDownloadUiState.Idle,
    val linuxInstallState: LinuxDebInstallUiState = LinuxDebInstallUiState.Idle,
    val dialogVisible: Boolean = false,
    val browserDispatched: Boolean = false,
    val browserError: String? = null,
    val fileActionError: String? = null,
    val downloadedPackageId: String? = null,
) {
    val activeRelease: UpdateRelease?
        get() = (checkState as? UpdateCheckUiState.Available)?.release

    val supportsLinuxDebInstall: Boolean
        get() = activeRelease?.let { it.target.os == UpdateOs.Linux && it.packageType == "deb" } == true

    val canDismissDialog: Boolean
        get() = linuxInstallState !is LinuxDebInstallUiState.Installing
}

/**
 * 桌面端应用更新状态机与 SDK 资源宿主。
 *
 * 懒创建底层的 [UpdateChecker] 与 [UpdateDownloader]，确保未触发更新检查时不产生多余线程或网络连接；
 * 已创建的资源会在 [close] 中统一释放。
 */
internal class DesktopUpdateState(
    private val scope: CoroutineScope,
    val currentVersion: AppBuildVersion = AppBuildVersion.load(),
    val platformSupport: DesktopUpdateTargetResolution = resolveDesktopUpdateTarget(currentVersion),
    private val checkerFactory: (UpdaterConfig) -> UpdateChecker = { config -> createUpdateChecker(config) },
    private val downloaderFactory: () -> UpdateDownloader = {
        createDesktopUpdateDownloader(defaultUpdatesDirectory())
    },
    private val browserOpener: BrowserOpener = createDesktopBrowserOpener(
        allowInsecureHttp = (platformSupport as? DesktopUpdateTargetResolution.Supported)
            ?.config?.allowInsecureHttp == true,
    ),
    private val linuxDebInstaller: suspend (UpdateDownloader, DownloadedFile) -> LinuxDebInstallResult = { downloader, file ->
        requestLinuxDebUpdateInstall(downloader, file, LinuxDebInstallOptions())
    },
    private val revealFile: (Path) -> Boolean = ::revealFileInFileManager,
    private val openFile: (Path) -> Boolean = ::openLocalInstallerFile,
    private val nowProvider: () -> Instant = { Clock.System.now() },
) : AutoCloseable {
    private val _state = MutableStateFlow(
        DesktopUpdateSnapshot(
            currentVersion = currentVersion,
            platformSupport = platformSupport,
        ),
    )
    val state: StateFlow<DesktopUpdateSnapshot> = _state.asStateFlow()

    private val closed = AtomicBoolean(false)
    private val resourceLock = Any()
    private var checker: UpdateChecker? = null
    private var downloader: UpdateDownloader? = null

    private var checkJob: Job? = null
    private var downloadJob: Job? = null
    private var installJob: Job? = null

    fun checkForUpdates() {
        if (closed.get()) return
        val supported = platformSupport as? DesktopUpdateTargetResolution.Supported ?: return
        val current = _state.value
        if (current.checkState is UpdateCheckUiState.Checking) return
        if (current.downloadState is UpdateDownloadUiState.Downloading ||
            current.downloadState is UpdateDownloadUiState.Cancelling ||
            current.linuxInstallState is LinuxDebInstallUiState.Installing
        ) {
            _state.update { it.copy(dialogVisible = true) }
            return
        }

        val now = nowProvider()
        val retryAt = (current.checkState as? UpdateCheckUiState.Failed)?.retryAt
        if (retryAt != null && now < retryAt) {
            _state.update {
                it.copy(
                    checkState = UpdateCheckUiState.Failed(
                        message = "更新服务限流中${formatCooldownSuffix(retryAt, now)}",
                        retryAt = retryAt,
                    ),
                )
            }
            return
        }

        _state.update {
            it.copy(
                checkState = UpdateCheckUiState.Checking,
                browserDispatched = false,
                browserError = null,
                fileActionError = null,
            )
        }

        checkJob = scope.launch {
            try {
                val activeChecker = getOrCreateChecker(supported.config)
                val result = activeChecker.check()
                applyCheckResult(result)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _state.update {
                    it.copy(
                        checkState = UpdateCheckUiState.Failed(
                            message = "检查更新失败：${error.message ?: error::class.simpleName}",
                        ),
                    )
                }
            }
        }
    }

    private fun applyCheckResult(result: UpdateCheckResult) {
        val now = nowProvider()
        when (result) {
            is UpdateCheckResult.Available -> {
                _state.update { previous ->
                    val sameCompletedPackage = previous.downloadedPackageId == result.release.packageId &&
                        previous.downloadState is UpdateDownloadUiState.Completed
                    previous.copy(
                        checkState = UpdateCheckUiState.Available(result.release),
                        downloadState = if (sameCompletedPackage) previous.downloadState else UpdateDownloadUiState.Idle,
                        linuxInstallState = if (sameCompletedPackage) previous.linuxInstallState else LinuxDebInstallUiState.Idle,
                        downloadedPackageId = if (sameCompletedPackage) previous.downloadedPackageId else null,
                        dialogVisible = true,
                        browserDispatched = false,
                        browserError = null,
                        fileActionError = null,
                    )
                }
            }
            is UpdateCheckResult.UpToDate -> {
                _state.update {
                    it.copy(
                        checkState = UpdateCheckUiState.UpToDate(result.latest),
                        dialogVisible = false,
                    )
                }
            }
            UpdateCheckResult.NoMatchingPackage -> {
                _state.update {
                    it.copy(
                        checkState = UpdateCheckUiState.NoMatchingPackage,
                        dialogVisible = false,
                    )
                }
            }
            is UpdateCheckResult.Failed -> {
                _state.update {
                    it.copy(
                        checkState = UpdateCheckUiState.Failed(
                            message = formatUpdateError(result.error, now),
                            retryAt = result.error.retryAt,
                        ),
                        dialogVisible = false,
                    )
                }
            }
        }
    }

    fun openUpdateDialog() {
        if (_state.value.activeRelease != null) {
            _state.update { it.copy(dialogVisible = true, fileActionError = null) }
        }
    }

    fun dismissUpdateDialog() {
        _state.update { current ->
            if (!current.canDismissDialog) current else current.copy(dialogVisible = false)
        }
    }

    fun startDownload() {
        if (closed.get()) return
        val current = _state.value
        val release = current.activeRelease ?: return
        if (current.downloadState is UpdateDownloadUiState.Downloading ||
            current.downloadState is UpdateDownloadUiState.Cancelling ||
            current.linuxInstallState is LinuxDebInstallUiState.Installing
        ) {
            return
        }

        val now = nowProvider()
        val retryAt = (current.downloadState as? UpdateDownloadUiState.Failed)?.retryAt
        if (retryAt != null && now < retryAt) {
            _state.update {
                it.copy(
                    downloadState = UpdateDownloadUiState.Failed(
                        message = "下载服务限流中${formatCooldownSuffix(retryAt, now)}",
                        retryAt = retryAt,
                    ),
                )
            }
            return
        }

        _state.update {
            it.copy(
                downloadState = UpdateDownloadUiState.Downloading(
                    downloadedBytes = 0L,
                    totalBytes = release.packageSize,
                    phase = DownloadPhase.Downloading,
                ),
                linuxInstallState = LinuxDebInstallUiState.Idle,
                browserDispatched = false,
                browserError = null,
                fileActionError = null,
                downloadedPackageId = null,
            )
        }

        downloadJob = scope.launch {
            try {
                val activeDownloader = getOrCreateDownloader()
                val result = activeDownloader.download(release) { progress ->
                    _state.update { snapshot ->
                        if (snapshot.downloadState is UpdateDownloadUiState.Downloading) {
                            snapshot.copy(
                                downloadState = UpdateDownloadUiState.Downloading(
                                    downloadedBytes = progress.downloadedBytes,
                                    totalBytes = progress.totalBytes,
                                    phase = progress.phase,
                                ),
                            )
                        } else {
                            snapshot
                        }
                    }
                }
                when (result) {
                    is DownloadResult.Completed -> {
                        _state.update {
                            it.copy(
                                downloadState = UpdateDownloadUiState.Completed(result.file),
                                downloadedPackageId = release.packageId,
                            )
                        }
                    }
                    is DownloadResult.Failed -> {
                        val failedNow = nowProvider()
                        _state.update {
                            it.copy(
                                downloadState = UpdateDownloadUiState.Failed(
                                    message = formatDownloadError(result.error, failedNow),
                                    retryAt = result.error.retryAt,
                                ),
                            )
                        }
                    }
                }
            } catch (error: CancellationException) {
                _state.update { snapshot ->
                    if (snapshot.downloadState is UpdateDownloadUiState.Cancelling ||
                        snapshot.downloadState is UpdateDownloadUiState.Downloading
                    ) {
                        snapshot.copy(downloadState = UpdateDownloadUiState.Idle)
                    } else {
                        snapshot
                    }
                }
                throw error
            } catch (error: Exception) {
                _state.update {
                    it.copy(
                        downloadState = UpdateDownloadUiState.Failed(
                            message = "下载失败：${error.message ?: error::class.simpleName}",
                        ),
                    )
                }
            }
        }
    }

    fun cancelDownload() {
        val current = _state.value
        if (current.downloadState !is UpdateDownloadUiState.Downloading) return
        _state.update { it.copy(downloadState = UpdateDownloadUiState.Cancelling) }
        downloadJob?.cancel()
    }

    fun openDownloadInBrowser() {
        if (closed.get()) return
        val release = _state.value.activeRelease ?: return
        _state.update { it.copy(browserDispatched = false, browserError = null) }
        scope.launch {
            val result = try {
                browserOpener.open(release.downloadUrl)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _state.update {
                    it.copy(browserError = "无法启动系统浏览器：${error.message ?: error::class.simpleName}")
                }
                return@launch
            }
            when (result) {
                BrowserOpenResult.Dispatched -> {
                    _state.update { it.copy(browserDispatched = true, browserError = null) }
                }
                is BrowserOpenResult.Failed -> {
                    val message = when (result.reason) {
                        BrowserOpenError.UnsafeUrl -> "下载地址不符合安全要求，无法在浏览器中打开。"
                        BrowserOpenError.Unavailable -> "无法调用系统默认浏览器，请复制下方下载地址手动下载。"
                    }
                    _state.update { it.copy(browserDispatched = false, browserError = message) }
                }
            }
        }
    }

    fun installDownloadedLinuxDeb() {
        if (closed.get()) return
        val current = _state.value
        if (!current.supportsLinuxDebInstall) return
        if (current.linuxInstallState is LinuxDebInstallUiState.Installing) return
        val completed = current.downloadState as? UpdateDownloadUiState.Completed ?: return

        _state.update {
            it.copy(
                linuxInstallState = LinuxDebInstallUiState.Installing,
                fileActionError = null,
            )
        }

        installJob = scope.launch {
            try {
                if (!completed.file.exists()) {
                    _state.update {
                        it.copy(
                            downloadState = UpdateDownloadUiState.Idle,
                            downloadedPackageId = null,
                            linuxInstallState = LinuxDebInstallUiState.Failed(
                                message = "已下载的安装包已不存在，请重新下载。",
                            ),
                        )
                    }
                    return@launch
                }
                val activeDownloader = getOrCreateDownloader()
                val result = linuxDebInstaller(activeDownloader, completed.file)
                when (result) {
                    is LinuxDebInstallResult.Installed -> {
                        _state.update {
                            it.copy(
                                linuxInstallState = LinuxDebInstallUiState.Installed(
                                    packageName = result.packageName,
                                    installedVersion = result.installedVersion,
                                ),
                            )
                        }
                    }
                    is LinuxDebInstallResult.SavedToDownloads -> {
                        _state.update {
                            it.copy(
                                linuxInstallState = LinuxDebInstallUiState.SavedToDownloads(
                                    savedPath = result.savedPath,
                                    fileName = result.fileName,
                                    reason = result.reason,
                                ),
                            )
                        }
                    }
                    LinuxDebInstallResult.Cancelled -> {
                        _state.update {
                            it.copy(linuxInstallState = LinuxDebInstallUiState.Cancelled)
                        }
                    }
                    is LinuxDebInstallResult.Failed -> {
                        _state.update {
                            it.copy(
                                linuxInstallState = LinuxDebInstallUiState.Failed(
                                    message = formatLinuxDebInstallError(result.reason, result.exitCode),
                                    exitCode = result.exitCode,
                                ),
                            )
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _state.update {
                    it.copy(
                        linuxInstallState = LinuxDebInstallUiState.Failed(
                            message = "启动安装失败：${error.message ?: error::class.simpleName}",
                        ),
                    )
                }
            }
        }
    }

    fun revealDownloadedFile(customPath: String? = null) {
        val targetPath = resolveActionPath(customPath) ?: return
        _state.update { it.copy(fileActionError = null) }
        scope.launch {
            val exists = withContext(Dispatchers.IO) { Files.exists(targetPath) }
            if (!exists) {
                handleMissingDownloadedFile(customPath == null)
                return@launch
            }
            val opened = withContext(Dispatchers.IO) { revealFile(targetPath) }
            if (!opened) {
                _state.update {
                    it.copy(fileActionError = "无法自动打开文件管理器，请手动前往：${targetPath.parent ?: targetPath}")
                }
            }
        }
    }

    fun openDownloadedFile(customPath: String? = null) {
        val targetPath = resolveActionPath(customPath) ?: return
        _state.update { it.copy(fileActionError = null) }
        scope.launch {
            val exists = withContext(Dispatchers.IO) { Files.isRegularFile(targetPath) }
            if (!exists) {
                handleMissingDownloadedFile(customPath == null)
                return@launch
            }
            val opened = withContext(Dispatchers.IO) { openFile(targetPath) }
            if (!opened) {
                _state.update {
                    it.copy(fileActionError = "无法直接启动安装包，请点击「打开所在目录」后手动运行。")
                }
            }
        }
    }

    private fun resolveActionPath(customPath: String?): Path? {
        if (!customPath.isNullOrBlank()) return Path.of(customPath)
        val completed = _state.value.downloadState as? UpdateDownloadUiState.Completed ?: return null
        return Path.of(completed.file.localPath)
    }

    private fun handleMissingDownloadedFile(isSdkManagedFile: Boolean) {
        _state.update { current ->
            current.copy(
                downloadState = if (isSdkManagedFile) UpdateDownloadUiState.Idle else current.downloadState,
                downloadedPackageId = if (isSdkManagedFile) null else current.downloadedPackageId,
                fileActionError = "目标安装包已不存在，请重新下载。",
            )
        }
    }

    private fun getOrCreateChecker(config: UpdaterConfig): UpdateChecker = synchronized(resourceLock) {
        check(!closed.get()) { "更新管理器已关闭。" }
        checker ?: checkerFactory(config).also { checker = it }
    }

    private fun getOrCreateDownloader(): UpdateDownloader = synchronized(resourceLock) {
        check(!closed.get()) { "更新管理器已关闭。" }
        downloader ?: downloaderFactory().also { downloader = it }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        checkJob?.cancel()
        downloadJob?.cancel()
        val (checkerToClose, downloaderToClose) = synchronized(resourceLock) {
            val pair = checker to downloader
            checker = null
            downloader = null
            pair
        }
        runCatching { checkerToClose?.close() }
        runCatching { downloaderToClose?.close() }
    }

    companion object {
        fun defaultUpdatesDirectory(): File = AppDataDir.appDir().resolve("updates").toFile()
    }
}
