package com.kzagent.kagent.desktop.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.kzagent.kagent.desktop.NewSessionDraft
import com.kzagent.kagent.desktop.PendingApproval
import com.kzagent.kagent.desktop.DisplayMessage
import com.kzagent.kagent.desktop.SessionData
import com.kzagent.kagent.desktop.UserQuestionState
import com.kzagent.kagent.desktop.ui.ImagePreviewState
import com.kzagent.kagent.desktop.ui.PendingImageAttachment
import java.time.Instant
import com.kzagent.kagent.desktop.SessionManager
import com.kzagent.kagent.tools.ApprovalDecision
import com.kzagent.kagent.tools.ApprovalPolicy
import com.kzagent.kagent.tools.ApprovalResult
import com.kzagent.kagent.tools.ApprovalSource
import com.kzagent.kagent.tools.UserQuestionPrompter
import java.nio.file.Path
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/** Process-local page and dialog state; runtime resources remain owned by SessionManager. */
internal class DesktopSessionUiState(initialWorkspace: Path) {
    var showNewSession by mutableStateOf(true)
    var hasDraft by mutableStateOf(true)
    var draft by mutableStateOf(NewSessionDraft(initialWorkspace))
    var input by mutableStateOf("")
    val pendingImages = mutableStateListOf<PendingImageAttachment>()
    var pendingImageError by mutableStateOf<String?>(null)
    var imagePreview by mutableStateOf<ImagePreviewState?>(null)
    val pendingApprovals = mutableStateListOf<PendingApproval>()
    var showDeleteConfirmIndex by mutableStateOf(-1)
    var showRenameDialogIndex by mutableStateOf(-1)
    var renameText by mutableStateOf("")
    var renameSuggesting by mutableStateOf(false)
    var showCompressConfirm by mutableStateOf(false)
    var showMcp by mutableStateOf(false)
    var showSkills by mutableStateOf(false)
    var deletingSkill by mutableStateOf(false)
    var showSettings by mutableStateOf(false)
    var showSessionSidePanel by mutableStateOf(false)
    var sessionLoadError by mutableStateOf<String?>(null)
    var projectDialog by mutableStateOf<ProjectDialogState?>(null)
    var projectActionError by mutableStateOf<String?>(null)

    val approvalPolicy = ApprovalPolicy { request ->
        suspendCancellableCoroutine { continuation ->
            lateinit var approval: PendingApproval
            approval = PendingApproval(request) { allowed, rememberForSession ->
                pendingApprovals.remove(approval)
                if (continuation.isActive) {
                    continuation.resume(
                        ApprovalResult(
                            decision = if (allowed) ApprovalDecision.ALLOW else ApprovalDecision.DENY,
                            source = ApprovalSource.HUMAN,
                            reason = when {
                                allowed && rememberForSession -> "用户已批准并记住本会话规则。"
                                allowed -> "用户已批准。"
                                else -> "用户已拒绝。"
                            },
                            rememberForSession = allowed && rememberForSession,
                        ),
                    )
                }
            }
            continuation.invokeOnCancellation { pendingApprovals.remove(approval) }
            pendingApprovals.add(approval)
        }
    }

    fun userQuestionPrompter(session: SessionData) = UserQuestionPrompter { questions ->
        suspendCancellableCoroutine { continuation ->
            val pending = UserQuestionState(session.id, questions, onComplete = { answers ->
                if (continuation.isActive) continuation.resume(answers)
            })
            // Keep the card in the timeline after completion/cancellation, but never keep it interactive.
            continuation.invokeOnCancellation { pending.interrupt() }
            session.messages.add(DisplayMessage("user_question", "向用户提问",
                timestampMillis = Instant.now().toEpochMilli(), userQuestions = pending))
        }
    }
}
