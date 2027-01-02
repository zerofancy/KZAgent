package com.kzagent.kagent.agent

import com.kzagent.kagent.llm.AgentMessage
import com.kzagent.kagent.llm.ChatModel
import com.kzagent.kagent.llm.ImageAttachment
import com.kzagent.kagent.llm.UrlCitation
import com.kzagent.kagent.llm.WebSearchUsage
import com.kzagent.kagent.tools.DEFAULT_MAX_PARALLEL_TOOL_CALLS
import com.kzagent.kagent.tools.ToolOutputGuard
import com.kzagent.kagent.tools.ToolQuota
import com.kzagent.kagent.tools.ToolRegistry
import com.kzagent.kagent.tools.ToolResult
import com.kzagent.kagent.todo.TodoStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

class CodingAgent(
    private val model: ChatModel,
    private val tools: ToolRegistry,
    private val promptBuilder: PromptBuilder,
    private val sessionWriter: SessionWriter,
    private val quota: ToolQuota = ToolQuota(),
    private val observer: AgentObserver = NoOpAgentObserver,
    private val instructionsLoader: AgentsInstructionsLoader? = null,
    private val contextWindowSize: Int = DEFAULT_CONTEXT_WINDOW_SIZE,
    private val autoCompressionThresholdPercent: Int = DEFAULT_COMPRESSION_THRESHOLD_PERCENT,
    private val autoCompressionKeepLastN: Int = DEFAULT_COMPRESSION_KEEP_LAST_N,
    private val todoStore: TodoStore? = null,
    private val prepareTools: (suspend () -> ToolRegistry)? = null,
    private val toolNotice: () -> String? = { null },
    private val outputGuard: ToolOutputGuard = ToolOutputGuard(contextWindowSize = contextWindowSize),
    private val eventQueue: SessionEventQueue? = null,
    private val maxParallelToolCalls: Int = DEFAULT_MAX_PARALLEL_TOOL_CALLS,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private var lastKnownContextTokens = 0
    // Deduplicates scoped instructions between two successful compressions.
    // This is runtime state rather than conversation state so a compression can
    // deliberately start a fresh loading cycle even when recent copies survive.
    private val loadedScopedInstructionSources = mutableSetOf<java.nio.file.Path>()
    private val compressor = ContextCompressor(model, sessionWriter)
    private val toolExecutor = ToolCallExecutor(
        sessionWriter = sessionWriter,
        observer = observer,
        quota = quota,
        outputGuard = outputGuard,
        instructionsLoader = instructionsLoader,
        json = json,
        maxParallelToolCalls = maxParallelToolCalls,
    )

    init {
        require(contextWindowSize > 0) { "contextWindowSize must be positive." }
        require(autoCompressionThresholdPercent in 1..99) {
            "autoCompressionThresholdPercent must be between 1 and 99."
        }
        require(autoCompressionKeepLastN >= 1) { "autoCompressionKeepLastN must be positive." }
        require(maxParallelToolCalls >= 1) { "maxParallelToolCalls must be positive." }
    }

    suspend fun run(userPrompt: String): String {
        return runConversation(userPrompt).answer
    }

    suspend fun run(userPrompt: String, history: List<AgentMessage>): String {
        return runConversation(userPrompt, history).answer
    }

    suspend fun runConversation(
        userPrompt: String,
        history: List<AgentMessage> = emptyList(),
        images: List<ImageAttachment> = emptyList(),
    ): AgentRunResult = runTurnMessages(
        incomingMessages = listOf(AgentMessage.User(userPrompt, images)),
        history = history,
    )

    suspend fun runBackgroundEvents(
        events: List<SessionEvent>,
        history: List<AgentMessage> = emptyList(),
    ): AgentRunResult {
        require(events.isNotEmpty()) { "events must not be empty." }
        val eventMessages = events.map { it.toBackgroundEventMessage() }
        eventMessages.forEach { observer.onBackgroundEvent(it) }
        return runTurnMessages(
            incomingMessages = eventMessages,
            history = history,
        )
    }

    private suspend fun runTurnMessages(
        incomingMessages: List<AgentMessage>,
        history: List<AgentMessage>,
    ): AgentRunResult {
        val turnTools = prepareTools?.invoke() ?: tools
        val schemaTokens = turnTools.estimatedSchemaTokens()
        var messages = completeToolResults(history.filter { it !is AgentMessage.System }).toMutableList()
        val system = AgentMessage.System(promptBuilder.build())
        val prospectiveTokens = estimateContextTokens(
            buildList {
                add(system)
                addAll(messages)
                addAll(incomingMessages)
            },
        )
        val usageBeforeRun = maxOf(lastKnownContextTokens, prospectiveTokens + schemaTokens)
        if (
            isAboveAutoCompressionThreshold(usageBeforeRun) &&
            compressionSplitIndex(messages, autoCompressionKeepLastN) != null
        ) {
            observer.onContextCompressionStarted(
                usagePercent = contextUsagePercent(usageBeforeRun, contextWindowSize),
            )
            messages = compressHistory(messages, autoCompressionKeepLastN).toMutableList()
            observer.onContextCompressionCompleted(
                estimatedTokens = estimateContextTokens(
                    buildList {
                        add(system)
                        addAll(messages)
                        addAll(incomingMessages)
                    },
                ),
            )
        }
        if (history.isEmpty()) {
            sessionWriter.append(system)
        }
        for (incoming in incomingMessages) {
            messages += incoming
            sessionWriter.append(incoming)
        }
        var contextTokens = 0
        val turnCitations = linkedMapOf<String, UrlCitation>()
        var turnWebSearchUsage: WebSearchUsage? = null
        val answer = try {
            runInternal(
                system = system,
                messages = messages,
                tools = turnTools,
                runtimeNotice = toolNotice(),
                onTokens = { contextTokens = it },
                onWebSearchMetadata = { annotations, usage ->
                    annotations.forEach { citation ->
                        val existing = turnCitations[citation.url]
                        turnCitations[citation.url] = existing?.mergeWith(citation) ?: citation
                    }
                    if (usage != null && usage.hasUsage) {
                        turnWebSearchUsage = turnWebSearchUsage?.plus(usage) ?: usage
                    }
                },
            )
        } finally {
            // A stop, failure or quota exit must not leave an Assistant without all its results.
            val repaired = completeToolResults(messages)
            val missing = repaired.filterIsInstance<AgentMessage.Tool>().filter { it !in messages }
            if (missing.isNotEmpty()) withContext(NonCancellable) {
                missing.forEach {
                    sessionWriter.append(it)
                    observer.onToolResult(it.name, ToolResult.error(it.content))
                }
            }
            messages = repaired.toMutableList()
        }
        lastKnownContextTokens = contextTokens
        return AgentRunResult(
            answer = answer,
            history = messages.toList(),
            totalTokens = contextTokens,
            quotaConsumed = quota.totalConsumed,
            annotations = turnCitations.values.toList(),
            webSearchUsage = turnWebSearchUsage,
        )
    }

    private suspend fun runInternal(
        system: AgentMessage.System,
        messages: MutableList<AgentMessage>,
        tools: ToolRegistry,
        runtimeNotice: String?,
        onTokens: (Int) -> Unit = {},
        onWebSearchMetadata: (List<UrlCitation>, WebSearchUsage?) -> Unit = { _, _ -> },
    ): String {
        var contextTokens = 0
        var loopCount = 0
        var pendingQuotaExtensionNotice: String? = null
        while (true) {
            loopCount++
            observer.onModelRequest(loopCount)

            val todoReminderInjected = todoStore?.shouldInjectReminder() == true
            fun buildRequestMessages(): List<AgentMessage> = buildModelContextMessages(
                system = system,
                messages = messages,
                quotaWarning = buildQuotaWarning(hasWebSearch = tools.get("web_search") != null).takeIf { quota.isLow },
                quotaExtensionNotice = pendingQuotaExtensionNotice,
                todoReminder = buildTodoReminder().takeIf { todoReminderInjected },
                runtimeNotice = runtimeNotice,
            )
            var contextMessages = buildRequestMessages()
            // A single user turn can grow without bound through tool rounds. Compress between
            // requests too, not only before the turn starts, so context never runs past the window.
            // The first request is already covered by the pre-run compression check.
            if (loopCount > 1) {
                val usage = maxOf(
                    contextTokens,
                    estimateContextTokens(contextMessages) + tools.estimatedSchemaTokens(),
                )
                if (
                    isAboveAutoCompressionThreshold(usage) &&
                    compressionSplitIndex(messages, autoCompressionKeepLastN) != null
                ) {
                    observer.onContextCompressionStarted(
                        usagePercent = contextUsagePercent(usage, contextWindowSize),
                    )
                    // Replace in place: runTurnMessages owns this list for history/pairing repair.
                    val compressed = compressHistory(messages, autoCompressionKeepLastN)
                    messages.clear()
                    messages.addAll(compressed)
                    contextTokens = estimateContextTokens(
                        buildList {
                            add(system)
                            addAll(messages)
                        },
                    )
                    onTokens(contextTokens)
                    observer.onContextCompressionCompleted(estimatedTokens = contextTokens)
                    contextMessages = buildRequestMessages()
                }
            }

            val reply = model.chatWithStreaming(contextMessages, tools.toolSchemas(), observer)
            pendingQuotaExtensionNotice = null
            val todoToolCalled = reply.toolCalls.any { it.name == "todo_read" || it.name == "todo_write" }
            todoStore?.recordAssistantTurn(
                todoToolCalled = todoToolCalled,
                reminderInjected = todoReminderInjected,
            )
            val assistant = AgentMessage.Assistant(
                content = reply.content,
                toolCalls = reply.toolCalls.map { call ->
                    call.copy(argumentsJson = tools.get(call.name)?.sanitizeArguments?.invoke(call.argumentsJson) ?: call.argumentsJson)
                },
                reasoningContent = reply.reasoningContent,
                annotations = reply.annotations,
                webSearchUsage = reply.webSearchUsage?.takeIf { it.hasUsage },
            )
            onWebSearchMetadata(assistant.annotations, assistant.webSearchUsage)
            val reportedTotalTokens = reply.totalTokens?.takeIf { it > 0 }
            val reportedPromptTokens = reply.promptTokens?.takeIf { it > 0 }
            val replyContextTokens = when {
                reportedTotalTokens != null -> reportedTotalTokens
                reportedPromptTokens != null ->
                    reportedPromptTokens + estimateContextTokens(listOf(assistant))
                else -> estimateContextTokens(contextMessages + assistant) + tools.estimatedSchemaTokens()
            }
            contextTokens = maxOf(contextTokens, replyContextTokens)
            onTokens(contextTokens)
            messages += assistant
            sessionWriter.append(assistant, tokens = contextTokens)

            reply.content?.takeIf { it.isNotBlank() }?.let {
                observer.onAssistantMessage(it, assistant.annotations, assistant.webSearchUsage)
            }

            if (reply.toolCalls.isEmpty()) {
                todoStore?.clearIfAllCompleted()
                return reply.content.orEmpty().ifBlank { "(model returned an empty final response)" }
            }

            val outcome = toolExecutor.execute(
                calls = reply.toolCalls,
                assistantContent = reply.content,
                tools = tools,
                messages = messages,
                loadedScopedInstructionSources = loadedScopedInstructionSources,
            )
            if (outcome.quotaExtended) {
                pendingQuotaExtensionNotice =
                    "配额已自动扩容至 ${quota.remaining} 积分（第 ${quota.extensionsUsed} 次扩容），请继续工作。"
            }
            for (instruction in outcome.instructions) {
                val instructionMessage = AgentMessage.ScopedInstruction(
                    sourcePath = instruction.sourcePath,
                    scopePath = instruction.scopePath,
                    content = instruction.content,
                )
                messages += instructionMessage
                sessionWriter.append(instructionMessage)
            }
            if (outcome.stopAnswer != null) return outcome.stopAnswer

            // 安全边界：所有工具结果配对写完后、下一次 model.chat 之前，将队列中到达的异步事件注入上下文。
            val queuedEvents = eventQueue?.drainAll().orEmpty()
            for (event in queuedEvents) {
                val eventMessage = event.toBackgroundEventMessage()
                messages += eventMessage
                sessionWriter.append(eventMessage)
                observer.onBackgroundEvent(eventMessage)
            }
        }
    }

    /**
     * Compress conversation history by asking the LLM to summarise older messages
     * while preserving the most recent [keepLastN] messages for immediate context.
     */
    suspend fun compressHistory(
        history: List<AgentMessage>,
        keepLastN: Int = 6,
    ): List<AgentMessage> {
        require(keepLastN >= 1) { "keepLastN must be positive." }
        val outcome = compressor.compress(history, keepLastN) ?: return history
        lastKnownContextTokens = outcome.estimatedTokens
        // A successful compression starts a new loading epoch by design. Scoped
        // instructions may therefore be loaded again on the next matching read.
        loadedScopedInstructionSources.clear()
        return outcome.history
    }

    private fun isAboveAutoCompressionThreshold(tokens: Int): Boolean =
        tokens.toLong() * 100 >
            contextWindowSize.toLong() * autoCompressionThresholdPercent

    companion object {
        private const val DEFAULT_CONTEXT_WINDOW_SIZE = 1_000_000
        private const val DEFAULT_COMPRESSION_THRESHOLD_PERCENT = 80
        private const val DEFAULT_COMPRESSION_KEEP_LAST_N = 6
    }

    /** Generate a concise session title from a user message or summary. */
    suspend fun generateTitle(sourceText: String): String {
        val messages = listOf(
            AgentMessage.System(
                "You are a helpful assistant that creates concise session titles. " +
                    "Given a user query or conversation summary, produce a short title (under 20 characters if possible, max 30) " +
                    "that captures the main topic. Reply with ONLY the title, no quotes, no punctuation, no extra text."
            ),
            AgentMessage.User("Please create a short title for: ${sourceText.take(800)}"),
        )
        val reply = model.chatStreaming(messages, emptyList()) { }
        val generated = reply.content.orEmpty()
            .lineSequence()
            .firstOrNull()
            .orEmpty()
            .trim()
            .trim('"', '\'', '“', '”')
            .trim()
        return generated.take(30).ifBlank {
            sourceText.lineSequence().firstOrNull().orEmpty().trim().take(30)
        }
    }
}
