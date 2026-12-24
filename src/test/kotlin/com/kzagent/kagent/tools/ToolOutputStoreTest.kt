package com.kzagent.kagent.tools

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ToolOutputStoreTest {
    @Test
    fun inspectSupportsTailRangeAndSearchModes() {
        val dir = Files.createTempDirectory("kagent-output-store-test")
        val store = ToolOutputStore(dir)
        val content = (1..30).joinToString("\n") { i ->
            if (i == 12) "line $i: ERROR something went wrong" else "line $i: normal log"
        }
        val meta = store.storeText("mock_tool", content)

        val tail = store.inspect(meta.id, mode = InspectMode.TAIL, limit = 5)
        assertEquals(30, tail.totalLines)
        assertContains(tail.content, "26: line 26: normal log")
        assertContains(tail.content, "30: line 30: normal log")
        assertFalse(tail.content.contains("25: line 25"))

        val range = store.inspect(meta.id, mode = InspectMode.RANGE, startLine = 10, limit = 4)
        assertContains(range.content, "10: line 10: normal log")
        assertContains(range.content, "12: line 12: ERROR something went wrong")
        assertContains(range.content, "13: line 13: normal log")
        assertFalse(range.content.contains("14: line 14"))

        val search = store.inspect(meta.id, mode = InspectMode.SEARCH, query = "error", contextLines = 1)
        assertEquals(1, search.matchCount)
        assertContains(search.content, "11  line 11: normal log")
        assertContains(search.content, "12> line 12: ERROR something went wrong")
        assertContains(search.content, "13  line 13: normal log")

        val regexSearch = store.inspect(meta.id, mode = InspectMode.SEARCH, query = "line (1|2)2:", regex = true, contextLines = 0)
        assertEquals(2, regexSearch.matchCount)
        assertContains(regexSearch.content, "12>")
        assertContains(regexSearch.content, "22>")
    }

    @Test
    fun spoolWriterCapsDiskUsageAndMarksTruncatedOnDisk() {
        val dir = Files.createTempDirectory("kagent-output-cap-test")
        val store = ToolOutputStore(dir, maxSpoolBytes = 64)
        val writer = store.openStream("run_command", customId = "cmd-cap")
        writer.use {
            it.write("a".repeat(50).toByteArray())
            it.write("b".repeat(50).toByteArray())
        }
        assertEquals(64L, writer.totalBytes)
        assertTrue(writer.truncatedOnDisk)
        val decoded = store.readDecodedText("cmd-cap")
        assertNotNull(decoded)
        assertEquals(64, decoded.length)
        assertTrue(decoded.startsWith("a".repeat(50)))
        assertTrue(decoded.endsWith("b".repeat(14)))
    }

    @Test
    fun outputGuardTruncatesHeadAndTailAndSpoolsToDisk() {
        val dir = Files.createTempDirectory("kagent-output-guard-test")
        val store = ToolOutputStore(dir)
        val guard = ToolOutputGuard(outputStore = store, contextWindowSize = 20_000, maxOutputTokens = 1_000)
        val headMarker = "HEAD_START_MARKER\n"
        val tailMarker = "\nTAIL_FINAL_ERROR_MARKER"
        val huge = headMarker + "x".repeat(guard.maxOutputChars + 2_000) + tailMarker

        val guarded = guard.guard("mcp_tool", ToolResult.ok(huge))
        assertTrue(guarded.content.length <= guard.maxOutputChars + 100)
        assertContains(guarded.content, "HEAD_START_MARKER")
        assertContains(guarded.content, "TAIL_FINAL_ERROR_MARKER")
        assertContains(guarded.content, "output_id=\"out-1\"")

        val inspected = store.inspect("out-1", mode = InspectMode.SEARCH, query = "TAIL_FINAL_ERROR_MARKER")
        assertEquals(1, inspected.matchCount)
    }

    @Test
    fun computeMaxOutputCharsRespectsContextWindowCap() {
        assertEquals(30_000, ToolOutputGuard.computeMaxOutputChars(1_000_000))
        // 15% of 40_000 = 6_000 tokens -> 18_000 chars
        assertEquals(18_000, ToolOutputGuard.computeMaxOutputChars(40_000))
        // Floor at 2_000 chars for very small test windows
        assertEquals(2_000, ToolOutputGuard.computeMaxOutputChars(1_000))
    }
}
