package com.kzagent.kagent.config

import com.kzagent.kagent.LaunchModeResolver
import com.kzagent.kagent.LaunchRequest
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class AotTrainingRunTest {
    @Test
    fun detectsTrainingRunPropertyCaseInsensitively() {
        assertTrue(AotTrainingRun.isActive("true"))
        assertTrue(AotTrainingRun.isActive("TRUE"))
        assertFalse(AotTrainingRun.isActive("false"))
        assertFalse(AotTrainingRun.isActive(""))
        assertFalse(AotTrainingRun.isActive(null))
    }

    @Test
    fun launchModeResolverForcesDesktopWithoutStartupWorkspaceDuringTrainingRun() {
        val workspace = Path.of(".").toAbsolutePath().normalize()
        val request = LaunchModeResolver.resolve(
            args = emptyArray(),
            currentDirectory = workspace,
            packagedAppPath = null,
            aotTrainingRun = true,
        )

        val desktop = assertIs<LaunchRequest.Desktop>(request)
        assertEquals(workspace, desktop.initialWorkspace)
        assertFalse(desktop.openStartupWorkspace)
    }

    @Test
    fun appDirIsIsolatedAndCleanedUp() {
        AotTrainingRun.cleanup()
        val first = AotTrainingRun.appDir()
        val second = AotTrainingRun.appDir()
        assertEquals(first, second)
        assertTrue(Files.isDirectory(first))
        Files.writeString(first.resolve("probe.txt"), "ok")

        AotTrainingRun.cleanup()
        assertFalse(Files.exists(first))

        val recreated = AotTrainingRun.appDir()
        assertNotEquals(first, recreated)
        AotTrainingRun.cleanup()
        assertFalse(Files.exists(recreated))
    }
}
