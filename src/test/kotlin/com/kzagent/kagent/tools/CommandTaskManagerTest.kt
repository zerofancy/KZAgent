package com.kzagent.kagent.tools

import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CommandTaskManagerTest {
    private val isWindows = System.getProperty("os.name").contains("windows", ignoreCase = true)

    @Test
    fun slowCommandMovesToBackgroundAndNotifiesOnCompletion() = runBlocking {
        val workspace = Files.createTempDirectory("kagent-cmd-async-ws")
        val outputsDir = Files.createTempDirectory("kagent-cmd-async-out")
        val finished = CopyOnWriteArrayList<Pair<CommandTaskSnapshot, String>>()
        val store = ToolOutputStore(outputsDir)
        val manager = CommandTaskManager(
            workspace = workspace,
            outputStore = store,
            onBackgroundTaskFinished = { snapshot, preview -> finished += snapshot to preview },
        )
        manager.use {
            val registry = LocalTools(
                pathGuard = PathGuard(workspace),
                approvalPolicy = AlwaysApprovePolicy,
                outputStore = store,
                commandTaskManager = manager,
            ).registry()

            val command = if (isWindows) {
                "echo step1 && ping -n 3 127.0.0.1 > nul && echo step2"
            } else {
                "echo step1; sleep 1.2; echo step2"
            }
            val startResult = registry.get("run_command")!!.handler(buildJsonObject {
                put("command", command)
                put("wait_seconds", 0)
            })
            assertFalse(startResult.isError)
            assertContains(startResult.content, "Status: pending")
            assertContains(startResult.content, "Task ID: cmd-1")
            assertTrue(manager.hasRunningTasks())
            assertTrue(manager.hasRunningNonDaemonTasks())

            withTimeout(10_000) {
                while (finished.isEmpty()) {
                    delay(50)
                }
            }

            assertEquals(1, finished.size)
            assertEquals(CommandTaskStatus.COMPLETED, finished.first().first.status)
            assertEquals(0, finished.first().first.exitCode)
            assertContains(finished.first().second, "step2")

            val inspected = registry.get("inspect")!!.handler(buildJsonObject {
                put("task_id", "cmd-1")
                put("mode", "search")
                put("query", "step2")
            })
            assertFalse(inspected.isError)
            assertContains(inspected.content, "Status: completed")
            assertContains(inspected.content, "step2")
        }
    }

    @Test
    fun killTerminatesRunningBackgroundTaskWithoutCompletionCallback() = runBlocking {
        val workspace = Files.createTempDirectory("kagent-cmd-kill-ws")
        val outputsDir = Files.createTempDirectory("kagent-cmd-kill-out")
        val finished = CopyOnWriteArrayList<CommandTaskSnapshot>()
        val store = ToolOutputStore(outputsDir)
        val manager = CommandTaskManager(
            workspace = workspace,
            outputStore = store,
            onBackgroundTaskFinished = { snapshot, _ -> finished += snapshot },
        )
        manager.use {
            val registry = LocalTools(
                pathGuard = PathGuard(workspace),
                approvalPolicy = AlwaysApprovePolicy,
                outputStore = store,
                commandTaskManager = manager,
            ).registry()

            val command = if (isWindows) "ping -n 30 127.0.0.1 > nul" else "sleep 30"
            val startResult = registry.get("run_command")!!.handler(buildJsonObject {
                put("command", command)
                put("wait_seconds", 0)
                put("daemon", true)
            })
            assertFalse(startResult.isError)
            assertContains(startResult.content, "Mode: daemon")
            assertTrue(manager.hasRunningTasks())
            assertFalse(manager.hasRunningNonDaemonTasks())

            val killResult = registry.get("kill")!!.handler(buildJsonObject {
                put("task_id", "cmd-1")
            })
            assertFalse(killResult.isError)
            assertContains(killResult.content, "Status: killed")
            assertFalse(manager.hasRunningTasks())

            delay(200)
            assertTrue(finished.isEmpty())
        }
    }

    @Test
    fun closeTerminatesAllRunningBackgroundTasks() = runBlocking {
        val workspace = Files.createTempDirectory("kagent-cmd-close-ws")
        val outputsDir = Files.createTempDirectory("kagent-cmd-close-out")
        val store = ToolOutputStore(outputsDir)
        val manager = CommandTaskManager(workspace = workspace, outputStore = store)
        val command = if (isWindows) "ping -n 30 127.0.0.1 > nul" else "sleep 30"

        manager.startAndWait(command, java.time.Duration.ZERO)
        assertTrue(manager.hasRunningTasks())

        manager.close()
        assertFalse(manager.hasRunningTasks())
        assertEquals(CommandTaskStatus.KILLED, manager.getTask("cmd-1")?.status)
    }
}
