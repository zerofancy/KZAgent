package com.kzagent.kagent.llm

import com.kzagent.kagent.config.AppConfig
import com.kzagent.kagent.config.ModelSelection
import com.kzagent.kagent.config.ProviderConfig
import com.kzagent.kagent.config.ProviderKind
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeepSeekClientTest {
    private val fastRetryPolicy = RetryPolicy(
        maxAttempts = 4,
        initialDelayMs = 1L,
        maxDelayMs = 10L,
        jitterRatio = 0.0,
    )

    @Test
    fun bufferedCallsRetryTruncatedStreamsWithoutKeepingPartialContent() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"discard me\"}}]}\n\n"))
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"complete\"}}]}\n\ndata: [DONE]\n\n"))
            DeepSeekClient(testConfig(server), fastRetryPolicy).use { client ->
                assertEquals("complete", client.chat(listOf(AgentMessage.User("hello")), emptyList()).content)
                assertEquals(2, server.requestCount)
                assertEquals(server.takeRequest().body.readUtf8(), server.takeRequest().body.readUtf8())
            }
        }
    }

    @Test
    fun truncatedStreamsExhaustBoundedRetriesWithMetadataOnly() = runBlocking {
        MockWebServer().use { server ->
            repeat(4) {
                server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setHeader("x-request-id", "request-123")
                    .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"private response\"},\"finish_reason\":\"stop\"}]}\n\n"))
            }
            DeepSeekClient(testConfig(server), fastRetryPolicy).use { client ->
                val error = assertFailsWith<ProviderApiException> {
                    client.chat(listOf(AgentMessage.User("private prompt")), emptyList())
                }
                assertEquals(4, server.requestCount)
                assertContains(error.message.orEmpty(), "requestId=request-123")
                assertContains(error.message.orEmpty(), "finishReason=stop")
                assertFalse(error.message.orEmpty().contains("private"))
            }
        }
    }

    @Test
    fun streamingCallbacksAreNotReplayedOnTruncation() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n"))
            DeepSeekClient(testConfig(server), fastRetryPolicy).use { client ->
                val partials = mutableListOf<String>()
                assertFailsWith<ProviderApiException> {
                    client.chatStreaming(listOf(AgentMessage.User("hello")), emptyList()) { partials += it }
                }
                assertEquals(listOf("partial"), partials)
                assertEquals(1, server.requestCount)
            }
        }
    }

    @Test
    fun openRouterStreamingErrorIsReportedInsteadOfReturningEmptyContent() = runBlocking {
        MockWebServer().use { server ->
            repeat(4) {
                server.enqueue(
                    MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody(
                            "data: {\"error\":{\"code\":429,\"message\":\"rate limited\"},\"choices\":[]}" +
                                "\n\ndata: [DONE]\n\n",
                        ),
                )
            }
            val client = OpenAiCompatibleClient(
                "openrouter",
                ProviderConfig("openrouter", "OpenRouter", ProviderKind.OPENROUTER, "sk-or-test-secret", server.url("/api/v1").toString()),
                ModelSelection("openrouter", "vendor/agent"),
                fastRetryPolicy,
            )

            client.use {
                val error = assertFailsWith<ProviderApiException> {
                    it.chat(listOf(AgentMessage.User("hello")), emptyList())
                }

                assertEquals(429, error.statusCode)
                assertTrue(error.retryable)
                assertContains(error.message.orEmpty(), "OpenRouter API streaming error")
                assertContains(error.message.orEmpty(), "rate limited")
                assertEquals(4, server.requestCount)
                assertEquals("/api/v1/chat/completions", server.takeRequest().path)
            }
        }
    }
    @Test
    fun scopedInstructionIsSentAsSystemMessageWithSourceAndScope() {
        val message = AgentMessage.ScopedInstruction(
            sourcePath = "src/AGENTS.md",
            scopePath = "src",
            content = "source guidance",
        )

        val json = message.toDeepSeekJson()
        val content = json["content"].toString()

        assertEquals("\"system\"", json["role"].toString())
        assertTrue("src/AGENTS.md" in content)
        assertTrue("Applies to: src" in content)
        assertTrue("source guidance" in content)
    }

    @Test
    fun streamingClientSendsExpectedRequestAndMapsResponse() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        """
                        data: {"choices":[{"delta":{"content":"hello "}}]}

                        data: {"choices":[{"delta":{"content":"world","tool_calls":[{"index":0,"id":"call-1","type":"function","function":{"name":"read_file","arguments":"{\"path\":\"README.md\"}"}}]}}],"usage":{"prompt_tokens":12,"completion_tokens":3,"total_tokens":15}}

                        data: [DONE]
                        """.trimIndent(),
                    ),
            )
            val client = DeepSeekClient(testConfig(server))
            val tool = buildJsonObject { put("type", "function") }

            val partials = mutableListOf<String>()
            val reply = client.chatStreaming(
                messages = listOf(AgentMessage.User("hello")),
                tools = listOf(tool),
                onPartialContent = partials::add,
            )

            assertEquals(listOf("hello ", "world"), partials)
            assertEquals("hello world", reply.content)
            assertEquals("read_file", reply.toolCalls.single().name)
            assertEquals(12, reply.promptTokens)
            assertEquals(15, reply.totalTokens)
            val request = server.takeRequest()
            assertEquals("/chat/completions", request.path)
            assertEquals("Bearer sk-network-test-secret", request.getHeader("Authorization"))
            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
            assertEquals("deepseek-test", body["model"]?.jsonPrimitive?.content)
            assertEquals("auto", body["tool_choice"]?.jsonPrimitive?.content)
            assertTrue(body["stream"]?.jsonPrimitive?.content == "true")
            assertEquals(
                "true",
                body["stream_options"]?.jsonObject?.get("include_usage")?.jsonPrimitive?.content,
            )
            assertEquals("0.2", body["temperature"]?.jsonPrimitive?.content)
            assertEquals("user", body["messages"]?.jsonArray?.single()?.jsonObject
                ?.get("role")?.jsonPrimitive?.content)
            assertEquals(1, body["tools"]?.jsonArray?.size)
        }
    }

    @Test
    fun nonRetryableHttpErrorsAreBoundedRedactedAndNotRetried() = runBlocking {
        MockWebServer().use { server ->
            val secret = "sk-abcdefghijklmnopqrstuvwxyz"
            server.enqueue(
                MockResponse()
                    .setResponseCode(403)
                    .setBody("$secret ${"x".repeat(20_000)}"),
            )
            val error = assertFailsWith<DeepSeekException> {
                DeepSeekClient(testConfig(server), fastRetryPolicy).use {
                    it.chat(listOf(AgentMessage.User("hello")), emptyList())
                }
            }

            assertEquals(403, error.statusCode)
            assertFalse(error.retryable)
            assertFalse(error.message.orEmpty().contains(secret))
            assertContains(error.message.orEmpty(), "***REDACTED***")
            assertContains(error.message.orEmpty(), "[truncated]")
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun retriesTransientHttpErrorsAndNetworkDisconnects() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(429)
                    .setHeader("Retry-After", "0")
                    .setBody("""{"error":{"message":"too many requests"}}"""),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(503)
                    .setBody("upstream unavailable"),
            )
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"recovered\"}}]}\n\ndata: [DONE]\n\n"),
            )

            DeepSeekClient(testConfig(server), fastRetryPolicy).use { client ->
                val reply = client.chat(listOf(AgentMessage.User("hello")), emptyList())
                assertEquals("recovered", reply.content)
                assertEquals(4, server.requestCount)
            }
        }
    }

    @Test
    fun retryPolicyComputesExponentialBackoffWithJitterAndRetryAfter() {
        val deterministic = RetryPolicy(
            maxAttempts = 4,
            initialDelayMs = 500L,
            maxDelayMs = 30_000L,
            jitterRatio = 0.2,
            randomDouble = { 0.5 }, // midpoint => 0 jitter
        )
        assertEquals(500L, deterministic.delayMillisFor(1))
        assertEquals(1000L, deterministic.delayMillisFor(2))
        assertEquals(2000L, deterministic.delayMillisFor(3))
        assertEquals(4000L, deterministic.delayMillisFor(1, retryAfterMs = 4000L))
        assertEquals(30_000L, deterministic.delayMillisFor(1, retryAfterMs = 120_000L))

        val lowJitter = deterministic.copy(randomDouble = { 0.0 })
        val highJitter = deterministic.copy(randomDouble = { 1.0 })
        assertEquals(400L, lowJitter.delayMillisFor(1))
        assertEquals(600L, highJitter.delayMillisFor(1))

        assertEquals(2000L, parseRetryAfterMillis("2"))
        assertEquals(0L, parseRetryAfterMillis("0"))
        assertEquals(null, parseRetryAfterMillis("-1"))
        val now = java.time.ZonedDateTime.parse(
            "Fri, 01 Jan 2027 12:00:00 GMT",
            java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME,
        ).toInstant().toEpochMilli()
        assertEquals(
            5_000L,
            parseRetryAfterMillis("Fri, 01 Jan 2027 12:00:05 GMT", nowMillis = now),
        )
    }

    @Test
    fun fallsBackWhenEndpointRejectsStreamOptionsOrTemperature() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(400)
                    .setBody("""{"error":{"message":"Unknown field: stream_options"}}"""),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(400)
                    .setBody("""{"error":{"message":"Unsupported value: 'temperature' does not support 0.2 with this model. Only the default (1) value is supported."}}"""),
            )
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"first\"}}]}\n\ndata: [DONE]\n\n"),
            )
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"second\"}}]}\n\ndata: [DONE]\n\n"),
            )

            DeepSeekClient(testConfig(server), fastRetryPolicy).use { client ->
                assertEquals("first", client.chat(listOf(AgentMessage.User("one")), emptyList()).content)
                assertEquals("second", client.chat(listOf(AgentMessage.User("two")), emptyList()).content)

                val firstBody = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
                val secondBody = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
                val thirdBody = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
                val fourthBody = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject

                assertTrue(firstBody["stream_options"] != null)
                assertTrue(firstBody["temperature"] != null)
                assertEquals(null, secondBody["stream_options"])
                assertTrue(secondBody["temperature"] != null)
                assertEquals(null, thirdBody["stream_options"])
                assertEquals(null, thirdBody["temperature"])
                // Subsequent call remembers the learned fallbacks without extra 400 round-trips.
                assertEquals(null, fourthBody["stream_options"])
                assertEquals(null, fourthBody["temperature"])
            }
        }
    }

    @Test
    fun omitsTemperatureForFixedReasoningModelsAndMetadataDisabledModels() = runBlocking {
        MockWebServer().use { server ->
            repeat(3) {
                server.enqueue(
                    MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n"),
                )
            }
            val provider = ProviderConfig(
                "openrouter",
                "OpenRouter",
                ProviderKind.OPENROUTER,
                "sk-or-test-secret",
                server.url("/api/v1").toString(),
            )

            OpenAiCompatibleClient(
                "openrouter",
                provider,
                ModelSelection("openrouter", "openai/o3-mini"),
                fastRetryPolicy,
            ).use { it.chat(listOf(AgentMessage.User("hi")), emptyList()) }

            OpenAiCompatibleClient(
                "openrouter",
                provider,
                ModelSelection("openrouter", "vendor/custom", supportsTemperature = false),
                fastRetryPolicy,
            ).use { it.chat(listOf(AgentMessage.User("hi")), emptyList()) }

            OpenAiCompatibleClient(
                "openrouter",
                provider,
                ModelSelection("openrouter", "openai/gpt-4o"),
                fastRetryPolicy,
            ).use { it.chat(listOf(AgentMessage.User("hi")), emptyList()) }

            val o3Body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            val metadataBody = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            val gpt4oBody = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject

            assertEquals(null, o3Body["temperature"])
            assertEquals(null, metadataBody["temperature"])
            assertEquals("0.2", gpt4oBody["temperature"]?.jsonPrimitive?.content)
        }
    }

    @Test
    fun redirectsAreNotFollowed() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(307)
                    .setHeader("Location", "/redirected"),
            )

            val error = assertFailsWith<DeepSeekException> {
                DeepSeekClient(testConfig(server)).chat(listOf(AgentMessage.User("hello")), emptyList())
            }

            assertEquals(307, error.statusCode)
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun emptyAndMalformedSuccessfulResponsesFailClearly() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody("data: {\"choices\":[]}\n\ndata: [DONE]\n"),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(204),
            )
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody("data: {\"choices\":\n\ndata: [DONE]\n"),
            )
            val client = DeepSeekClient(testConfig(server))
            val messages = listOf(AgentMessage.User("hello"))

            assertContains(
                assertFailsWith<DeepSeekException> { client.chat(messages, emptyList()) }.message.orEmpty(),
                "no choices",
            )
            assertContains(
                assertFailsWith<DeepSeekException> { client.chat(messages, emptyList()) }.message.orEmpty(),
                "ended before [DONE]",
            )
            assertContains(
                assertFailsWith<DeepSeekException> { client.chat(messages, emptyList()) }.message.orEmpty(),
                "malformed streaming data",
            )
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun cancellingCoroutineCancelsStreamingCall() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val request = async(start = CoroutineStart.UNDISPATCHED) {
                DeepSeekClient(testConfig(server)).chat(listOf(AgentMessage.User("hello")), emptyList())
            }
            assertTrue(server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS) != null)

            withTimeout(5_000) {
                request.cancelAndJoin()
            }

            assertTrue(request.isCancelled)
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun toolCallsWithBlankIdOrNameAreDropped() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"\",\"type\":\"function\",\"function\":{\"name\":\"\",\"arguments\":\"{\\\"query\\\":\\\"x\\\"}\"}}]}}]}\n\n" +
                            "data: [DONE]\n\n",
                    ),
            )
            val client = DeepSeekClient(testConfig(server))

            val reply = client.chat(
                listOf(AgentMessage.User("hello")),
                listOf(buildJsonObject { put("type", "function") }),
            )

            assertTrue(reply.toolCalls.isEmpty())
        }
    }

    @Test
    fun mimoClientForwardsReasoningContentFromHistory() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        "data: {\"choices\":[{\"delta\":{\"content\":\"final\",\"reasoning_content\":\"step by step\"}}]}\n\n" +
                            "data: [DONE]\n\n",
                    ),
            )
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n"),
            )
            val client = OpenAiCompatibleClient(
                "mimo",
                ProviderConfig("mimo", "MiMo Code", ProviderKind.MIMOCODE, "sk-mimo-test-secret", server.url("/").toString()),
                ModelSelection("mimo", "mimo-v2.6-pro"),
            )

            val first = client.chat(listOf(AgentMessage.User("hi")), emptyList())
            assertEquals("step by step", first.reasoningContent)
            client.chat(
                listOf(
                    AgentMessage.Assistant(first.content, first.toolCalls, first.reasoningContent),
                    AgentMessage.User("again"),
                ),
                emptyList(),
            )

            server.takeRequest()
            val request = server.takeRequest()
            val messages = Json.parseToJsonElement(request.body.readUtf8())
                .jsonObject["messages"]?.jsonArray.orEmpty()
            val assistantJson = messages.first {
                it.jsonObject["role"]?.jsonPrimitive?.content == "assistant"
            }.jsonObject
            assertEquals("step by step", assistantJson["reasoning_content"]?.jsonPrimitive?.content)
        }
    }

    @Test
    fun deepSeekOmitsReasoningContentField() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n"),
            )
            val client = DeepSeekClient(testConfig(server))

            client.chat(
                listOf(
                    AgentMessage.Assistant("answer", emptyList(), "reasoning trace"),
                    AgentMessage.User("again"),
                ),
                emptyList(),
            )

            val messages = Json.parseToJsonElement(server.takeRequest().body.readUtf8())
                .jsonObject["messages"]?.jsonArray.orEmpty()
            val assistantJson = messages.first {
                it.jsonObject["role"]?.jsonPrimitive?.content == "assistant"
            }.jsonObject
            assertEquals(null, assistantJson["reasoning_content"])
        }
    }

    @Test
    fun mimoDoesNotImplicitlyInjectWebSearchIntoOrdinaryToolRequests() = runBlocking {
        MockWebServer().use { server ->
            repeat(2) {
                server.enqueue(
                    MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n"),
                )
            }
            val client = OpenAiCompatibleClient(
                "mimo",
                ProviderConfig("mimo", "MiMo Code", ProviderKind.MIMOCODE, "sk-mimo-test-secret", server.url("/").toString()),
                ModelSelection("mimo", "mimo-v2.6-pro"),
            )
            val localTool = buildJsonObject { put("type", "function") }

            // 1. Main conversation with local tools -> must NOT implicitly append web_search
            client.chat(listOf(AgentMessage.User("list files")), listOf(localTool))
            // 2. Explicit isolated web_search call -> forwards MiMo web_search tool definition
            client.chat(listOf(AgentMessage.User("latest news")), listOf(mimoWebSearchToolDefinition(maxKeyword = 3, limit = 2)))

            val mainBody = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            val mainTools = mainBody["tools"]?.jsonArray.orEmpty()
            assertEquals(1, mainTools.size)
            assertEquals("function", mainTools.single().jsonObject["type"]?.jsonPrimitive?.content)
            assertEquals("auto", mainBody["tool_choice"]?.jsonPrimitive?.content)

            val searchBody = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            val searchTools = searchBody["tools"]?.jsonArray.orEmpty()
            assertEquals(1, searchTools.size)
            assertEquals("web_search", searchTools.single().jsonObject["type"]?.jsonPrimitive?.content)
            assertEquals("true", searchTools.single().jsonObject["force_search"]?.jsonPrimitive?.content)
            assertEquals("3", searchTools.single().jsonObject["max_keyword"]?.jsonPrimitive?.content)
            assertEquals("2", searchTools.single().jsonObject["limit"]?.jsonPrimitive?.content)
            assertEquals("auto", searchBody["tool_choice"]?.jsonPrimitive?.content)
        }
    }

    @Test
    fun nonMimoProvidersDoNotInjectWebSearchTool() = runBlocking {
        MockWebServer().use { server ->
            val providers = listOf(
                ProviderConfig("deepseek", "DeepSeek", ProviderKind.DEEPSEEK, "sk-ds-test", server.url("/").toString()),
                ProviderConfig("openrouter", "OpenRouter", ProviderKind.OPENROUTER, "sk-or-test", server.url("/").toString()),
                ProviderConfig("custom", "Custom", ProviderKind.OPENAI_COMPATIBLE, "sk-custom-test", server.url("/").toString()),
            )
            val localTool = buildJsonObject { put("type", "function") }

            for (provider in providers) {
                server.enqueue(
                    MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n"),
                )
                OpenAiCompatibleClient(provider.id, provider, ModelSelection(provider.id, "test-model")).use { client ->
                    client.chat(listOf(AgentMessage.User("hi")), listOf(localTool))
                }
                val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
                val tools = body["tools"]?.jsonArray.orEmpty()
                assertEquals(1, tools.size, "Unexpected extra tools for ${provider.kind}")
                assertEquals("function", tools.single().jsonObject["type"]?.jsonPrimitive?.content)
            }
        }
    }

    @Test
    fun parsesStreamingAnnotationsAndWebSearchUsage() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        """
                        data: {"choices":[{"delta":{"annotations":[{"type":"url_citation","url":"https://example.com/a","title":"Article A","site_name":"Example","publish_time":"2026-12-10"},{"type":"other","url":"https://ignored.example.com"}]}}]}

                        data: {"choices":[{"delta":{"content":"结果如下","annotations":[{"type":"url_citation","url":"https://example.com/a","summary":"补充摘要"},{"type":"url_citation","url_citation":{"url":"https://example.com/b","title":"Article B","start_index":0,"end_index":4}}]}}],"usage":{"prompt_tokens":100,"completion_tokens":20,"total_tokens":120,"web_search_usage":{"tool_usage":2,"page_usage":5}}}

                        data: [DONE]
                        """.trimIndent(),
                    ),
            )
            val client = OpenAiCompatibleClient(
                "mimo",
                ProviderConfig("mimo", "MiMo Code", ProviderKind.MIMOCODE, "sk-mimo-test-secret", server.url("/").toString()),
                ModelSelection("mimo", "mimo-v2.6-pro"),
            )

            val reply = client.chat(
                listOf(AgentMessage.User("查新闻")),
                listOf(buildJsonObject { put("type", "function") }),
            )

            assertEquals("结果如下", reply.content)
            assertEquals(2, reply.annotations.size)
            assertEquals("https://example.com/a", reply.annotations[0].url)
            assertEquals("Article A", reply.annotations[0].title)
            assertEquals("Example", reply.annotations[0].siteName)
            assertEquals("2026-12-10", reply.annotations[0].publishTime)
            assertEquals("补充摘要", reply.annotations[0].summary)
            assertEquals("https://example.com/b", reply.annotations[1].url)
            assertEquals("Article B", reply.annotations[1].title)
            assertEquals(0, reply.annotations[1].startIndex)
            assertEquals(4, reply.annotations[1].endIndex)
            assertEquals(WebSearchUsage(toolUsage = 2, pageUsage = 5), reply.webSearchUsage)
        }
    }

    @Test
    fun mimoWebSearchDisabled400MapsToActionableMessage() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(400)
                    .setBody("""{"error":{"code":"400","message":"Param Incorrect","param":"web search tool found in the request body, but webSearchEnabled is false","type":""}}"""),
            )
            val client = OpenAiCompatibleClient(
                "mimo",
                ProviderConfig("mimo", "MiMo Code", ProviderKind.MIMOCODE, "sk-mimo-test-secret", server.url("/").toString()),
                ModelSelection("mimo", "mimo-v2.6-pro"),
            )

            val error = assertFailsWith<ProviderApiException> {
                client.chat(
                    listOf(AgentMessage.User("查天气")),
                    listOf(buildJsonObject { put("type", "function") }),
                )
            }

            assertEquals(400, error.statusCode)
            assertContains(error.message.orEmpty(), "联网搜索插件未开通")
            assertContains(error.message.orEmpty(), MIMO_PLUGIN_CONSOLE_URL)
        }
    }

    @Test
    fun assistantHistoryOmitsAnnotationsAndWebSearchUsage() {
        val message = AgentMessage.Assistant(
            content = "回答内容",
            annotations = listOf(UrlCitation(url = "https://example.com", title = "示例")),
            webSearchUsage = WebSearchUsage(toolUsage = 1, pageUsage = 2),
        )

        val json = message.toOpenAiJson(includeReasoningContent = true)

        assertEquals(null, json["annotations"])
        assertEquals(null, json["web_search_usage"])
    }

    private fun testConfig(server: MockWebServer): AppConfig = AppConfig(
        providers = listOf(
            ProviderConfig(
                "deepseek",
                "DeepSeek",
                ProviderKind.DEEPSEEK,
                "sk-network-test-secret",
                server.url("/").toString(),
            ),
        ),
        defaultModel = ModelSelection("deepseek", "deepseek-test"),
    )
}
