package com.kzagent.kagent.desktop

import com.kzagent.kagent.agent.SessionReader
import com.kzagent.kagent.agent.SessionWriter
import com.kzagent.kagent.llm.AgentMessage
import com.kzagent.kagent.llm.ModelToolCall
import com.kzagent.kagent.tools.UserQuestionAnswer
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UserQuestionHistoryTest {
    private fun call(id: String = "question-1") = ModelToolCall(id, "ask_user", """
        {"questions":[{"question":"哪种方案？","options":[{"label":"A","description":"说明"}]},{"question":"补充？"}]}
    """.trimIndent())
    private val result = """{"answers":[{"question_index":2,"status":"skipped"},{"question_index":1,"status":"answered","answer":"A"}]}"""

    @Test
    fun savedJsonlRestoresReadOnlyAnswersAndTimestamps() = runBlocking {
        val root = Files.createTempDirectory("kagent-question-history")
        val writer = SessionWriter.createNew(root)
        writer.append(AgentMessage.User("开始"))
        writer.append(AgentMessage.Assistant("请选择", listOf(call())))
        writer.append(AgentMessage.Tool("question-1", "ask_user", result, false))
        writer.append(AgentMessage.Assistant("继续执行"))
        val entries = SessionReader(root).loadEntries(writer.sessionPath)
        val display = entries.toDisplayMessagesWithTimestamps()
        assertEquals(listOf("user", "assistant", "user_question", "assistant"), display.map { it.role })
        val card = display[2].userQuestions!!
        assertEquals(entries[1].timestampMillis, display[2].timestampMillis)
        assertEquals(UserQuestionStatus.COMPLETED, card.status)
        assertEquals(listOf(UserQuestionAnswer("A"), UserQuestionAnswer(null)), card.answers)
        assertEquals("说明", card.questions.first().options.first().description)
        card.advance(skip = true)
        assertFalse(card.waiting)
        assertEquals("A", card.answers.first().answer)
    }

    @Test
    fun contextSnapshotKeepsQuestionProjectionWithoutChangingTheModelHistory() = runBlocking {
        val root = Files.createTempDirectory("kagent-question-snapshot")
        val writer = SessionWriter.createNew(root)
        val history = listOf(AgentMessage.Summary("之前的上下文"),
            AgentMessage.Assistant(null, listOf(call())), AgentMessage.Tool("question-1", "ask_user", result, false))
        writer.appendContextSnapshot(history, 100)
        val loaded = SessionReader(root).loadFile(writer.sessionPath)
        assertEquals(history, loaded)
        val card = loaded.toDisplayMessages().single().userQuestions!!
        assertEquals(UserQuestionStatus.COMPLETED, card.status)
        assertEquals("A", card.answers.first().answer)
    }

    @Test
    fun unfinishedHistoryIsInterruptedNotAResumableRequest() {
        val card = listOf(AgentMessage.Assistant(null, listOf(call()))).toDisplayMessages().single().userQuestions!!
        assertEquals(UserQuestionStatus.INTERRUPTED, card.status)
        card.selectOption("迟到的答案")
        card.advance()
        assertFalse(card.waiting)
        assertTrue(card.answers.isEmpty())
    }

    @Test
    fun malformedOrFailedToolResultsRemainVisibleAndNeverBecomeAnswered() {
        for ((content, error) in listOf("broken json" to false, result to true,
                """{"answers":[{"question_index":1,"status":"skipped"}]}""" to false,
                """{"answers":[{"question_index":1,"status":"skipped"},{"question_index":1,"status":"skipped"}]}""" to false)) {
            val display = listOf(AgentMessage.Assistant(null, listOf(call())),
                AgentMessage.Tool("question-1", "ask_user", content, error)).toDisplayMessages()
            assertEquals(UserQuestionStatus.INTERRUPTED, display.first().userQuestions!!.status)
            assertEquals("tool_result", display.last().role)
        }
    }

    @Test
    fun multipleToolCallsAreMatchedByIdAndOtherToolsRemainUnchanged() {
        val display = listOf(AgentMessage.Assistant(null, listOf(call("a"),
            ModelToolCall("read", "read_file", "{}"), call("b"))),
            AgentMessage.Tool("b", "ask_user", result, false),
            AgentMessage.Tool("read", "read_file", "file content", false)).toDisplayMessages()
        assertEquals(listOf("tool_call", "user_question", "user_question", "tool_result"), display.map { it.role })
        assertEquals(UserQuestionStatus.INTERRUPTED, display[1].userQuestions!!.status)
        assertEquals(UserQuestionStatus.COMPLETED, display[2].userQuestions!!.status)
        assertEquals("file content", display.last().content)
    }

    @Test
    fun malformedQuestionsFallBackToNormalToolDisplay() {
        val invalid = ModelToolCall("broken", "ask_user", "{bad")
        val display = listOf(AgentMessage.Assistant(null, listOf(invalid))).toDisplayMessages()
        assertEquals("tool_call", display.single().role)
        assertEquals(null, display.single().userQuestions)
    }
}
