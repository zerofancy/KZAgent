package com.kzagent.kagent.desktop

import com.kzagent.kagent.llm.AgentMessage
import com.kzagent.kagent.llm.UrlCitation
import com.kzagent.kagent.llm.WebSearchUsage
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopAppToolSummaryTest {
    @Test
    fun extractsArgumentFromLargeJsonWithoutRegexStackOverflow() {
        val patch = buildString {
            appendLine("diff --git a/doc/index.html b/doc/index.html")
            appendLine("--- /dev/null")
            appendLine("+++ b/doc/index.html")
            appendLine("@@ -0,0 +1,20000 @@")
            repeat(20_000) { appendLine("+<div>line $it with \\\"quotes\\\"</div>") }
        }
        val argsJson = buildJsonObject { put("patch", patch) }.toString()

        assertEquals(patch, extractArg(argsJson, "patch"))
        assertEquals(listOf("doc/index.html"), extractPatchedFiles(argsJson))
    }

    @Test
    fun malformedArgumentsHaveSafeFallback() {
        assertEquals(null, extractArg("{not-json", "patch"))
        assertEquals(listOf("(patch)"), extractPatchedFiles("{not-json"))
    }

    @Test
    fun formatsStaticWebFetchSummary() {
        val args = buildJsonObject { put("url", "https://example.com/docs") }.toString()
        val searchArgs = buildJsonObject { put("query", "Kotlin 2.4") }.toString()

        assertEquals("获取网页: https://example.com/docs", formatToolCallSummary("fetch_web_page", args))
        assertEquals("联网搜索: Kotlin 2.4", formatToolCallSummary("web_search", searchArgs))
    }

    @Test
    fun formatsTodoToolSummaries() {
        val args = buildJsonObject {
            put("operations", kotlinx.serialization.json.buildJsonArray {
                add(buildJsonObject {
                    put("operation", "create")
                    put("id", "one")
                })
                add(buildJsonObject {
                    put("operation", "delete")
                    put("id", "two")
                })
            })
        }.toString()

        assertEquals("查看 Todo", formatToolCallSummary("todo_read", "{}"))
        assertEquals("更新 Todo（2 项操作）", formatToolCallSummary("todo_write", args))
    }

    @Test
    fun scopedInstructionsAreHiddenFromConversationDisplay() {
        val messages = listOf(
            AgentMessage.ScopedInstruction("src/AGENTS.md", "src", "guidance"),
            AgentMessage.User("visible"),
        )

        assertEquals(listOf(DisplayMessage("user", "visible")), messages.toDisplayMessages())
    }

    @Test
    fun headerUsesWorkspaceFolderNameAsProjectName() {
        val parent = Files.createTempDirectory("kagent-project-name")
        val workspace = parent.resolve("GoProxyCopy").also(Files::createDirectories)

        assertEquals("GoProxyCopy", workspaceProjectName(workspace))
    }

    @Test
    fun formatsMessageTimestampInSystemZone() {
        val timestamp = Instant.parse("2026-01-02T03:04:05Z")
        val expected = java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")
            .withZone(ZoneId.systemDefault())
            .format(timestamp)

        assertEquals(expected, formatMessageTimestamp(timestamp.toEpochMilli()))
    }

    @Test
    fun toDisplayMessagesPreservesAnnotationsAndWebSearchUsage() {
        val citation = UrlCitation(url = "https://example.com/news", title = "新闻标题")
        val usage = WebSearchUsage(toolUsage = 2, pageUsage = 4)
        val messages = listOf(
            AgentMessage.Assistant("摘要", annotations = listOf(citation), webSearchUsage = usage),
            AgentMessage.Assistant("无搜索", webSearchUsage = WebSearchUsage(0, 0)),
        )

        val displayed = messages.toDisplayMessages()

        assertEquals(2, displayed.size)
        assertEquals(listOf(citation), displayed[0].annotations)
        assertEquals(usage, displayed[0].webSearchUsage)
        assertEquals(emptyList(), displayed[1].annotations)
        assertEquals(null, displayed[1].webSearchUsage)
    }

    @Test
    fun formatsWebSearchUsageSummaryAndSafeCitationUris() {
        assertEquals("本次联网搜索：2 次调用 / 5 页", formatWebSearchUsageSummary(WebSearchUsage(2, 5)))
        assertEquals(null, formatWebSearchUsageSummary(WebSearchUsage(0, 0)))
        assertEquals(null, formatWebSearchUsageSummary(null))

        assertEquals("https://example.com/a", parseSafeCitationUri("https://example.com/a")?.toString())
        assertEquals("http://example.com/b", parseSafeCitationUri("http://example.com/b")?.toString())
        assertEquals(null, parseSafeCitationUri("javascript:alert(1)"))
        assertEquals(null, parseSafeCitationUri("file:///etc/passwd"))
        assertEquals(null, parseSafeCitationUri("not a uri"))

        assertEquals("标题", formatCitationDisplayTitle(UrlCitation("https://example.com", title = "标题", siteName = "站点")))
        assertEquals("站点", formatCitationDisplayTitle(UrlCitation("https://example.com", siteName = "站点")))
        assertEquals("https://example.com", formatCitationDisplayTitle(UrlCitation("https://example.com")))
    }
}
