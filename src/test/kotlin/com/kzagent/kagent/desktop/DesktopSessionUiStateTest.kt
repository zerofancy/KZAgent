package com.kzagent.kagent.desktop

import com.kzagent.kagent.desktop.app.DesktopSessionUiState
import com.kzagent.kagent.tools.ApprovalDecision
import com.kzagent.kagent.tools.ApprovalRequest
import com.kzagent.kagent.tools.ApprovalSource
import com.kzagent.kagent.tools.RiskAssessment
import com.kzagent.kagent.tools.UserQuestion
import com.kzagent.kagent.tools.UserQuestionAnswer
import java.nio.file.Path
import java.time.Duration
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DesktopSessionUiStateTest {
    @Test
    fun approvalCompletionAndCancellationRemovePendingDialogs() = runBlocking {
        val state = DesktopSessionUiState(Path.of("project"))
        val request = ApprovalRequest.CommandExecution(
            "pwd", Duration.ofSeconds(10), state.draft.workspace, RiskAssessment.NONE,
        )
        for (allowed in listOf(true, false)) {
            val result = async(start = CoroutineStart.UNDISPATCHED) { state.approvalPolicy.approve(request) }
            assertEquals(request, state.pendingApprovals.single().request)
            state.pendingApprovals.single().complete(allowed)
            assertEquals(if (allowed) ApprovalDecision.ALLOW else ApprovalDecision.DENY, result.await().decision)
            assertEquals(ApprovalSource.HUMAN, result.await().source)
            assertTrue(state.pendingApprovals.isEmpty())
        }
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) { state.approvalPolicy.approve(request) }
        val pending = state.pendingApprovals.single()
        cancelled.cancelAndJoin()
        assertTrue(state.pendingApprovals.isEmpty())
        // A late UI callback after cancellation must not resume the cancelled request.
        pending.complete(true)
        assertTrue(cancelled.isCancelled)

        // Session remember flag is forwarded only when approved.
        val remembered = async(start = CoroutineStart.UNDISPATCHED) { state.approvalPolicy.approve(request) }
        state.pendingApprovals.single().complete(allowed = true, rememberForSession = true)
        assertTrue(remembered.await().rememberForSession)

        val denied = async(start = CoroutineStart.UNDISPATCHED) { state.approvalPolicy.approve(request) }
        state.pendingApprovals.single().complete(allowed = false, rememberForSession = true)
        assertEquals(ApprovalDecision.DENY, denied.await().decision)
        assertEquals(false, denied.await().rememberForSession)
    }

    @Test
    fun questionAnswersRemainInTheirSessionTimelineAndCompleteOnlyOnce() = runBlocking {
        val state = DesktopSessionUiState(Path.of("project"))
        val session = questionTestSession("a")
        val questions = listOf(UserQuestion("需要哪种实现？"))
        val result = async(start = CoroutineStart.UNDISPATCHED) { state.userQuestionPrompter(session).ask(questions) }
        val card = session.messages.single().userQuestions!!
        assertEquals(questions, card.questions)
        assertEquals(session.id, card.sessionId)
        card.selectOption("按现有设计实现")
        card.advance()
        card.advance(skip = true)
        assertEquals(listOf(UserQuestionAnswer("按现有设计实现")), result.await())
        assertEquals(UserQuestionStatus.COMPLETED, card.status)
        assertEquals(card, session.messages.single().userQuestions)
    }

    @Test
    fun cancellationLeavesAnInterruptedCardAndIgnoresLateInput() = runBlocking {
        val state = DesktopSessionUiState(Path.of("project"))
        val session = questionTestSession("a")
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            state.userQuestionPrompter(session).ask(listOf(UserQuestion("问题")))
        }
        val card = session.messages.single().userQuestions!!
        cancelled.cancelAndJoin()
        card.selectOption("迟到的回答")
        card.advance()
        assertEquals(UserQuestionStatus.INTERRUPTED, card.status)
        assertTrue(card.draft.text.isEmpty())
        assertTrue(cancelled.isCancelled)
    }

    @Test
    fun simultaneousQuestionsDoNotLeakBetweenSessions() = runBlocking {
        val state = DesktopSessionUiState(Path.of("project"))
        val a = questionTestSession("a")
        val b = questionTestSession("b")
        val first = async(start = CoroutineStart.UNDISPATCHED) { state.userQuestionPrompter(a).ask(listOf(UserQuestion("A"))) }
        val second = async(start = CoroutineStart.UNDISPATCHED) { state.userQuestionPrompter(b).ask(listOf(UserQuestion("B"))) }
        val cardA = a.messages.single().userQuestions!!
        val cardB = b.messages.single().userQuestions!!
        assertTrue(cardA.requestId != cardB.requestId)
        cardA.selectOption("A 的草稿")
        cardB.advance(skip = true)
        assertEquals(listOf(UserQuestionAnswer(null)), second.await())
        assertTrue(first.isActive)
        assertEquals("A 的草稿", cardA.draft.text)
        cardA.advance()
        assertEquals(listOf(UserQuestionAnswer("A 的草稿")), first.await())
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun readingContextForMoreThanFiveMinutesDoesNotSkipAQuestion() = kotlinx.coroutines.test.runTest {
        val state = DesktopSessionUiState(Path.of("project"))
        val session = questionTestSession("a")
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            state.userQuestionPrompter(session).ask(listOf(UserQuestion("问题")))
        }
        val card = session.messages.single().userQuestions!!
        card.selectOption("未提交的草稿")
        advanceTimeBy(30 * 60 * 1000L)
        runCurrent()
        assertTrue(result.isActive)
        assertTrue(card.waiting)
        assertEquals("未提交的草稿", card.draft.text)
        card.advance()
        assertEquals(listOf(UserQuestionAnswer("未提交的草稿")), result.await())
    }
}
