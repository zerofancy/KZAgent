package com.kzagent.kagent.desktop.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.unit.dp
import com.kzagent.kagent.config.AppConfig
import com.kzagent.kagent.config.SecretRedactor
import com.kzagent.kagent.desktop.Composer
import com.kzagent.kagent.desktop.DisplayMessage
import com.kzagent.kagent.desktop.ErrorBanner
import com.kzagent.kagent.desktop.Header
import com.kzagent.kagent.desktop.MessageList
import com.kzagent.kagent.desktop.SessionData
import com.kzagent.kagent.desktop.SessionManager
import com.kzagent.kagent.desktop.ui.ImagePreviewState
import com.kzagent.kagent.desktop.ui.PendingImageAttachment
import com.kzagent.kagent.desktop.ui.SessionSidePanel
import com.kzagent.kagent.desktop.ui.SessionTerminalPanel
import com.kzagent.kagent.desktop.ui.TerminalResizeHandle
import com.kzagent.kagent.desktop.ui.TerminalFocusState
import com.kzagent.kagent.desktop.ui.chooseImageFiles
import com.kzagent.kagent.desktop.ui.cleanupTemporaryImages
import com.kzagent.kagent.desktop.ui.importImagePaths
import com.kzagent.kagent.desktop.ui.importImagesFromTransferable
import com.kzagent.kagent.desktop.ui.persistPendingImages
import com.kzagent.kagent.desktop.ui.readClipboardImages
import com.kzagent.kagent.desktop.terminal.SessionTerminalManager
import com.kzagent.kagent.desktop.terminal.terminalPanelHeight
import com.kzagent.kagent.llm.AgentMessage
import io.github.composefluent.component.Text as FluentText
import io.github.composefluent.component.Button as FluentButton
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val MAX_CONSECUTIVE_AUTO_WAKEUPS = 5

internal fun sendDesktopSessionMessage(
    state: DesktopSessionUiState,
    sessionManager: SessionManager,
    settingsState: DesktopSessionSettingsState,
    scope: CoroutineScope,
    session: SessionData,
    text: String,
    pendingImages: List<PendingImageAttachment> = emptyList(),
) {
    val submittedInput = text
    val submittedImages = pendingImages.toList()
    val prompt = text.trim()
    if (prompt.isEmpty() && submittedImages.isEmpty()) return
    if (session.isBusy || state.deletingSkill) return
    session.isBusy = true
    session.consecutiveAutoWakeups = 0
    session.error = null
    session.status = "准备发送..."
    val job = scope.launch(start = CoroutineStart.LAZY) {
        try {
            sessionManager.ensureRuntime(session,
                createAgentObserver(session, settingsState.savedConfig?.approvalMode), refreshSkills = true)
            val currentRuntime = requireNotNull(session.runtime)
            val persistedImages = if (submittedImages.isEmpty()) {
                emptyList()
            } else {
                withContext(Dispatchers.IO) {
                    persistPendingImages(session.sessionFile, submittedImages)
                }
            }
            if (state.input == submittedInput) state.input = ""
            if (submittedImages.isNotEmpty()) {
                state.pendingImages.removeAll(submittedImages.toSet())
                state.pendingImageError = null
            }
            session.messages.add(
                DisplayMessage(
                    role = "user",
                    content = prompt,
                    timestampMillis = Instant.now().toEpochMilli(),
                    images = persistedImages,
                ),
            )
            val sessionId = session.id
            val titleRevision = session.titleRevision
            if (session.conversationHistory.none { it is AgentMessage.User }) {
                val titleSource = prompt.ifBlank {
                    "图片：" + persistedImages.joinToString(", ") { it.fileName.ifBlank { "image" } }
                }
                session.titleJob = scope.launch {
                    try {
                        val title = currentRuntime.agent.generateTitle(titleSource)
                        sessionManager.renameSessionIfRevisionMatches(sessionId, titleRevision, title)
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* Title generation must not fail the conversation. */ }
                }
            }
            // Disk includes completed tools from a previous failed turn;
            // the in-memory history is only updated after a successful run.
            session.reloadSavedHistory()
            val result = currentRuntime.agent.runConversation(
                userPrompt = prompt,
                history = session.conversationHistory,
                images = persistedImages,
            )
            session.conversationHistory = result.history
            session.usedTokens = result.totalTokens
            session.status = "就绪"
        } catch (_: CancellationException) {
            session.status = "已终止"
        } catch (e: Exception) {
            desktopLog("Conversation failed for session ${session.id}", e)
            session.error =
                SecretRedactor.redact(e.message ?: e.toString())
            session.status = "请求失败"
        } finally {
            session.streamingText = null
            session.isBusy = false
            session.currentJob = null
        }
        if (session.runtime?.eventQueue?.isEmpty() == false) {
            drainDesktopBackgroundEvents(sessionManager, settingsState, scope, session)
        }
    }
    session.currentJob = job
    job.start()
}

internal fun drainDesktopBackgroundEvents(
    sessionManager: SessionManager,
    settingsState: DesktopSessionSettingsState,
    scope: CoroutineScope,
    session: SessionData,
) {
    if (session.isBusy) return
    val runtime = session.runtime ?: return
    val events = runtime.eventQueue.drainAll()
    if (events.isEmpty()) return
    if (session.consecutiveAutoWakeups >= MAX_CONSECUTIVE_AUTO_WAKEUPS) {
        session.status = "后台自动唤醒已达上限"
        session.messages.add(
            DisplayMessage(
                role = "background_event",
                content = "连续自动唤醒已达安全上限（$MAX_CONSECUTIVE_AUTO_WAKEUPS 次），已暂停自动续接。发送新消息可恢复自动处理。",
                collapsible = false,
                timestampMillis = Instant.now().toEpochMilli(),
            ),
        )
        return
    }
    session.consecutiveAutoWakeups++
    session.isBusy = true
    session.error = null
    session.status = "处理后台事件..."
    val job = scope.launch(start = CoroutineStart.LAZY) {
        try {
            sessionManager.ensureRuntime(
                session,
                createAgentObserver(session, settingsState.savedConfig?.approvalMode),
                refreshSkills = false,
            )
            val currentRuntime = requireNotNull(session.runtime)
            session.reloadSavedHistory()
            val result = currentRuntime.agent.runBackgroundEvents(
                events = events,
                history = session.conversationHistory,
            )
            session.conversationHistory = result.history
            session.usedTokens = result.totalTokens
            session.status = "就绪"
        } catch (_: CancellationException) {
            session.status = "已终止"
        } catch (e: Exception) {
            desktopLog("Background event handling failed for session ${session.id}", e)
            session.error = SecretRedactor.redact(e.message ?: e.toString())
            session.status = "后台处理失败"
        } finally {
            session.streamingText = null
            session.isBusy = false
            session.currentJob = null
        }
        if (session.runtime?.eventQueue?.isEmpty() == false) {
            drainDesktopBackgroundEvents(sessionManager, settingsState, scope, session)
        }
    }
    session.currentJob = job
    job.start()
}

@Composable
@OptIn(ExperimentalComposeUiApi::class)
internal fun DesktopConversation(
    state: DesktopSessionUiState,
    sessionManager: SessionManager,
    settingsState: DesktopSessionSettingsState,
    terminalManager: SessionTerminalManager,
    onSend: (SessionData, String, List<PendingImageAttachment>) -> Unit,
) {
    val session = sessionManager.activeSession()
    val uiScope = androidx.compose.runtime.rememberCoroutineScope()
    val runningBgCount = session.backgroundTasks.count { it.isRunning }
    val pendingQuestion = session.messages.firstOrNull { it.userQuestions?.waiting == true }?.userQuestions
    var locateQuestionRequest by remember(session.id) { mutableIntStateOf(0) }
    val terminal = terminalManager.stateFor(session.id)
    val composerFocus = remember { FocusRequester() }
    var focusComposerRequest by remember { mutableIntStateOf(0) }
    val terminalFocus = remember(session.id) { TerminalFocusState(session.id) }
    val toggleTerminal = {
        terminalManager.toggle(session.id, session.workspace)
        if (terminal.visible) terminalFocus.request(terminal.activeTabId) else terminalFocus.cancel()
        if (!terminal.visible) focusComposerRequest++
    }
    LaunchedEffect(focusComposerRequest) {
        if (focusComposerRequest > 0 && pendingQuestion == null) composerFocus.requestFocus()
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .onPointerEvent(PointerEventType.Press, pass = PointerEventPass.Initial) { terminalFocus.cancel() }
            .onPreviewKeyEvent { event ->
                val matches = isTerminalToggleKey(event.key == Key.Grave, event.isCtrlPressed,
                    event.isAltPressed, event.isMetaPressed, event.isShiftPressed)
                if (matches && event.type == KeyEventType.KeyDown) toggleTerminal()
                matches
            }
            .padding(horizontal = 20.dp, vertical = 14.dp),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Header(
                workspace = session.workspace,
                projectName = sessionManager.projectById(session.projectId)?.name ?: "项目归属异常",
                status = session.status,
                isBusy = session.isBusy,
                modelSelection = session.modelSelection,
                availableModels = settingsState.availableModels,
                modelsLoading = settingsState.modelsLoading,
                modelsError = settingsState.modelsError,
                sidePanelVisible = state.showSessionSidePanel,
                onToggleSidePanel = { state.showSessionSidePanel = !state.showSessionSidePanel },
                onModelChanged = { settingsState.onModelChanged(session, it) },
                onRefreshModels = { settingsState.refreshModels() },
                terminalVisible = terminal.visible,
                onToggleTerminal = toggleTerminal,
                runningBackgroundTaskCount = runningBgCount,
                onOpenBackgroundTasks = { state.showSessionSidePanel = true },
            )
            Spacer(Modifier.height(10.dp))
            session.error?.let {
                ErrorBanner(it)
                Spacer(Modifier.height(12.dp))
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val availableHeight = maxHeight.value
                val terminalHeight = if (terminal.visible) terminalPanelHeight(availableHeight, terminal.heightRatio) else 0f
                LaunchedEffect(terminalHeight > 0f) {
                    if (terminalHeight <= 0f) terminalFocus.cancel()
                }
                Column(Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f).fillMaxHeight().onFocusChanged {
                            if (it.hasFocus) terminalFocus.cancel()
                        }) {
                            MessageList(
                                sessionId = session.id,
                                messages = session.messages,
                                workspace = session.workspace,
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                locateQuestionRequest = locateQuestionRequest,
                                streamingText = session.streamingText,
                                onPreviewImage = { preview -> state.imagePreview = preview },
                            )
                            Spacer(Modifier.height(12.dp))
                            if (pendingQuestion != null) {
                                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    FluentText("请在会话中的提问卡片中回答")
                                    FluentButton(onClick = { locateQuestionRequest++ }) { FluentText("定位问题") }
                                    FluentButton(onClick = {
                                        session.currentJob?.cancel()
                                        session.status = "正在终止..."
                                    }) { FluentText("终止任务") }
                                }
                            } else Composer(
                                input = state.input,
                                isBusy = session.isBusy,
                                enabled = !state.deletingSkill && sessionManager.projectDataAvailable,
                                onInputChange = { state.input = it },
                                onSend = { onSend(session, state.input, state.pendingImages.toList()) },
                                onTerminate = {
                                    session.currentJob?.cancel()
                                    session.status = "正在终止..."
                                },
                                focusRequester = composerFocus,
                                pendingImages = state.pendingImages,
                                imageError = state.pendingImageError,
                                onPickImages = {
                                    uiScope.launch {
                                        val picked = runCatching { chooseImageFiles(session.workspace) }.getOrElse { error ->
                                            state.pendingImageError = "选择图片失败：${error.message ?: error}"
                                            return@launch
                                        }
                                        val result = withContext(Dispatchers.IO) {
                                            importImagePaths(picked, state.pendingImages.size)
                                        }
                                        state.pendingImages.addAll(result.attachments)
                                        state.pendingImageError = result.error
                                    }
                                },
                                onPasteImages = {
                                    val result = readClipboardImages(state.pendingImages.size)
                                    if (result == null) {
                                        false
                                    } else {
                                        state.pendingImages.addAll(result.attachments)
                                        state.pendingImageError = result.error
                                        true
                                    }
                                },
                                onDropTransferable = { transferable ->
                                    val result = importImagesFromTransferable(transferable, state.pendingImages.size)
                                    if (result != null) {
                                        state.pendingImages.addAll(result.attachments)
                                        state.pendingImageError = result.error
                                    }
                                },
                                onRemoveImage = { item ->
                                    state.pendingImages.remove(item)
                                    state.pendingImageError = null
                                    cleanupTemporaryImages(listOf(item))
                                },
                                onPreviewImage = { index ->
                                    val items = state.pendingImages.map { it.toPreviewItem() }
                                    if (items.isNotEmpty()) {
                                        state.imagePreview = ImagePreviewState(items, index)
                                    }
                                },
                            )
                        }
                        if (state.showSessionSidePanel) {
                            SessionSidePanel(
                                approvalMode = settingsState.savedConfig?.approvalMode
                                    ?: AppConfig.DEFAULT_APPROVAL_MODE,
                                onApprovalModeChanged = { settingsState.onApprovalModeChanged(it) },
                                todoSnapshot = session.todoSnapshot,
                                backgroundTasks = session.backgroundTasks,
                                onKillBackgroundTask = { taskId ->
                                    val manager = session.runtime?.commandTaskManager ?: return@SessionSidePanel
                                    uiScope.launch(Dispatchers.IO) {
                                        runCatching { manager.kill(taskId) }
                                    }
                                },
                                contextPercent = (session.usedTokens * 100) / (session.runtime?.contextWindowSize
                                    ?: 1_000_000),
                                isBusy = session.isBusy,
                                onCompressContext = { state.showCompressConfirm = true },
                            )
                        }
                    }
                    if (terminalHeight > 0f) {
                        TerminalResizeHandle { delta ->
                            terminal.heightRatio = (terminalPanelHeight(availableHeight, terminal.heightRatio) - delta)
                                .coerceIn(160f, availableHeight - 226f) / availableHeight
                        }
                        SessionTerminalPanel(
                            state = terminal, manager = terminalManager, workspace = session.workspace,
                            focusState = terminalFocus,
                            onCollapse = { terminal.visible = false; terminalFocus.cancel(); focusComposerRequest++ },
                            modifier = Modifier.fillMaxWidth().height(terminalHeight.dp),
                        )
                    }
                }
            }
        }
    }
}

internal fun isTerminalToggleKey(isGrave: Boolean, ctrl: Boolean, alt: Boolean, meta: Boolean, shift: Boolean): Boolean =
    isGrave && ctrl && !alt && !meta && !shift
