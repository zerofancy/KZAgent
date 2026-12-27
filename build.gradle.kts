import org.jetbrains.compose.desktop.application.dsl.AotMode
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask
import org.jetbrains.compose.desktop.application.tasks.AbstractProguardTask
import org.gradle.api.tasks.Exec
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.compose.desktop.keep.kit)
}

val appVersionName = "1.0.6"
val appVersionCode = 5L

group = "com.kzagent"
version = appVersionName

tasks.withType<JavaExec>().configureEach {
    standardInput = System.`in`
}

val isMacOs = System.getProperty("os.name").lowercase().contains("mac")
val isWindows = System.getProperty("os.name").lowercase().contains("windows")
val isLinux = System.getProperty("os.name").lowercase().contains("linux")
val windowsPackageVersion = appVersionName
val windowsUpgradeUuid = "ca802488-32a0-4ea6-9d9f-d0d6b7c30f64"

fun desktopRenderingJvmArgs(): List<String> = buildList {
    // macOS keeps the software renderer fallback because hardware rendering has
    // previously prevented the Swing-hosted Compose window from appearing.
//    if (isMacOs) {
//        add("-Dskiko.renderApi=SOFTWARE_COMPAT")
//        add("-Dsun.java2d.opengl=false")
//        add("-Dsun.java2d.metal=false")
//    }
}

fun platformDesktopJvmArgs(): List<String> = buildList {
    // Skiko and JNA load native libraries from the unnamed module on JDK 25.
    add("--enable-native-access=ALL-UNNAMED")
    if (isMacOs) {
        add("-Dapple.awt.application.name=KZAgent")
        add("-Dapple.awt.UIElement=false")
        add("-Xdock:name=KZAgent")
    }
    addAll(desktopRenderingJvmArgs())
}

val jvmVersion = libs.versions.jvm.target.get()
val packagingJvmVersion = libs.versions.jvm.packaging.get()

// Default to JDK 25 AOT prebuild for Release distributions; allow overriding via
// `-Pcompose.aot.mode=aot|appcds|appcds-auto|none` (e.g., headless builds without a display).
val releaseAotMode: AotMode = when (
    providers.gradleProperty("compose.aot.mode").orNull?.trim()?.lowercase()
) {
    null, "", "aot", "aot-prebuild" -> AotMode.AotPrebuild
    "appcds", "appcds-prebuild" -> AotMode.AppCdsPrebuild
    "appcds-auto" -> AotMode.AppCdsAuto
    "none", "off", "false" -> AotMode.None
    else -> error(
        "Unsupported -Pcompose.aot.mode value. Expected one of: aot, appcds, appcds-auto, none.",
    )
}
val releaseAotLogging: Boolean = providers.gradleProperty("compose.aot.logging")
    .map(String::toBoolean)
    .getOrElse(false)

val packagingJavaHome = javaToolchains.launcherFor {
    languageVersion.set(JavaLanguageVersion.of(packagingJvmVersion))
}.map { it.metadata.installationPath.asFile.absolutePath }
val compileJavaHome = javaToolchains.launcherFor {
    languageVersion.set(JavaLanguageVersion.of(jvmVersion))
}.map { it.metadata.installationPath.asFile.absolutePath }

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.fromTarget(jvmVersion))
    }
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(jvmVersion))
    }
}

dependencies {
    // Compose 1.13+ replaces deprecated compose.desktop.currentOs with explicit UI/Foundation/Material
    // coordinates carrying all desktop Skiko runtimes, pruning non-target binaries on packaging.
    // Material (M2) is kept for BossTerm's compose UI components; KZAgent UI itself uses Compose Fluent.
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material)
    implementation(libs.material3)
    // Material 3 remains available for the markdown renderer and controls that have not
    // migrated yet; application dialogs use Compose Fluent's ContentDialog.
    implementation(libs.compose.fluent)
    implementation(libs.compose.fluent.icons.extended)
    implementation(libs.kmp.updater)
    implementation(libs.bossterm.compose) {
        // This release publishes a macOS ARM runtime dependency even for other hosts.
        // Keep native Skiko selection owned by compose.desktop.currentOs above.
        exclude(group = "org.jetbrains.compose.desktop", module = "desktop-jvm-macos-arm64")
    }
    implementation(libs.bossterm.core)
    implementation(libs.markdown.renderer.m3)
    implementation(libs.markdown.renderer.code)
    implementation(libs.markdown.renderer.coil3)
    implementation(libs.coil3.network.okhttp)
    implementation(libs.coil3.svg)
    implementation(libs.filekit.dialogs)
    implementation(libs.jna)
    implementation(libs.jna.platform)
    implementation(libs.okhttp)
    implementation(libs.jsoup)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.mcp.core)
    implementation(libs.mcp.json)
    implementation(libs.kotlinx.coroutines.reactor)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(kotlin("test"))
}

compose.desktop {
    application {
        mainClass = "com.kzagent.kagent.MainKt"
        // Use JDK 25 for native distributions so Release builds can generate JDK 25 AOT caches.
        javaHome = packagingJavaHome.get()
        jvmArgs += platformDesktopJvmArgs()

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Exe, TargetFormat.Deb)
            // TextFileCodec supports UTF-32 and East Asian/Windows encodings.
            // Keep their providers in the reduced jlink runtime on every platform.
            modules("java.net.http", "jdk.charsets")
            packageName = "KZAgent"
            packageVersion = windowsPackageVersion
            macOS {
                iconFile.set(project.file("src/main/resources/icons/kzagent.icns"))
            }
            windows {
                iconFile.set(project.file("src/main/resources/icons/kzagent.ico"))
                menuGroup = "ntutn"
                upgradeUuid = windowsUpgradeUuid
            }
            linux {
                modules("jdk.security.auth")
                iconFile.set(project.file("src/main/resources/icons/kzagent.png"))
                shortcut = true
                menuGroup = "Development"
                appCategory = "devel"
            }
        }
        buildTypes.release.proguard {
            // KeepKit handles dependency rules. These suppress warnings for our Fluent/Haze bridge.
            configurationFiles.from(project.file("compose-fluent.pro"))
        }
        buildTypes.release.aot {
            mode = releaseAotMode
            logging = releaseAotLogging
        }
    }
}

afterEvaluate {
    tasks.withType<AbstractProguardTask>().configureEach {
        // Some JDK 25 distributions (e.g. Temurin with JEP 493) omit the `jmods` directory,
        // which Compose's ProGuard task expects for `-libraryjars`. Fall back to the compile
        // JDK toolchain (which matches jvmTarget and ships `jmods`) when packaging JDK has none.
        // Configured in afterEvaluate so it runs after Compose's own task configuration.
        val packagingHome = packagingJavaHome.get()
        if (!File(packagingHome, "jmods").isDirectory) {
            javaHome.set(compileJavaHome)
        }
    }
}

if (isWindows) {
    val windowsInstallerResources = layout.projectDirectory.dir("packaging/windows")

    fun redirectExePackagingTask(
        originalTaskName: String,
        customTaskName: String,
        appImageTaskName: String,
        binaryVariant: String,
    ) {
        val originalTask = tasks.named<AbstractJPackageTask>(originalTaskName)
        val appImageDir = layout.buildDirectory.dir(
            "compose/binaries/$binaryVariant/app/KZAgent",
        )
        val installerFile = layout.buildDirectory.file(
            "compose/binaries/$binaryVariant/exe/KZAgent-$windowsPackageVersion.exe",
        )
        val prepareCliRuntime = tasks.register("${customTaskName}CliRuntime") {
            dependsOn(appImageTaskName)
            val source = originalTask.flatMap { it.javaHome }.map { File(it, "bin/java.exe") }
            val destination = appImageDir.map {
                it.file("runtime/bin/java.exe")
            }
            inputs.file(source)
            outputs.file(destination)

            doLast {
                val output = destination.get().asFile
                // When AOT/AppCDS is enabled, jlink preserves native commands so runtime/bin/java.exe
                // already exists in the app image; avoid overwriting it after archive creation.
                if (output.isFile) return@doLast
                val sourceFile = source.get()
                check(sourceFile.isFile) { "java.exe was not found at $sourceFile" }
                output.parentFile.mkdirs()
                Files.copy(
                    sourceFile.toPath(),
                    output.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        }

        val customTask = tasks.register<Exec>(customTaskName) {
            group = "compose desktop"
            description = "Builds a Windows EXE installer that supports same-version upgrades."
            dependsOn(prepareCliRuntime)

            inputs.dir(appImageDir)
            inputs.dir(windowsInstallerResources)
            outputs.file(installerFile)

            doFirst {
                val composeTask = originalTask.get()
                val jpackage = project.file(
                    "${composeTask.javaHome.get()}/bin/jpackage.exe",
                )
                check(jpackage.isFile) { "jpackage was not found at $jpackage" }

                val wixDir = composeTask.wixToolsetDir.get().asFile
                val inheritedPath = System.getenv("PATH").orEmpty()
                environment(
                    "PATH",
                    listOf(wixDir.absolutePath, inheritedPath)
                        .filter { it.isNotBlank() }
                        .joinToString(File.pathSeparator),
                )

                val output = installerFile.get().asFile
                project.delete(output)
                output.parentFile.mkdirs()

                executable = jpackage.absolutePath
                setArgs(
                    listOf(
                        "--type", "exe",
                        "--app-image", appImageDir.get().asFile.absolutePath,
                        "--dest", output.parentFile.absolutePath,
                        "--name", "KZAgent",
                        "--app-version", windowsPackageVersion,
                        "--resource-dir", windowsInstallerResources.asFile.absolutePath,
                        "--win-dir-chooser",
                        "--win-menu",
                        "--win-menu-group", "ntutn",
                        "--win-upgrade-uuid", windowsUpgradeUuid,
                    ),
                )
            }
        }

        // Compose Desktop does not expose jpackage's resource directory. Keep its
        // public task names working while delegating EXE creation to the customized
        // invocation above; aggregate packaging tasks therefore need no changes.
        originalTask.configure {
            enabled = false
            dependsOn(customTask)
        }
    }

    afterEvaluate {
        redirectExePackagingTask(
            originalTaskName = "packageExe",
            customTaskName = "packageSameVersionExe",
            appImageTaskName = "createDistributable",
            binaryVariant = "main",
        )
        redirectExePackagingTask(
            originalTaskName = "packageReleaseExe",
            customTaskName = "packageSameVersionReleaseExe",
            appImageTaskName = "createReleaseDistributable",
            binaryVariant = "main-release",
        )
    }
}

if (isMacOs) {
    val releaseAppImage = layout.buildDirectory.dir("compose/binaries/main-release/app/KZAgent.app")
    val dmgStagingDir = layout.buildDirectory.dir("compose/tmp/releaseDmgStaging")
    val releaseDmg = layout.buildDirectory.file("compose/binaries/main-release/dmg/KZAgent-$appVersionName.dmg")
    val temporaryDmg = layout.buildDirectory.file("compose/tmp/releaseDmgOutput/KZAgent.dmg")

    val stageReleaseDmg = tasks.register<Exec>("stageReleaseDmg") {
        dependsOn("createReleaseDistributable")
        inputs.dir(releaseAppImage)
        // Do not snapshot the Applications symlink: Gradle follows directory
        // symlinks, which would fingerprint the host's installed applications.
        outputs.dir(dmgStagingDir.map { it.dir("KZAgent.app") })
        // jpackage's installer copy changes JAR mtimes after AOT training. ditto
        // preserves both the timestamps checked by HotSpot and the signed bundle.
        doFirst {
            val staging = dmgStagingDir.get().asFile
            project.delete(staging)
            staging.mkdirs()
            commandLine(
                "/usr/bin/ditto",
                releaseAppImage.get().asFile.absolutePath,
                staging.resolve("KZAgent.app").absolutePath,
            )
        }
    }

    val packageTimestampPreservingReleaseDmg = tasks.register<Exec>("packageTimestampPreservingReleaseDmg") {
        group = "compose desktop"
        description = "Builds the Release DMG while preserving AOT training JAR timestamps."
        dependsOn(stageReleaseDmg)
        inputs.dir(dmgStagingDir.map { it.dir("KZAgent.app") })
        outputs.file(releaseDmg)
        doFirst {
            val applicationsLink = dmgStagingDir.get().asFile.resolve("Applications").toPath()
            if (!Files.exists(applicationsLink, LinkOption.NOFOLLOW_LINKS)) {
                Files.createSymbolicLink(applicationsLink, File("/Applications").toPath())
            }
            // hdiutil cannot create an image at the path of a still-mounted old
            // DMG. Build elsewhere and rename without disturbing that mount.
            val output = temporaryDmg.get().asFile
            project.delete(output)
            output.parentFile.mkdirs()
            commandLine(
                "/usr/bin/hdiutil", "create",
                "-srcfolder", dmgStagingDir.get().asFile.absolutePath,
                "-volname", "KZAgent", "-fs", "HFS+", "-format", "UDZO",
                output.absolutePath,
            )
        }
        doLast {
            val output = releaseDmg.get().asFile
            output.parentFile.mkdirs()
            Files.move(
                temporaryDmg.get().asFile.toPath(), output.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    afterEvaluate {
        tasks.named("packageReleaseDmg") {
            enabled = false
            dependsOn(packageTimestampPreservingReleaseDmg)
        }
    }

    tasks.register<Exec>("verifyReleaseAot") {
        group = "verification"
        description = "Verifies AOT loading after copying the app from the Release DMG."
        dependsOn("packageReleaseDmg")
        inputs.file(layout.projectDirectory.file("packaging/macos/verify_aot.py"))
        doFirst {
            check(releaseAotMode == AotMode.AotPrebuild) {
                "verifyReleaseAot requires -Pcompose.aot.mode=aot"
            }
            commandLine(
                "python3", layout.projectDirectory.file("packaging/macos/verify_aot.py").asFile.absolutePath,
                releaseAppImage.get().asFile.absolutePath, releaseDmg.get().asFile.absolutePath,
            )
        }
    }
}

if (isLinux) {
    val linuxDebResourcesDir = layout.buildDirectory.dir("compose/tmp/linuxDebResources")
    val linuxIconSource = layout.projectDirectory.file("src/main/resources/icons/kzagent.png")

    val prepareLinuxDebResources = tasks.register<Sync>("prepareLinuxDebResources") {
        // JDK 25 jpackage ignores `--icon` when packaging a DEB from `--app-image` with
        // `--linux-shortcut`, overwriting the app-image icon with its default 32x32 JavaApp.png
        // unless `<packageName>.png` is supplied via `--resource-dir`.
        from(linuxIconSource) {
            rename { "KZAgent.png" }
        }
        into(linuxDebResourcesDir)
    }

    afterEvaluate {
        tasks.withType<AbstractJPackageTask>().configureEach {
            if (targetFormat == TargetFormat.Deb && appImage.isPresent) {
                dependsOn(prepareLinuxDebResources)
                inputs.dir(linuxDebResourcesDir)
                freeArgs.addAll(
                    listOf(
                        "--resource-dir",
                        linuxDebResourcesDir.get().asFile.absolutePath,
                    ),
                )
            }
        }
    }
}

val generatedAppMetadataDir = layout.buildDirectory.dir("generated/resources/appMetadata")
val generateAppVersionMetadata = tasks.register("generateAppVersionMetadata") {
    val outputFile = generatedAppMetadataDir.map { it.file("com/kzagent/kagent/app-version.properties") }
    val versionNameValue = appVersionName
    val versionCodeValue = appVersionCode
    inputs.property("versionName", versionNameValue)
    inputs.property("versionCode", versionCodeValue)
    outputs.file(outputFile)
    doLast {
        val file = outputFile.get().asFile
        file.parentFile.mkdirs()
        file.writeText(
            """
            versionName=$versionNameValue
            versionCode=$versionCodeValue
            """.trimIndent() + "\n",
            Charsets.UTF_8,
        )
    }
}

sourceSets.named("main") {
    resources.srcDir(generatedAppMetadataDir)
}

tasks.named("processResources") {
    dependsOn(generateAppVersionMetadata)
}

tasks.test {
    useJUnitPlatform()
}

tasks.register<JavaExec>("verifyDesktopErrorWindow") {
    group = "verification"
    description = "Inject a Compose failure and verify the independent error window (requires a display)."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.kzagent.kagent.desktop.DesktopErrorWindowSmoke")
}

val releaseTest = sourceSets.create("releaseTest")
val releaseJars = fileTree(layout.buildDirectory.dir("compose/tmp/main-release/proguard")) { include("*.jar") }
val verificationJava = javaToolchains.launcherFor(java.toolchain)

tasks.register<JavaExec>("verifyReleaseNativeCallbacks") {
    group = "verification"
    description = "Verify JNA lifetime and macOS picker callbacks across GC in optimized Release jars."
    dependsOn("proguardReleaseJars", releaseTest.classesTaskName)
    classpath = releaseTest.output + releaseJars
    mainClass.set("com.kzagent.verification.NativeCallbackReleaseVerification")
    javaLauncher.set(verificationJava)
}

tasks.register<JavaExec>("verifyReleaseTerminal") {
    group = "verification"
    description = "Verify the terminal renderer in optimized Release jars without opening a window."
    dependsOn("proguardReleaseJars", releaseTest.classesTaskName)
    classpath = releaseTest.output + releaseJars
    mainClass.set("com.kzagent.verification.TerminalReleaseVerification")
    javaLauncher.set(verificationJava)
    jvmArgs("-Xverify:all")
}


tasks.register<JavaExec>("verifyReleaseMcp") {
    group = "verification"
    description = "Test a registered MCP server using optimized Release jars (requires -PmcpServerId=...)."
    dependsOn("proguardReleaseJars")
    classpath = releaseJars
    mainClass.set("com.kzagent.kagent.MainKt")
    javaLauncher.set(verificationJava)
    jvmArgs("-Xverify:all")
    doFirst {
        args("mcp", "test", providers.gradleProperty("mcpServerId").get())
    }
}
