package com.kzagent.kagent.tools

import com.kzagent.kagent.config.ModelSelection
import com.kzagent.kagent.config.ProviderConfig
import com.kzagent.kagent.config.ProviderKind
import com.kzagent.kagent.llm.AgentMessage
import com.kzagent.kagent.llm.AssistantReply
import com.kzagent.kagent.llm.ChatModel
import com.kzagent.kagent.llm.MIMO_PLUGIN_CONSOLE_URL
import com.kzagent.kagent.llm.OpenAiCompatibleClient
import com.kzagent.kagent.llm.UrlCitation
import com.kzagent.kagent.llm.WebSearchUsage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WebSearchToolsTest {
    @Test
    fun registersExplicitWebSearchToolSchemaAndExecutesIsolatedSearch() = runBlocking {
        var recordedMessages: List<AgentMessage> = emptyList()
        var recordedTools: List<JsonObject> = emptyList()
        val fakeModel = object : ChatModel {
            override suspend fun chat(messages: List<AgentMessage>, tools: List<JsonObject>): AssistantReply {
                recordedMessages = messages
                recordedTools = tools
                return AssistantReply(
                    content = "Kotlin 2.4 引入了多项编译器优化。",
                    annotations = listOf(
                        UrlCitation(
                            url = "https://kotlinlang.org/docs/whatsnew24.html",
                            title = "What's new in Kotlin 2.4",
                            summary = "Compiler improvements and language updates.",
                            siteName = "kotlinlang.org",
                            publishTime = "2026-11-01",
                        ),
                    ),
                    webSearchUsage = WebSearchUsage(toolUsage = 2, pageUsage = 4),
                )
            }
        }

        val registry = WebSearchTools(MimoWebSearchService(fakeModel)).registry()
        val definition = assertNotNull(registry.get("web_search"))
        assertEquals(5, definition.cost)
        assertFalse(definition.requiresApproval)

        val result = definition.handler(
            buildJsonObject {
                put("query", "Kotlin 2.4 release notes")
                put("max_results", 4)
            },
        )

        assertFalse(result.isError)
        assertEquals(2, recordedMessages.size)
        assertTrue(recordedMessages[0] is AgentMessage.System)
        assertEquals(AgentMessage.User("Kotlin 2.4 release notes"), recordedMessages[1])
        assertEquals(1, recordedTools.size)
        assertEquals("web_search", recordedTools.single()["type"]?.jsonPrimitive?.content)
        assertEquals("true", recordedTools.single()["force_search"]?.jsonPrimitive?.content)
        assertEquals("3", recordedTools.single()["max_keyword"]?.jsonPrimitive?.content)
        assertEquals("4", recordedTools.single()["limit"]?.jsonPrimitive?.content)

        assertContains(result.content, "Query: Kotlin 2.4 release notes")
        assertContains(result.content, "Search usage: 2 tool call(s), 4 page(s)")
        assertContains(result.content, "Kotlin 2.4 引入了多项编译器优化。")
        assertContains(result.content, "[1] What's new in Kotlin 2.4")
        assertContains(result.content, "URL: https://kotlinlang.org/docs/whatsnew24.html")
        assertContains(result.content, "Source: kotlinlang.org · 2026-11-01")
    }

    @Test
    fun endToEndWithMimoClientReturnsSourcesAndMapsDisabledPluginError() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        """
                        data: {"choices":[{"delta":{"annotations":[{"type":"url_citation","url":"https://example.com/ai","title":"AI News","site_name":"Example"}]}}]}

                        data: {"choices":[{"delta":{"content":"今日要闻摘要"}}],"usage":{"prompt_tokens":80,"completion_tokens":15,"total_tokens":95,"web_search_usage":{"tool_usage":1,"page_usage":2}}}

                        data: [DONE]
                        """.trimIndent(),
                    ),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(400)
                    .setBody("""{"error":{"code":"400","message":"Param Incorrect","param":"web search tool found in the request body, but webSearchEnabled is false","type":""}}"""),
            )

            OpenAiCompatibleClient(
                "mimo",
                ProviderConfig("mimo", "MiMo Code", ProviderKind.MIMOCODE, "sk-mimo-secret-token-123456", server.url("/").toString()),
                ModelSelection("mimo", "mimo-v2.6-pro"),
            ).use { client ->
                val tool = assertNotNull(WebSearchTools(MimoWebSearchService(client)).registry().get("web_search"))

                val okResult = tool.handler(buildJsonObject { put("query", "AI news") })
                assertFalse(okResult.isError)
                assertContains(okResult.content, "今日要闻摘要")
                assertContains(okResult.content, "https://example.com/ai")
                assertContains(okResult.content, "1 tool call(s), 2 page(s)")

                val sentBody = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
                assertEquals("web_search", sentBody["tools"]?.jsonArray?.single()?.jsonObject?.get("type")?.jsonPrimitive?.content)
                assertEquals("auto", sentBody["tool_choice"]?.jsonPrimitive?.content)

                val disabledResult = tool.handler(buildJsonObject { put("query", "AI news") })
                assertTrue(disabledResult.isError)
                assertContains(disabledResult.content, "联网搜索插件未开通")
                assertContains(disabledResult.content, MIMO_PLUGIN_CONSOLE_URL)
                assertFalse(disabledResult.content.contains("sk-mimo-secret-token-123456"))
            }
        }
    }

    @Test
    fun validatesArgumentsAndRethrowsCancellation() = runBlocking {
        val cancellingModel = object : ChatModel {
            override suspend fun chat(messages: List<AgentMessage>, tools: List<JsonObject>): AssistantReply {
                throw CancellationException("cancelled")
            }
        }
        val tool = assertNotNull(WebSearchTools(MimoWebSearchService(cancellingModel)).registry().get("web_search"))

        assertFailsWith<IllegalArgumentException> {
            tool.handler(buildJsonObject { put("query", "   ") })
        }
        assertFailsWith<IllegalArgumentException> {
            tool.handler(buildJsonObject { put("query", "test"); put("max_results", 0) })
        }
        assertFailsWith<CancellationException> {
            tool.handler(buildJsonObject { put("query", "test") })
        }

        val longQueryResult = MimoWebSearchService(cancellingModel).search("a".repeat(MimoWebSearchService.MAX_QUERY_CHARS + 1))
        assertTrue(longQueryResult.isError)
        assertContains(longQueryResult.content, "too long")
    }
}
