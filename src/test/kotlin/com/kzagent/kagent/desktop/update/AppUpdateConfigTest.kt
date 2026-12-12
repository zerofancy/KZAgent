package com.kzagent.kagent.desktop.update

import top.ntutn.updater.TargetDetection
import top.ntutn.updater.UpdateArch
import top.ntutn.updater.UpdateOs
import top.ntutn.updater.UpdateTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppUpdateConfigTest {
    @Test
    fun `loads generated build metadata from classpath`() {
        val buildVersion = AppBuildVersion.load()
        assertEquals("1.0.2", buildVersion.versionName)
        assertEquals(1L, buildVersion.versionCode)
    }

    @Test
    fun `falls back safely when version properties are malformed`() {
        val invalid = AppBuildVersion.parse("versionCode=-5\nversionName=   \n")
        assertEquals(AppBuildVersion.FALLBACK_VERSION_CODE, invalid.versionCode)
        assertEquals(AppBuildVersion.FALLBACK_VERSION_NAME, invalid.versionName)

        val valid = AppBuildVersion.parse("versionCode=42\nversionName=2.3.4\n")
        assertEquals(42L, valid.versionCode)
        assertEquals("2.3.4", valid.versionName)
    }

    @Test
    fun `maps desktop OS to matching native distribution package type`() {
        assertEquals("deb", desktopPackageTypeForOs(UpdateOs.Linux))
        assertEquals("exe", desktopPackageTypeForOs(UpdateOs.Windows))
        assertEquals("dmg", desktopPackageTypeForOs(UpdateOs.MacOS))
        assertNull(desktopPackageTypeForOs(UpdateOs.Android))
    }

    @Test
    fun `resolves default updater config pointing to zp ntutn top and kzagent`() {
        val resolution = resolveDesktopUpdateTarget(
            currentVersion = AppBuildVersion(versionCode = 1L, versionName = "1.0.2"),
            detection = TargetDetection.Supported(UpdateTarget(UpdateOs.Linux, UpdateArch.X86_64)),
            baseUrlOverride = null,
            softwareOverride = null,
            allowInsecureHttp = false,
        )
        val supported = assertIs<DesktopUpdateTargetResolution.Supported>(resolution)
        assertEquals("https://zp.ntutn.top", supported.config.baseUrl)
        assertEquals("kzagent", supported.config.software)
        assertEquals("deb", supported.packageType)
        assertEquals(1L, supported.config.currentVersion.code)
        assertEquals("1.0.2", supported.config.currentVersion.name)
        assertFalse(supported.config.allowInsecureHttp)
    }

    @Test
    fun `reports unsupported when platform detection fails or http url is disallowed`() {
        val unsupportedPlatform = resolveDesktopUpdateTarget(
            currentVersion = AppBuildVersion(1L, "1.0.2"),
            detection = TargetDetection.UnsupportedPlatform,
            baseUrlOverride = null,
            softwareOverride = null,
            allowInsecureHttp = false,
        )
        assertIs<DesktopUpdateTargetResolution.Unsupported>(unsupportedPlatform)

        val insecureBlocked = resolveDesktopUpdateTarget(
            currentVersion = AppBuildVersion(1L, "1.0.2"),
            detection = TargetDetection.Supported(UpdateTarget(UpdateOs.Windows, UpdateArch.X86_64)),
            baseUrlOverride = "http://127.0.0.1:18082",
            softwareOverride = null,
            allowInsecureHttp = false,
        )
        val blocked = assertIs<DesktopUpdateTargetResolution.Unsupported>(insecureBlocked)
        assertTrue(blocked.reason.contains("更新服务配置无效"))
    }
}
