package com.kzagent.kagent.desktop

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.kzagent.kagent.tools.UserQuestion
import com.kzagent.kagent.tools.UserQuestionAnswer
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal fun questionTestSession(id: String) = SessionData(
    id, id, Path.of("project"), Path.of("project", "$id.jsonl"), messages = mutableStateListOf(),
)

class UserQuestionStateTest {
    @Test
    fun multiQuestionDraftsSelectionAndPreviousAnswersSurviveNavigation() {
        var submitted: List<UserQuestionAnswer>? = null
        val state = UserQuestionState("a", listOf(UserQuestion("第一题"), UserQuestion("第二题")), onComplete = { submitted = it })
        state.advance() // Empty submission is not a skip.
        assertEquals(0, state.index)
        state.updateDraft(TextFieldValue("第一行\n第二行", TextRange(2)))
        state.advance()
        state.selectOption("第二题草稿")
        state.previous()
        assertEquals("第一行\n第二行", state.draft.text)
        assertEquals(TextRange(2), state.draft.selection)
        state.updateDraft(TextFieldValue(" 修改后的答案 "))
        state.advance()
        assertEquals("第二题草稿", state.draft.text)
        state.advance()
        assertEquals(listOf(UserQuestionAnswer("修改后的答案"), UserQuestionAnswer("第二题草稿")), submitted)
        state.selectOption("不能修改已提交答案")
        state.previous()
        assertEquals(UserQuestionStatus.COMPLETED, state.status)
        assertEquals("第二题草稿", state.draft.text)
    }

    @Test
    fun explicitSkipDoesNotSubmitTheUnfinishedDraft() {
        val state = UserQuestionState("a", listOf(UserQuestion("一"), UserQuestion("二")))
        state.selectOption("不应提交的草稿")
        state.advance(skip = true)
        state.selectOption("保留")
        state.advance()
        assertEquals(listOf(UserQuestionAnswer(null), UserQuestionAnswer("保留")), state.answers)
    }

    @Test
    fun interruptedAndRestoredCardsCannotBeSubmitted() {
        var completions = 0
        val state = UserQuestionState("a", listOf(UserQuestion("一")), onComplete = { completions++ })
        state.interrupt()
        state.selectOption("迟到的回答")
        state.advance(skip = true)
        assertEquals(0, completions)
        assertEquals(UserQuestionStatus.INTERRUPTED, state.status)
        val restored = UserQuestionState("a", state.questions, initialStatus = UserQuestionStatus.COMPLETED,
            initialAnswers = listOf(UserQuestionAnswer("历史答案")), onComplete = { completions++ })
        restored.selectOption("不能编辑")
        restored.advance()
        assertEquals("历史答案", restored.draft.text)
        assertEquals(0, completions)
    }

    @Test
    fun submissionShortcutDoesNotConsumeNewlinesOrImeComposition() {
        fun submit(enter: Boolean = true, ctrl: Boolean = false, meta: Boolean = false,
            alt: Boolean = false, shift: Boolean = false, down: Boolean = true, composing: Boolean = false) =
            shouldSubmitUserQuestion(enter, ctrl, meta, alt, shift, down, composing)
        assertTrue(submit(ctrl = true))
        assertTrue(submit(meta = true))
        assertFalse(submit())
        assertFalse(submit(ctrl = true, composing = true))
        assertFalse(submit(meta = true, composing = true))
        assertFalse(submit(ctrl = true, down = false))
        assertFalse(submit(ctrl = true, enter = false))
        assertFalse(submit(ctrl = true, alt = true))
        assertFalse(submit(ctrl = true, shift = true))
    }
}
