package com.kzagent.kagent.desktop.update

import top.ntutn.updater.TargetDetection
import top.ntutn.updater.UpdateOs
import top.ntutn.updater.UpdateTarget
import top.ntutn.updater.UpdateVersion
import top.ntutn.updater.UpdaterConfig
import top.ntutn.updater.detectUpdateTarget
import java.io.StringReader
import java.util.Properties

data class AppBuildVersion(
    val versionCode: Long,
    val versionName: String,
) {
    fun toUpdateVersion(): UpdateVersion = UpdateVersion(code = versionCode, name = versionName)

    companion object {
        private const val RESOURCE_PATH = "com/kzagent/kagent/app-version.properties"
        const val FALLBACK_VERSION_CODE = 3L
        const val FALLBACK_VERSION_NAME = "1.0.4"

        fun load(classLoader: ClassLoader = AppBuildVersion::class.java.classLoader): AppBuildVersion {
            val content = runCatching {
                classLoader.getResourceAsStream(RESOURCE_PATH)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            }.getOrNull() ?: return AppBuildVersion(FALLBACK_VERSION_CODE, FALLBACK_VERSION_NAME)
            return parse(content)
        }

        internal fun parse(propertiesText: String): AppBuildVersion {
            val props = Properties()
            runCatching { StringReader(propertiesText).use(props::load) }
            val code = props.getProperty("versionCode")?.trim()?.toLongOrNull()?.takeIf { it > 0L }
                ?: FALLBACK_VERSION_CODE
            val name = props.getProperty("versionName")?.trim()?.takeIf { it.isNotEmpty() }
                ?: FALLBACK_VERSION_NAME
            return AppBuildVersion(versionCode = code, versionName = name)
        }
    }
}

sealed interface DesktopUpdateTargetResolution {
    data class Supported(
        val config: UpdaterConfig,
        val target: UpdateTarget,
        val packageType: String,
    ) : DesktopUpdateTargetResolution

    data class Unsupported(
        val reason: String,
    ) : DesktopUpdateTargetResolution
}

internal object DesktopUpdateDefaults {
    const val BASE_URL = "https://zp.ntutn.top"
    const val SOFTWARE = "kzagent"
    const val PROP_BASE_URL = "kzagent.updater.baseUrl"
    const val PROP_SOFTWARE = "kzagent.updater.software"
    const val PROP_ALLOW_INSECURE_HTTP = "kzagent.updater.allowInsecureHttp"
}

/**
 * 与 build.gradle.kts 中 nativeDistributions.targetFormats 保持一致的桌面安装包类型映射。
 */
internal fun desktopPackageTypeForOs(os: UpdateOs): String? = when (os) {
    UpdateOs.Linux -> "deb"
    UpdateOs.Windows -> "exe"
    UpdateOs.MacOS -> "dmg"
    UpdateOs.Android -> null
}

internal fun resolveDesktopUpdateTarget(
    currentVersion: AppBuildVersion = AppBuildVersion.load(),
    detection: TargetDetection = detectUpdateTarget(),
    baseUrlOverride: String? = System.getProperty(DesktopUpdateDefaults.PROP_BASE_URL),
    softwareOverride: String? = System.getProperty(DesktopUpdateDefaults.PROP_SOFTWARE),
    allowInsecureHttp: Boolean = System.getProperty(DesktopUpdateDefaults.PROP_ALLOW_INSECURE_HTTP) == "true",
): DesktopUpdateTargetResolution {
    val target = when (detection) {
        is TargetDetection.Supported -> detection.target
        TargetDetection.UnsupportedPlatform -> {
            return DesktopUpdateTargetResolution.Unsupported("当前系统或 CPU 架构暂不支持应用内更新检测。")
        }
    }
    val packageType = desktopPackageTypeForOs(target.os)
        ?: return DesktopUpdateTargetResolution.Unsupported("当前平台（${target.os.name}）暂不支持桌面端更新检测。")

    val baseUrl = baseUrlOverride?.trim()?.takeIf { it.isNotEmpty() } ?: DesktopUpdateDefaults.BASE_URL
    val software = softwareOverride?.trim()?.takeIf { it.isNotEmpty() } ?: DesktopUpdateDefaults.SOFTWARE
    val config = runCatching {
        UpdaterConfig(
            baseUrl = baseUrl,
            software = software,
            currentVersion = currentVersion.toUpdateVersion(),
            target = target,
            packageType = packageType,
            allowInsecureHttp = allowInsecureHttp,
        )
    }.getOrElse { error ->
        return DesktopUpdateTargetResolution.Unsupported(
            "更新服务配置无效：${error.message ?: error::class.simpleName}",
        )
    }

    return DesktopUpdateTargetResolution.Supported(
        config = config,
        target = target,
        packageType = packageType,
    )
}
