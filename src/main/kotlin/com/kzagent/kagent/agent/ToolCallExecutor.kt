package com.kzagent.kagent.agent

import com.kzagent.kagent.llm.ModelToolCall
import com.kzagent.kagent.tools.ToolOutputGuard
import com.kzagent.kagent.tools.ToolQuota
import com.kzagent.kagent.tools.ToolRegistry
import com.kzagent.kagent.tools.ToolResult
import com.kzagent.kagent.tools.DEFAULT_MAX_PARALLEL_TOOL_CALLS
import com.kzagent.kagent.llm.AgentMessage
import java.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Executes the tool calls of one assistant response.
 *
 * Consecutive calls to tools marked [com.kzagent.kagent.tools.ToolDefinition.parallelizable] (read-only
 * tools without side effects) run through a bounded rolling pool (at most [maxParallelToolCalls] in
 * flight); everything else stays strictly ordered. Assistant -> tool message pairing is preserved:
 * results are appended in the order the model requested them even when parallel calls complete out
 * of order. Quota checks stay sequential so extension notices keep their existing one-shot semantics.
 */
internal class ToolCallExecutor(
    private val sessionWriter: SessionWriter,
    private val observer: AgentObserver,
    private val quota: ToolQuota,
    private val outputGuard: ToolOutputGuard,
    private val instructionsLoader: AgentsInstructionsLoader?,
    private val json: Json,
    private val maxParallelToolCalls: Int = DEFAULT_MAX_PARALLEL_TOOL_CALLS,
) {
    data class Outcome(
        val instructions: List<LoadedAgentsInstruction> = emptyList(),
        val quotaExtended: Boolean = false,
        /** Non-null when the turn must stop because the tool quota is exhausted. */
        val stopAnswer: String? = null,
    )

    private class Entry(
        val call: ModelToolCall,
        val tool: com.kzagent.kagent.tools.ToolDefinition?,
        val args: JsonObject?,
        val cost: Int,
        val error: String?,
    )

    private class Planned(val entry: Entry) {
        var result: ToolResult? = null
    }

    private data class RunOutcome(
        val quotaExtended: Boolean = false,
        val stopAnswer: String? = null,
    )

    suspend fun execute(
        calls: List<ModelToolCall>,
        assistantContent: String?,
        tools: ToolRegistry,
        messages: MutableList<AgentMessage>,
        loadedScopedInstructionSources: MutableSet<Path>,
    ): Outcome {
        val instructions = mutableListOf<LoadedAgentsInstruction>()
        var quotaExtended = false
        var stopAnswer: String? = null
        var index = 0
        while (index < calls.size && stopAnswer == null) {
            val start = index
            val parallelRun = tools.get(calls[start].name)?.parallelizable == true
            var end = start + 1
            if (parallelRun) {
                while (end < calls.size && tools.get(calls[end].name)?.parallelizable == true) end++
            }
            val entries = (start until end).map { position ->
                val call = calls[position]
                prepareEntry(call, tools.get(call.name))
            }
            val run = processRun(
                entries = entries,
                parallel = parallelRun && entries.size > 1 && maxParallelToolCalls > 1,
                assistantContent = assistantContent,
                messages = messages,
                instructions = instructions,
                loadedScopedInstructionSources = loadedScopedInstructionSources,
            )
            quotaExtended = quotaExtended || run.quotaExtended
            stopAnswer = run.stopAnswer
            index = end
        }
        return Outcome(instructions, quotaExtended, stopAnswer)
    }

    /** Parses arguments and costs without touching quota or the transcript. */
    private fun prepareEntry(
        call: ModelToolCall,
        tool: com.kzagent.kagent.tools.ToolDefinition?,
    ): Entry {
        if (tool == null) {
            return Entry(call, null, null, 0, "Unknown tool: ${call.name}")
        }
        val args = try {
            json.parseToJsonElement(call.argumentsJson) as? JsonObject
                ?: throw IllegalArgumentException("Tool arguments must be a JSON object.")
        } catch (error: Exception) {
            return Entry(call, tool, null, 0, error.message ?: error.toString())
        }
        val cost = try {
            tool.costForArguments(args).also { require(it >= 0) { "Tool cost must not be negative." } }
        } catch (error: Exception) {
            return Entry(call, tool, args, 0, error.message ?: error.toString())
        }
        return Entry(call, tool, args, cost, null)
    }

    private suspend fun processRun(
        entries: List<Entry>,
        parallel: Boolean,
        assistantContent: String?,
        messages: MutableList<AgentMessage>,
        instructions: MutableList<LoadedAgentsInstruction>,
        loadedScopedInstructionSources: MutableSet<Path>,
    ): RunOutcome {
        val planned = mutableListOf<Planned>()
        var quotaExtended = false
        var stopAnswer: String? = null

        for (entry in entries) {
            if (entry.error != null) {
                planned += Planned(entry).also { it.result = ToolResult.error(entry.error) }
                continue
            }
            val cost = entry.cost
            if (!quota.canAfford(cost)) {
                if (quota.isLow && quota.extend()) {
                    quotaExtended = true
                }
                if (!quota.canAfford(cost)) {
                    val errorMsg = "配额不足：${entry.call.name} 需要 $cost 积分，剩余 ${quota.remaining} 积分。任务终止。"
                    planned += Planned(entry).also { it.result = ToolResult.error(errorMsg) }
                    stopAnswer = assistantContent.orEmpty().ifBlank { "Stopped: quota exhausted." }
                    break
                }
            }
            quota.deduct(cost)
            planned += Planned(entry)
        }

        for (plan in planned) {
            observer.onToolCallStarted(
                plan.entry.call.name,
                plan.entry.tool?.sanitizeArguments?.invoke(plan.entry.call.argumentsJson)
                    ?: plan.entry.call.argumentsJson,
            )
        }

        val executable = planned.filter { it.result == null }
        if (parallel && executable.size > 1) {
            // Bounded rolling pool: a new call starts as soon as a slot frees up.
            val permits = Semaphore(maxParallelToolCalls)
            val results = coroutineScope {
                executable.map { plan ->
                    async { permits.withPermit { executeEntry(plan.entry) } }
                }.awaitAll()
            }
            executable.forEachIndexed { position, plan -> plan.result = results[position] }
        } else {
            for (plan in executable) {
                plan.result = executeEntry(plan.entry)
            }
        }

        for (plan in planned) {
            val entry = plan.entry
            var result = requireNotNull(plan.result)
            if (!result.isError && result.readPaths.isNotEmpty() && instructionsLoader != null) {
                result = loadInstructionsFor(result, instructions, loadedScopedInstructionSources)
            }
            val guarded = outputGuard.guard(
                toolName = entry.call.name,
                result = result,
                existingOutputId = result.outputRefId,
            )
            observer.onToolResult(entry.call.name, guarded)
            val toolMessage = AgentMessage.Tool(
                toolCallId = entry.call.id,
                name = entry.call.name,
                content = guarded.content,
                isError = guarded.isError,
            )
            messages += toolMessage
            sessionWriter.append(toolMessage)
        }

        return RunOutcome(quotaExtended = quotaExtended, stopAnswer = stopAnswer)
    }

    private suspend fun executeEntry(entry: Entry): ToolResult {
        val tool = entry.tool ?: return ToolResult.error(entry.error ?: "Unknown tool: ${entry.call.name}")
        val args = entry.args ?: return ToolResult.error(entry.error ?: "Invalid tool arguments.")
        return try {
            tool.handler(args)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            ToolResult.error(error.message ?: error.toString())
        }
    }

    /**
     * Loads directory-scoped AGENTS.md guidance discovered by a successful file read. Earlier
     * reads in the same response count as already loaded, matching the sequential behavior.
     */
    private suspend fun loadInstructionsFor(
        result: ToolResult,
        instructions: MutableList<LoadedAgentsInstruction>,
        loadedScopedInstructionSources: MutableSet<Path>,
    ): ToolResult {
        val loader = instructionsLoader ?: return result
        return try {
            val discovered = mutableListOf<LoadedAgentsInstruction>()
            for (readPath in result.readPaths) {
                val excluded = buildSet {
                    addAll(loadedScopedInstructionSources)
                    addAll(instructions.map { it.source })
                    addAll(discovered.map { it.source })
                }
                discovered += withContext(Dispatchers.IO) {
                    loader.loadForRead(readPath, excluded)
                }
            }
            instructions += discovered
            loadedScopedInstructionSources += discovered.map { it.source }
            result
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            ToolResult.error(
                "File read completed, but applicable AGENTS.md instructions could not be loaded: " +
                    (error.message ?: error.toString()),
            )
        }
    }
}
