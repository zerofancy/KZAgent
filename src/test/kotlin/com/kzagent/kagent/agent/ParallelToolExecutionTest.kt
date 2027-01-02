package com.kzagent.kagent.agent

import com.kzagent.kagent.llm.AgentMessage
import com.kzagent.kagent.llm.AssistantReply
import com.kzagent.kagent.llm.ChatModel
import com.kzagent.kagent.llm.ModelToolCall
import com.kzagent.kagent.tools.AlwaysApprovePolicy
import com.kzagent.kagent.tools.ApprovalDecision
import com.kzagent.kagent.tools.ApprovalMode
import com.kzagent.kagent.tools.ApprovalPolicy
import com.kzagent.kagent.tools.ApprovalRequest
import com.kzagent.kagent.tools.ApprovalResult
import com.kzagent.kagent.tools.ApprovalSource
import com.kzagent.kagent.tools.LocalTools
import com.kzagent.kagent.tools.ModeApprovalPolicy
import com.kzagent.kagent.tools.PathGuard
import com.kzagent.kagent.tools.RiskAssessment
import com.kzagent.kagent.tools.ToolDefinition
import com.kzagent.kagent.tools.ToolRegistry
import com.kzagent.kagent.tools.ToolResult
import com.kzagent.kagent.tools.objectSchema
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Consecutive read-only tool calls run concurrently; ordered/side-effecting tools and transcript
 * ordering must remain strictly sequential.
 */
class ParallelToolExecutionTest {
    private fun readTool(
        name: String,
        parallelizable: Boolean = true,
        body: suspend () -> ToolResult,
    ): ToolDefinition = ToolDefinition(
        name = name,
        description = name,
        parameters = objectSchema(emptyMap(), emptyList()),
        requiresApproval = false,
        cost = 0,
        parallelizable = parallelizable,
    ) { body() }

    private class ScriptedModel(
        private val turns: List<List<ModelToolCall>>,
    ) : ChatModel {
        var finalMessages: List<AgentMessage> = emptyList()
        private var index = 0

        override suspend fun chat(messages: List<AgentMessage>, tools: List<JsonObject>): AssistantReply {
            val calls = turns.getOrNull(index++)
            return if (calls == null) {
                finalMessages = messages
                AssistantReply(content = "done")
            } else {
                AssistantReply(content = null, toolCalls = calls)
            }
        }
    }

    @Test
    fun consecutiveReadOnlyToolsRunConcurrentlyAndKeepResultOrder() = runBlocking {
        val dir = Files.createTempDirectory("kagent-parallel-tools")
        val started = AtomicInteger(0)
        val bothStarted = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val tools = ToolRegistry(
            listOf(
                readTool("read_a") {
                    if (started.incrementAndGet() == 2) bothStarted.complete(Unit)
                    bothStarted.await()
                    gate.complete(Unit)
                    ToolResult.ok("result-read_a")
                },
                readTool("read_b") {
                    if (started.incrementAndGet() == 2) bothStarted.complete(Unit)
                    gate.await()
                    ToolResult.ok("result-read_b")
                },
            ),
        )
        val model = ScriptedModel(
            listOf(
                listOf(
                    ModelToolCall("call-a", "read_a", "{}"),
                    ModelToolCall("call-b", "read_b", "{}"),
                ),
            ),
        )
        val agent = CodingAgent(
            model = model,
            tools = tools,
            promptBuilder = PromptBuilder(dir),
            sessionWriter = SessionWriter(dir.resolve("session.jsonl")),
        )

        // Serial execution would deadlock on bothStarted/gate and hit the timeout instead.
        val result = withTimeout(5_000) { agent.runConversation("read both") }

        assertEquals("done", result.answer)
        assertEquals(2, started.get())
        val toolResults = model.finalMessages.filterIsInstance<AgentMessage.Tool>()
        assertEquals(listOf("call-a", "call-b"), toolResults.map { it.toolCallId })
        assertEquals(listOf("result-read_a", "result-read_b"), toolResults.map { it.content })
    }

    @Test
    fun writeToolsStayOrderedBetweenReadOnlyRuns() = runBlocking {
        val dir = Files.createTempDirectory("kagent-tool-order")
        val executed = mutableListOf<String>()
        val tools = ToolRegistry(
            listOf(
                readTool("read_a") { executed += "read_a"; ToolResult.ok("result-read_a") },
                readTool("write_tool", parallelizable = false) { executed += "write_tool"; ToolResult.ok("result-write") },
                readTool("read_b") { executed += "read_b"; ToolResult.ok("result-read_b") },
            ),
        )
        val model = ScriptedModel(
            listOf(
                listOf(
                    ModelToolCall("call-a", "read_a", "{}"),
                    ModelToolCall("call-w", "write_tool", "{}"),
                    ModelToolCall("call-b", "read_b", "{}"),
                ),
            ),
        )
        val agent = CodingAgent(
            model = model,
            tools = tools,
            promptBuilder = PromptBuilder(dir),
            sessionWriter = SessionWriter(dir.resolve("session.jsonl")),
        )

        val result = agent.runConversation("mixed batch")

        assertEquals("done", result.answer)
        assertEquals(listOf("read_a", "write_tool", "read_b"), executed)
        val toolResults = model.finalMessages.filterIsInstance<AgentMessage.Tool>()
        assertEquals(listOf("call-a", "call-w", "call-b"), toolResults.map { it.toolCallId })
        assertEquals(
            listOf("result-read_a", "result-write", "result-read_b"),
            toolResults.map { it.content },
        )
    }

    @Test
    fun parallelCallsAreBoundedByMaxParallelToolCalls() = runBlocking {
        val dir = Files.createTempDirectory("kagent-parallel-bound")
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val names = (1..5).map { "read_$it" }
        val tools = ToolRegistry(
            names.map { name ->
                readTool(name) {
                    val current = active.incrementAndGet()
                    maxActive.updateAndGet { observed -> maxOf(observed, current) }
                    delay(20)
                    active.decrementAndGet()
                    ToolResult.ok("result-$name")
                }
            },
        )
        val model = ScriptedModel(
            listOf(names.mapIndexed { index, name -> ModelToolCall("call-$index", name, "{}") }),
        )
        val agent = CodingAgent(
            model = model,
            tools = tools,
            promptBuilder = PromptBuilder(dir),
            sessionWriter = SessionWriter(dir.resolve("session.jsonl")),
            maxParallelToolCalls = 2,
        )

        val result = agent.runConversation("bounded")

        assertEquals("done", result.answer)
        assertEquals(2, maxActive.get())
        val toolResults = model.finalMessages.filterIsInstance<AgentMessage.Tool>()
        assertEquals(names.indices.map { "call-$it" }, toolResults.map { it.toolCallId })
        assertEquals(names.map { "result-$it" }, toolResults.map { it.content })
    }

    @Test
    fun maxParallelToolCallsOneRunsReadOnlyCallsSerially() = runBlocking {
        val dir = Files.createTempDirectory("kagent-parallel-serial")
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val executed = mutableListOf<String>()
        val tools = ToolRegistry(
            listOf("read_a", "read_b", "read_c").map { name ->
                readTool(name) {
                    val current = active.incrementAndGet()
                    maxActive.updateAndGet { observed -> maxOf(observed, current) }
                    delay(10)
                    active.decrementAndGet()
                    executed += name
                    ToolResult.ok("result-$name")
                }
            },
        )
        val model = ScriptedModel(
            listOf(
                listOf("read_a", "read_b", "read_c").mapIndexed { index, name ->
                    ModelToolCall("call-$index", name, "{}")
                },
            ),
        )
        val agent = CodingAgent(
            model = model,
            tools = tools,
            promptBuilder = PromptBuilder(dir),
            sessionWriter = SessionWriter(dir.resolve("session.jsonl")),
            maxParallelToolCalls = 1,
        )

        val result = agent.runConversation("serial")

        assertEquals("done", result.answer)
        assertEquals(1, maxActive.get())
        assertEquals(listOf("read_a", "read_b", "read_c"), executed)
    }

    @Test
    fun registryMarksOnlyReadOnlyToolsAsParallelizable() {
        val dir = Files.createTempDirectory("kagent-parallel-flags")
        val registry = LocalTools(PathGuard(dir), AlwaysApprovePolicy).registry()

        assertTrue(registry.get("read_file")?.parallelizable == true)
        assertTrue(registry.get("list_files")?.parallelizable == true)
        assertTrue(registry.get("search_text")?.parallelizable == true)
        assertTrue(registry.get("inspect")?.parallelizable == true)
        assertFalse(registry.get("apply_patch")?.parallelizable == true)
        assertFalse(registry.get("run_command")?.parallelizable == true)
        assertFalse(registry.get("kill")?.parallelizable == true)
    }

    @Test
    fun humanApprovalPromptsAreSerializedForConcurrentToolCalls() = runBlocking {
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val human = ApprovalPolicy {
            val current = active.incrementAndGet()
            maxActive.updateAndGet { observed -> maxOf(observed, current) }
            delay(50)
            active.decrementAndGet()
            ApprovalResult(ApprovalDecision.ALLOW, ApprovalSource.HUMAN, "approved")
        }
        val policy = ModeApprovalPolicy(mode = ApprovalMode.MANUAL, humanPolicy = human)
        val workspace = Files.createTempDirectory("kagent-serial-approval")
        val requests = listOf("a.txt", "b.txt").map { name ->
            ApprovalRequest.ExternalFileRead(
                path = workspace.resolve(name),
                startLine = 1,
                maxLines = 10,
                outsideWorkspace = true,
                sensitive = false,
                workspace = workspace,
                risk = RiskAssessment.NONE,
            )
        }

        coroutineScope {
            requests.map { request -> async { policy.approve(request) } }.awaitAll()
        }

        assertEquals(1, maxActive.get())
    }
}
