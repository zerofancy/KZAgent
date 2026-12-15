package com.kzagent.kagent.config

import java.nio.file.Files
import java.nio.file.Path

/**
 * Coordinates Compose Multiplatform's build-time AOT/AppCDS training run
 * (`-Dcompose.aot.training-run=true`).
 *
 * The training process must not touch user configuration, read host API keys,
 * contact external services, or contend with an already-running GUI instance's
 * single-instance lock. Isolating its data directory into a process-private
 * temporary folder guarantees a clean, repeatable warmup before graceful exit.
 */
object AotTrainingRun {
    const val PROPERTY_NAME = "compose.aot.training-run"
    const val DEFAULT_EXIT_DELAY_MILLIS = 2_000L

    @Volatile
    private var isolatedAppDir: Path? = null

    fun isActive(propertyValue: String? = System.getProperty(PROPERTY_NAME)): Boolean =
        propertyValue.equals("true", ignoreCase = true)

    fun appDir(): Path {
        isolatedAppDir?.let { return it }
        return synchronized(this) {
            isolatedAppDir ?: Files.createTempDirectory("kzagent-aot-training-")
                .toAbsolutePath()
                .normalize()
                .also { isolatedAppDir = it }
        }
    }

    fun cleanup() {
        val dir = synchronized(this) {
            val current = isolatedAppDir
            isolatedAppDir = null
            current
        } ?: return
        deleteRecursively(dir)
    }

    internal fun deleteRecursively(root: Path) {
        if (!Files.exists(root)) return
        try {
            Files.walk(root).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { path ->
                    try {
                        Files.deleteIfExists(path)
                    } catch (_: Exception) {
                        // Best-effort cleanup for process-private temporary training files.
                    }
                }
            }
        } catch (_: Exception) {
            // Best-effort cleanup; ignore transient filesystem errors on shutdown.
        }
    }
}
