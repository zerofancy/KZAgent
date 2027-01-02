package com.kzagent.kagent.desktop

import androidx.compose.runtime.mutableStateListOf
import com.kzagent.kagent.desktop.app.createAgentObserver
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The desktop session keeps a transient partial-assistant buffer that only exists while streaming. */
class AssistantStreamingDisplayTest {
    private fun session(id: String) = SessionData(
        id,
        id,
        Path.of("project"),
        Path.of("project", "$id.jsonl"),
        messages = mutableStateListOf(),
    )

    @Test
    fun deltasAccumulateAndFinalMessageClearsTheBuffer() = runBlocking {
        val session = session("stream-1")
        val observer = createAgentObserver(session, null)

        observer.onModelRequest(1)
        assertNull(session.streamingText)
        observer.onAssistantDelta("Hel")
        observer.onAssistantDelta("lo")
        assertEquals("Hello", session.streamingText)

        observer.onAssistantMessage("Hello")
        assertNull(session.streamingText)
        assertEquals("Hello", session.messages.last().content)
        assertEquals("assistant", session.messages.last().role)
    }

    @Test
    fun streamResetDropsPartialTextFromAFailedAttempt() = runBlocking {
        val session = session("stream-2")
        val observer = createAgentObserver(session, null)

        observer.onAssistantDelta("partial ")
        observer.onAssistantStreamReset()
        assertNull(session.streamingText)

        observer.onAssistantDelta("final")
        assertEquals("final", session.streamingText)
    }

    @Test
    fun toolCallOrModelRequestClearsAnyLeftoverPartialText() = runBlocking {
        val session = session("stream-3")
        val observer = createAgentObserver(session, null)

        observer.onAssistantDelta("stale")
        observer.onToolCallStarted("read_file", """{"path":"a"}""")
        assertNull(session.streamingText)

        observer.onAssistantDelta("more")
        observer.onModelRequest(2)
        assertNull(session.streamingText)
        assertTrue(session.messages.isNotEmpty())
    }

    @Test
    fun sessionsStartWithoutPartialText() {
        assertNull(session("fresh").streamingText)
    }
}
