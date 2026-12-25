package com.kzagent.kagent.desktop.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import com.kzagent.kagent.config.AotTrainingRun
import com.kzagent.kagent.desktop.KZAgentFluentTheme
import com.kzagent.kagent.desktop.SessionManager
import com.kzagent.kagent.desktop.terminal.SessionTerminalManager
import com.kzagent.kagent.desktop.ui.ImagePreviewDialog
import com.kzagent.kagent.desktop.update.DesktopUpdateDialog
import com.kzagent.kagent.desktop.update.DesktopUpdateState
import java.nio.file.Path
import kotlinx.coroutines.delay

@Composable
internal fun KZAgentDesktopApp(
    initialWorkspace: Path,
    openStartupWorkspace: Boolean,
    instanceCoordinator: DesktopSingleInstanceCoordinator,
    activateWindow: () -> Unit,
    exitApplication: () -> Unit,
) {
    val state = remember { DesktopSessionUiState(initialWorkspace) }
    val scope = rememberCoroutineScope()
    val sessionManager = remember {
        SessionManager(state.approvalPolicy, sessionQuestionPrompter = state::userQuestionPrompter)
    }
    val terminalManager = remember {
        SessionTerminalManager(factory = { workspace ->
            check(sessionManager.projectDataAvailable) { "项目数据不可用，请修复后重试加载" }
            createDesktopTerminal(workspace)
        })
    }
    val updateState = remember { DesktopUpdateState(scope = scope) }
    val updateSnapshot by updateState.state.collectAsState()
    val settingsState = rememberDesktopSessionSettingsState(
        sessionManager = sessionManager,
        scope = scope,
        onDismiss = { state.showSettings = false; state.showSkills = false; state.showMcp = false },
        onConfigurationRequired = {},
        onSessionError = { message -> sessionManager.activeSessionOrNull()?.error = message },
    )

    DesktopSessionEffects(
        state, sessionManager, settingsState, initialWorkspace,
        openStartupWorkspace, instanceCoordinator, activateWindow, terminalManager, updateState,
    )

    if (AotTrainingRun.isActive()) {
        LaunchedEffect(Unit) {
            // 等待若干帧渲染及启动初始化完成后自动退出，供 Gradle 插件落盘 AOT/AppCDS 归档。
            repeat(5) { withFrameNanos { } }
            delay(AotTrainingRun.DEFAULT_EXIT_DELAY_MILLIS)
            exitApplication()
        }
    }

    KZAgentFluentTheme {
        DesktopSessionNavigation(state, sessionManager, scope, initialWorkspace) {
            Column(Modifier.fillMaxSize()) {
                ProjectLoadStatus(state, sessionManager, scope, initialWorkspace)
                DesktopSessionPane(
                    state = state,
                    sessionManager = sessionManager,
                    settingsState = settingsState,
                    scope = scope,
                    terminalManager = terminalManager,
                    updateSnapshot = updateSnapshot,
                    onCheckUpdates = updateState::checkForUpdates,
                    onOpenUpdateDialog = updateState::openUpdateDialog,
                ) { session, text, pendingImages ->
                    sendDesktopSessionMessage(state, sessionManager, settingsState, scope, session, text, pendingImages)
                }
            }
        }
        DesktopSessionDialogs(state, sessionManager, scope, terminalManager)
        ProjectDialogs(state, sessionManager, scope)
        state.imagePreview?.let { previewState ->
            ImagePreviewDialog(
                state = previewState,
                onDismiss = { state.imagePreview = null },
            )
        }
        DesktopUpdateDialog(
            snapshot = updateSnapshot,
            onStartDownload = updateState::startDownload,
            onCancelDownload = updateState::cancelDownload,
            onOpenInBrowser = updateState::openDownloadInBrowser,
            onInstallLinuxDeb = updateState::installDownloadedLinuxDeb,
            onRevealFile = updateState::revealDownloadedFile,
            onOpenFile = updateState::openDownloadedFile,
            onDismiss = updateState::dismissUpdateDialog,
            onExitApplication = exitApplication,
        )
    }
}
