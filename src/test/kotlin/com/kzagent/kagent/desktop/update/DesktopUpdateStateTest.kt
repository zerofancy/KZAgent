package com.kzagent.kagent.desktop.update

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import top.ntutn.updater.BrowserOpenError
import top.ntutn.updater.BrowserOpenResult
import top.ntutn.updater.BrowserOpener
import top.ntutn.updater.DownloadError
import top.ntutn.updater.DownloadErrorKind
import top.ntutn.updater.DownloadOptions
import top.ntutn.updater.DownloadPhase
import top.ntutn.updater.DownloadProgress
import top.ntutn.updater.DownloadResult
import top.ntutn.updater.DownloadedFile
import top.ntutn.updater.LinuxDebFallbackReason
import top.ntutn.updater.LinuxDebInstallError
import top.ntutn.updater.LinuxDebInstallResult
import top.ntutn.updater.TargetDetection
import top.ntutn.updater.UpdateArch
import top.ntutn.updater.UpdateCheckResult
import top.ntutn.updater.UpdateChecker
import top.ntutn.updater.UpdateChecksum
import top.ntutn.updater.UpdateChecksumAlgorithm
import top.ntutn.updater.UpdateDownloader
import top.ntutn.updater.UpdateError
import top.ntutn.updater.UpdateErrorKind
import top.ntutn.updater.UpdateOs
import top.ntutn.updater.UpdateRelease
import top.ntutn.updater.UpdateTarget
import top.ntutn.updater.UpdateVersion
import top.ntutn.updater.UpdaterConfig
import top.ntutn.updater.createDesktopUpdateDownloader
import top.ntutn.updater.createUpdateChecker
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopUpdateStateTest {
    private val linuxTarget = UpdateTarget(UpdateOs.Linux, UpdateArch.X86_64)
    private val windowsTarget = UpdateTarget(UpdateOs.Windows, UpdateArch.X86_64)
    private val baseVersion = AppBuildVersion(versionCode = 1L, versionName = "1.0.2")

    private fun supportedResolution(
        target: UpdateTarget = linuxTarget,
        baseUrl: String = "https://zp.ntutn.top",
        allowInsecureHttp: Boolean = false,
    ): DesktopUpdateTargetResolution.Supported {
        val resolved = resolveDesktopUpdateTarget(
            currentVersion = baseVersion,
            detection = TargetDetection.Supported(target),
            baseUrlOverride = baseUrl,
            softwareOverride = "kzagent",
            allowInsecureHttp = allowInsecureHttp,
        )
        return assertIs(resolved)
    }

    private fun sampleRelease(
        target: UpdateTarget = linuxTarget,
        packageType: String = "deb",
        checksum: UpdateChecksum? = UpdateChecksum(
            UpdateChecksumAlgorithm.Sha256,
            "a".repeat(64),
        ),
    ) = UpdateRelease(
        software = "kzagent",
        target = target,
        packageType = packageType,
        version = UpdateVersion(code = 2L, name = "1.0.3"),
        downloadUrl = "https://shared-files.ntutn.top/kzagent-1.0.3.$packageType",
        softwareDisplayName = "KZAgent",
        distributionTitle = "KZAgent 1.0.3",
        packageName = "KZAgent 1.0.3 ${target.os.name}",
        distributionId = "10",
        packageId = "20",
        publishedAt = Instant.parse("2026-12-12T06:00:00Z"),
        packageSize = 2048L,
        descriptionPlainText = "- 修复若干问题\n- 新增应用内更新",
        descriptionMarkdown = null,
        checksum = checksum,
    )

    @Test
    fun `lazy resource creation skips factories when never used and closes created resources once`() = runTest {
        var checkerCreated = 0
        var checkerClosed = 0
        var downloaderCreated = 0
        var downloaderClosed = 0

        val unusedState = DesktopUpdateState(
            scope = this,
            currentVersion = baseVersion,
            platformSupport = supportedResolution(),
            checkerFactory = {
                checkerCreated++
                FakeUpdateChecker(it, UpdateCheckResult.UpToDate(UpdateVersion(1L, "1.0.2"))) { checkerClosed++ }
            },
            downloaderFactory = {
                downloaderCreated++
                FakeUpdateDownloader(onClose = { downloaderClosed++ })
            },
            browserOpener = FakeBrowserOpener(),
        )
        unusedState.close()
        assertEquals(0, checkerCreated)
        assertEquals(0, downloaderCreated)

        val usedState = DesktopUpdateState(
            scope = this,
            currentVersion = baseVersion,
            platformSupport = supportedResolution(),
            checkerFactory = {
                checkerCreated++
                FakeUpdateChecker(it, UpdateCheckResult.Available(sampleRelease())) { checkerClosed++ }
            },
            downloaderFactory = {
                downloaderCreated++
                FakeUpdateDownloader(
                    result = DownloadResult.Completed(FakeDownloadedFile("/tmp/kzagent.deb")),
                    onClose = { downloaderClosed++ },
                )
            },
            browserOpener = FakeBrowserOpener(),
        )
        usedState.checkForUpdates()
        advanceUntilIdle()
        usedState.startDownload()
        advanceUntilIdle()
        usedState.close()
        usedState.close()

        assertEquals(1, checkerCreated)
        assertEquals(1, checkerClosed)
        assertEquals(1, downloaderCreated)
        assertEquals(1, downloaderClosed)
    }

    @Test
    fun `respects retryAt cooldown for check and download failures`() = runTest {
        var now = Instant.parse("2026-12-12T06:00:00Z")
        var checkCalls = 0
        var downloadCalls = 0
        val release = sampleRelease()

        val state = DesktopUpdateState(
            scope = this,
            currentVersion = baseVersion,
            platformSupport = supportedResolution(),
            checkerFactory = { config ->
                object : UpdateChecker {
                    override val config: UpdaterConfig = config
                    override suspend fun check(): UpdateCheckResult {
                        checkCalls++
                        return if (checkCalls == 1) {
                            UpdateCheckResult.Failed(
                                UpdateError(UpdateErrorKind.Http, httpStatus = 429, retryAt = now + 30.seconds),
                            )
                        } else {
                            UpdateCheckResult.Available(release)
                        }
                    }

                    override fun close() = Unit
                }
            },
            downloaderFactory = {
                object : UpdateDownloader {
                    override suspend fun download(
                        release: UpdateRelease,
                        onProgress: (DownloadProgress) -> Unit,
                    ): DownloadResult {
                        downloadCalls++
                        return DownloadResult.Failed(
                            DownloadError(DownloadErrorKind.Http, httpStatus = 429, retryAt = now + 20.seconds),
                        )
                    }

                    override suspend fun delete(file: DownloadedFile) = Unit
                    override suspend fun awaitIdle() = Unit
                    override fun close() = Unit
                }
            },
            browserOpener = FakeBrowserOpener(),
            nowProvider = { now },
        )

        state.checkForUpdates()
        advanceUntilIdle()
        assertEquals(1, checkCalls)
        assertIs<UpdateCheckUiState.Failed>(state.state.value.checkState)

        // 冷却期内再次点击不应发起新请求
        now += 10.seconds
        state.checkForUpdates()
        advanceUntilIdle()
        assertEquals(1, checkCalls)

        // 冷却期结束后允许重试并发现更新
        now += 25.seconds
        state.checkForUpdates()
        advanceUntilIdle()
        assertEquals(2, checkCalls)
        assertIs<UpdateCheckUiState.Available>(state.state.value.checkState)
        assertTrue(state.state.value.dialogVisible)

        // 下载遇到 429 同样遵守冷却期
        state.startDownload()
        advanceUntilIdle()
        assertEquals(1, downloadCalls)
        state.startDownload()
        advanceUntilIdle()
        assertEquals(1, downloadCalls)
        state.close()
    }

    @Test
    fun `cancelling in-flight download returns state to idle and browser fallback reports failure`() = runTest {
        val downloadStarted = CompletableDeferred<Unit>()
        val browserOpener = FakeBrowserOpener(BrowserOpenResult.Failed(BrowserOpenError.Unavailable))
        val state = DesktopUpdateState(
            scope = this,
            currentVersion = baseVersion,
            platformSupport = supportedResolution(),
            checkerFactory = { FakeUpdateChecker(it, UpdateCheckResult.Available(sampleRelease())) },
            downloaderFactory = {
                object : UpdateDownloader {
                    override suspend fun download(
                        release: UpdateRelease,
                        onProgress: (DownloadProgress) -> Unit,
                    ): DownloadResult {
                        onProgress(DownloadProgress(512L, 2048L, DownloadPhase.Downloading))
                        downloadStarted.complete(Unit)
                        awaitCancellation()
                    }

                    override suspend fun delete(file: DownloadedFile) = Unit
                    override suspend fun awaitIdle() = Unit
                    override fun close() = Unit
                }
            },
            browserOpener = browserOpener,
        )

        state.checkForUpdates()
        advanceUntilIdle()
        state.startDownload()
        downloadStarted.await()
        assertIs<UpdateDownloadUiState.Downloading>(state.state.value.downloadState)

        state.cancelDownload()
        advanceUntilIdle()
        assertIs<UpdateDownloadUiState.Idle>(state.state.value.downloadState)

        state.openDownloadInBrowser()
        advanceUntilIdle()
        assertFalse(state.state.value.browserDispatched)
        assertNotNull(state.state.value.browserError)
        assertTrue(state.state.value.dialogVisible)
        state.close()
    }

    @Test
    fun `linux deb install transitions cover installed, fallback, cancelled, failed and missing file`() = runTest {
        var fileExists = true
        var nextInstallResult: LinuxDebInstallResult = LinuxDebInstallResult.Cancelled
        val downloaded = FakeDownloadedFile("/tmp/kzagent_1.0.3_amd64.deb", existsCheck = { fileExists })

        val state = DesktopUpdateState(
            scope = this,
            currentVersion = baseVersion,
            platformSupport = supportedResolution(linuxTarget),
            checkerFactory = { FakeUpdateChecker(it, UpdateCheckResult.Available(sampleRelease(linuxTarget, "deb"))) },
            downloaderFactory = { FakeUpdateDownloader(DownloadResult.Completed(downloaded)) },
            browserOpener = FakeBrowserOpener(),
            linuxDebInstaller = { _, _ -> nextInstallResult },
        )

        state.checkForUpdates()
        advanceUntilIdle()
        state.startDownload()
        advanceUntilIdle()
        assertIs<UpdateDownloadUiState.Completed>(state.state.value.downloadState)

        // 用户取消提权
        state.installDownloadedLinuxDeb()
        advanceUntilIdle()
        assertIs<LinuxDebInstallUiState.Cancelled>(state.state.value.linuxInstallState)

        // 回退保存到下载目录
        nextInstallResult = LinuxDebInstallResult.SavedToDownloads(
            savedPath = "/home/user/Downloads/kzagent_1.0.3_amd64.deb",
            fileName = "kzagent_1.0.3_amd64.deb",
            reason = LinuxDebFallbackReason.ElevationUnavailable,
        )
        state.installDownloadedLinuxDeb()
        advanceUntilIdle()
        val saved = assertIs<LinuxDebInstallUiState.SavedToDownloads>(state.state.value.linuxInstallState)
        assertEquals("/home/user/Downloads/kzagent_1.0.3_amd64.deb", saved.savedPath)

        // 包管理器忙失败
        nextInstallResult = LinuxDebInstallResult.Failed(LinuxDebInstallError.PackageManagerBusy, exitCode = 100)
        state.installDownloadedLinuxDeb()
        advanceUntilIdle()
        val failed = assertIs<LinuxDebInstallUiState.Failed>(state.state.value.linuxInstallState)
        assertTrue(failed.message.contains("包管理器"))

        // 安装成功
        nextInstallResult = LinuxDebInstallResult.Installed("kzagent", "1.0.3")
        state.installDownloadedLinuxDeb()
        advanceUntilIdle()
        val installed = assertIs<LinuxDebInstallUiState.Installed>(state.state.value.linuxInstallState)
        assertEquals("kzagent", installed.packageName)

        // 若安装包被外部删除，再次安装时重置为可重新下载
        fileExists = false
        state.installDownloadedLinuxDeb()
        advanceUntilIdle()
        assertIs<UpdateDownloadUiState.Idle>(state.state.value.downloadState)
        val missingError = assertIs<LinuxDebInstallUiState.Failed>(state.state.value.linuxInstallState)
        assertTrue(missingError.message.contains("不存在"))
        state.close()
    }

    @Test
    fun `real kmp-updater checker and downloader verify sha256 download, reject mismatch and handle 404 without claiming up to date`() =
        runBlocking {
            val server = MockWebServer()
            val tempDir = createTempDirectory("kzagent-update-test")
            server.start()
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val payload = "kzagent-deb-binary-payload-v1.0.3".toByteArray()
                val sha256 = sha256Hex(payload)
                val downloadUrl = "$baseUrl/downloads/kzagent_1.0.3_amd64.deb"

                // 1) 404 SOFTWARE_NOT_FOUND 应明确报错，不得误报为已是最新
                server.enqueue(
                    MockResponse()
                        .setResponseCode(404)
                        .addHeader("Content-Type", "application/json")
                        .setBody("""{"error":{"code":"SOFTWARE_NOT_FOUND","message":"软件内部名不存在","field":null}}"""),
                )
                // 2) 404 NO_MATCHING_PACKAGE 应进入 NoMatchingPackage，不得误报为已是最新
                server.enqueue(
                    MockResponse()
                        .setResponseCode(404)
                        .addHeader("Content-Type", "application/json")
                        .setBody("""{"error":{"code":"NO_MATCHING_PACKAGE","message":"没有匹配的安装包","field":null}}"""),
                )
                // 3) 200 返回新版本（带 SHA-256 摘要）
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody(
                            """
                            {
                              "query": {"software": "kzagent", "os": "Linux", "arch": "X86_64", "packageType": "deb"},
                              "items": [{
                                "software": "kzagent",
                                "os": "Linux",
                                "arch": "X86_64",
                                "packageType": "deb",
                                "latest": {
                                  "softwareDisplayName": "KZAgent",
                                  "distributionId": "1",
                                  "distributionTitle": "KZAgent 1.0.3",
                                  "publishedAt": "2026-12-12T06:00:00Z",
                                  "packageId": "11",
                                  "packageName": "KZAgent Linux DEB",
                                  "packageType": "deb",
                                  "versionCode": "2",
                                  "versionName": "1.0.3",
                                  "downloadUrl": "$downloadUrl",
                                  "packageSize": "${payload.size}",
                                  "checksumAlgorithm": "sha256",
                                  "checksumValue": "$sha256",
                                  "descriptionMarkdown": "## 1.0.3",
                                  "descriptionPlainText": "修复问题并支持应用内更新"
                                }
                              }]
                            }
                            """.trimIndent(),
                        ),
                )
                // 3) 首次下载返回被篡改的内容，应触发摘要校验失败
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/octet-stream")
                        .setBody(Buffer().write("corrupted-payload-same-length-xx".toByteArray().copyOf(payload.size))),
                )
                // 4) 重试下载返回正确内容，应校验通过并落地文件
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/octet-stream")
                        .setBody(Buffer().write(payload)),
                )

                val realScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val resolution = supportedResolution(
                    target = linuxTarget,
                    baseUrl = baseUrl,
                    allowInsecureHttp = true,
                )
                val state = DesktopUpdateState(
                    scope = realScope,
                    currentVersion = baseVersion,
                    platformSupport = resolution,
                    checkerFactory = { createUpdateChecker(it) },
                    downloaderFactory = {
                        createDesktopUpdateDownloader(
                            directory = tempDir.toFile(),
                            options = DownloadOptions(allowInsecureHttp = true),
                        )
                    },
                    browserOpener = FakeBrowserOpener(),
                )
                try {
                    state.checkForUpdates()
                    awaitCondition { state.state.value.checkState is UpdateCheckUiState.Failed }
                    val notFound = assertIs<UpdateCheckUiState.Failed>(state.state.value.checkState)
                    assertTrue(notFound.message.contains("SOFTWARE_NOT_FOUND"))
                    assertFalse(state.state.value.dialogVisible)

                    state.checkForUpdates()
                    awaitCondition { state.state.value.checkState is UpdateCheckUiState.NoMatchingPackage }
                    assertFalse(state.state.value.dialogVisible)

                    state.checkForUpdates()
                    awaitCondition { state.state.value.checkState is UpdateCheckUiState.Available }
                    val request = server.takeRequest()
                    assertEquals("/api/v1/updates?software=kzagent&os=Linux&arch=X86_64&packageType=deb", request.path)
                    assertTrue(state.state.value.dialogVisible)

                    // 摘要不匹配必须报错并阻止交付文件
                    state.startDownload()
                    awaitCondition { state.state.value.downloadState is UpdateDownloadUiState.Failed }
                    val failedDownload = assertIs<UpdateDownloadUiState.Failed>(state.state.value.downloadState)
                    assertTrue(failedDownload.message.contains("校验失败"))

                    // 重试下载返回正确字节流，校验通过
                    state.startDownload()
                    awaitCondition { state.state.value.downloadState is UpdateDownloadUiState.Completed }
                    val completed = assertIs<UpdateDownloadUiState.Completed>(state.state.value.downloadState)
                    assertTrue(Files.isRegularFile(Path.of(completed.file.localPath)))
                    assertEquals(payload.size.toLong(), completed.file.sizeBytes)
                } finally {
                    state.close()
                    realScope.cancel()
                }
            } finally {
                server.shutdown()
                tempDir.toFile().deleteRecursively()
            }
        }

    @Test
    fun `completion summary never claims checksum verified when checksum is absent`() {
        val withChecksum = downloadCompletionSummary(sampleRelease(windowsTarget, "exe"), "KZAgent.exe", 1024L)
        assertTrue(withChecksum.contains("SHA-256"))

        val withoutChecksum = downloadCompletionSummary(
            sampleRelease(windowsTarget, "exe", checksum = null),
            "KZAgent.exe",
            1024L,
        )
        assertTrue(withoutChecksum.contains("未提供校验摘要"))
        assertFalse(withoutChecksum.contains("已通过"))
    }

    @Test
    fun `settings button presentation reflects unsupported, checking, downloading and installing states`() {
        val unsupported = DesktopUpdateSnapshot(
            currentVersion = baseVersion,
            platformSupport = DesktopUpdateTargetResolution.Unsupported("unsupported"),
        )
        assertTrue(updateSettingsButtonPresentation(unsupported).disabled)

        val checking = DesktopUpdateSnapshot(
            currentVersion = baseVersion,
            platformSupport = supportedResolution(),
            checkState = UpdateCheckUiState.Checking,
        )
        val checkingBtn = updateSettingsButtonPresentation(checking)
        assertTrue(checkingBtn.disabled)
        assertTrue(checkingBtn.showSpinner)

        val downloading = DesktopUpdateSnapshot(
            currentVersion = baseVersion,
            platformSupport = supportedResolution(),
            checkState = UpdateCheckUiState.Available(sampleRelease()),
            downloadState = UpdateDownloadUiState.Downloading(100L, 1000L, DownloadPhase.Downloading),
        )
        val downloadingBtn = updateSettingsButtonPresentation(downloading)
        assertFalse(downloadingBtn.disabled)
        assertTrue(downloadingBtn.openProgressDialog)
        assertNull(downloading.fileActionError)
    }

    private suspend fun awaitCondition(predicate: () -> Boolean) {
        withTimeout(10.seconds) {
            while (!predicate()) {
                kotlinx.coroutines.delay(20)
            }
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

private class FakeUpdateChecker(
    override val config: UpdaterConfig,
    private val result: UpdateCheckResult,
    private val onClose: () -> Unit = {},
) : UpdateChecker {
    override suspend fun check(): UpdateCheckResult = result
    override fun close() = onClose()
}

private class FakeUpdateDownloader(
    private val result: DownloadResult = DownloadResult.Failed(DownloadError(DownloadErrorKind.Network)),
    private val onClose: () -> Unit = {},
) : UpdateDownloader {
    override suspend fun download(
        release: UpdateRelease,
        onProgress: (DownloadProgress) -> Unit,
    ): DownloadResult = result

    override suspend fun delete(file: DownloadedFile) = Unit
    override suspend fun awaitIdle() = Unit
    override fun close() = onClose()
}

private class FakeBrowserOpener(
    private val result: BrowserOpenResult = BrowserOpenResult.Dispatched,
) : BrowserOpener {
    override suspend fun open(url: String): BrowserOpenResult = result
}

private class FakeDownloadedFile(
    override val localPath: String,
    override val fileName: String = Path.of(localPath).fileName.toString(),
    override val sizeBytes: Long = 2048L,
    private val existsCheck: () -> Boolean = { true },
) : DownloadedFile {
    override suspend fun exists(): Boolean = existsCheck()
}
