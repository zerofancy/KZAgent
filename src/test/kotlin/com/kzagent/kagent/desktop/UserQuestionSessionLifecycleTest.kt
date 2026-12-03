package com.kzagent.kagent.desktop

import com.kzagent.kagent.desktop.app.DesktopSessionUiState
import com.kzagent.kagent.desktop.app.createAgentObserver
import com.kzagent.kagent.tools.UserQuestion
import com.kzagent.kagent.tools.UserQuestionAnswer
import com.kzagent.kagent.tools.ToolResult
import java.nio.file.Files
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class UserQuestionSessionLifecycleTest {
    @Test
    fun switchingSessionsPreservesDraftAndDeletingOneCancelsOnlyItsRequest() = runBlocking {
        val root = Files.createTempDirectory("kagent-question-session")
        val state = DesktopSessionUiState(root)
        SessionManager(state.approvalPolicy, root, sessionQuestionPrompter = state::userQuestionPrompter).use { manager ->
            manager.loadSessions(root)
            val a = manager.startNewSessionInWorkspace(root)
            val b = manager.startNewSessionInWorkspace(root)
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                state.userQuestionPrompter(a).ask(listOf(UserQuestion("一"), UserQuestion("二")))
            }
            a.currentJob = first
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                state.userQuestionPrompter(b).ask(listOf(UserQuestion("B")))
            }
            b.currentJob = second
            val cardA = a.messages.single().userQuestions!!
            val cardB = b.messages.single().userQuestions!!
            manager.switchTo(manager.sessions.indexOf(a))
            cardA.selectOption("A 第一题")
            cardA.advance()
            cardA.selectOption("A 第二题草稿")
            manager.switchTo(manager.sessions.indexOf(b))
            manager.switchTo(manager.sessions.indexOf(a))
            assertSame(cardA, manager.activeSession().messages.single().userQuestions)
            assertEquals(1, cardA.index)
            assertEquals("A 第二题草稿", cardA.draft.text)
            assertTrue(manager.deleteSessionById(a.id))
            assertTrue(first.isCancelled)
            assertEquals(UserQuestionStatus.INTERRUPTED, cardA.status)
            cardA.advance()
            assertTrue(second.isActive)
            assertTrue(cardB.waiting)
            cardB.selectOption("B 的回答")
            cardB.advance()
            assertEquals(listOf(UserQuestionAnswer("B 的回答")), second.await())
        }
    }

    @Test
    fun invalidatingRuntimesCancelsPendingQuestions() = runBlocking {
        val root = Files.createTempDirectory("kagent-question-invalidation")
        val state = DesktopSessionUiState(root)
        SessionManager(state.approvalPolicy, root).use { manager ->
            manager.loadSessions(root)
            val session = manager.startNewSessionInWorkspace(root)
            val request = async(start = CoroutineStart.UNDISPATCHED) {
                state.userQuestionPrompter(session).ask(listOf(UserQuestion("等待")))
            }
            session.currentJob = request
            val card = session.messages.single().userQuestions!!
            manager.invalidateRuntimes()
            request.join()
            assertTrue(request.isCancelled)
            assertFalse(card.waiting)
            assertEquals(UserQuestionStatus.INTERRUPTED, card.status)
        }
    }

    @Test
    fun observerAndPrompterRenderExactlyOneCardAtTheToolCallPosition() = runBlocking {
        val state = DesktopSessionUiState(java.nio.file.Path.of("project"))
        val session = questionTestSession("a")
        val observer = createAgentObserver(session, null)
        observer.onAssistantMessage("前文")
        observer.onToolCallStarted("ask_user", "{}")
        val request = async(start = CoroutineStart.UNDISPATCHED) {
            state.userQuestionPrompter(session).ask(listOf(UserQuestion("问题")))
        }
        session.messages.last().userQuestions!!.advance(skip = true)
        request.await()
        observer.onToolResult("ask_user", ToolResult.ok("{}"))
        observer.onAssistantMessage("后文")
        assertEquals(listOf("assistant", "user_question", "assistant"), session.messages.map { it.role })
        observer.onToolResult("ask_user", ToolResult.error("参数错误"))
        assertEquals("参数错误", session.messages.last().content)
    }
}
