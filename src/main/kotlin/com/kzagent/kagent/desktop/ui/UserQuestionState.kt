package com.kzagent.kagent.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.kzagent.kagent.tools.UserQuestion
import com.kzagent.kagent.tools.UserQuestionAnswer
import java.util.UUID

/** Owned by the request, not the composable: navigating away must not discard an answer. */
class UserQuestionState internal constructor(
    val sessionId: String,
    val questions: List<UserQuestion>,
    val requestId: String = UUID.randomUUID().toString(),
    initialStatus: UserQuestionStatus = UserQuestionStatus.WAITING,
    initialAnswers: List<UserQuestionAnswer> = emptyList(),
    onComplete: (List<UserQuestionAnswer>) -> Unit = {},
) {
    init { require(questions.isNotEmpty()) }
    private var completion: ((List<UserQuestionAnswer>) -> Unit)? = onComplete.takeIf { initialStatus == UserQuestionStatus.WAITING }
    var status by mutableStateOf(initialStatus)
        private set
    var index by mutableStateOf(0)
        private set
    private val drafts = mutableStateListOf<TextFieldValue>().also { list ->
        questions.indices.forEach { i -> list.add(TextFieldValue(initialAnswers.getOrNull(i)?.answer.orEmpty())) }
    }
    private val skipped = mutableStateListOf<Boolean>().also { list ->
        questions.indices.forEach { i -> list.add(initialAnswers.getOrNull(i)?.answer == null) }
    }
    var answers by mutableStateOf(initialAnswers)
        private set
    val draft: TextFieldValue get() = drafts[index]
    val waiting: Boolean get() = status == UserQuestionStatus.WAITING

    fun updateDraft(value: TextFieldValue) {
        if (!waiting) return
        drafts[index] = value
        skipped[index] = false
    }

    fun selectOption(label: String) = updateDraft(TextFieldValue(label, TextRange(label.length)))

    fun previous() { if (waiting && index > 0) index-- }

    /** Blank submission is not an implicit skip; declining a question is an explicit action. */
    @Synchronized
    fun advance(skip: Boolean = false) {
        if (!waiting || (!skip && draft.text.isBlank())) return
        skipped[index] = skip
        if (index < questions.lastIndex) index++ else {
            answers = questions.indices.map { i ->
                UserQuestionAnswer(if (skipped[i]) null else drafts[i].text.trim().takeIf { it.isNotEmpty() })
            }
            status = UserQuestionStatus.COMPLETED
            val callback = completion
            completion = null
            callback?.invoke(answers)
        }
    }

    @Synchronized
    internal fun interrupt() {
        // Cancellation may race a late click. The coroutine still owns the final outcome.
        completion = null
        status = UserQuestionStatus.INTERRUPTED
    }
}

enum class UserQuestionStatus { WAITING, COMPLETED, INTERRUPTED }

internal fun shouldSubmitUserQuestion(
    isEnter: Boolean, ctrl: Boolean, meta: Boolean, alt: Boolean, shift: Boolean,
    keyDown: Boolean, composing: Boolean,
): Boolean = isEnter && (ctrl || meta) && !alt && !shift && keyDown && !composing
