package com.kzagent.kagent.agent

import com.kzagent.kagent.llm.AgentMessage

fun estimateContextTokens(messages: List<AgentMessage>): Int =
    messages.sumOf { message ->
        val characters = when (message) {
            is AgentMessage.System -> message.content.length
            is AgentMessage.Summary -> message.content.length
            is AgentMessage.ScopedInstruction ->
                message.sourcePath.length + message.scopePath.length + message.content.length
            is AgentMessage.User -> message.content.length
            is AgentMessage.BackgroundEvent ->
                message.source.length + message.title.length + message.content.length
            // annotations and webSearchUsage are excluded because they are never sent back to the model API.
            is AgentMessage.Assistant -> message.content.orEmpty().length +
                message.toolCalls.sumOf { it.name.length + it.argumentsJson.length } +
                message.reasoningContent.orEmpty().length
            is AgentMessage.Tool -> message.name.length + message.content.length
        }
        val imageTokens = if (message is AgentMessage.User) message.images.size * IMAGE_ESTIMATED_TOKENS else 0
        // Conservative language-agnostic approximation plus per-message framing.
        (characters + 2) / 3 + 8 + imageTokens
    }

private const val IMAGE_ESTIMATED_TOKENS = 1024

internal fun contextUsagePercent(tokens: Int, contextWindowSize: Int): Int {
    require(contextWindowSize > 0) { "contextWindowSize must be positive." }
    return ((tokens.coerceAtLeast(0).toLong() * 100) / contextWindowSize)
        .coerceAtMost(Int.MAX_VALUE.toLong())
        .toInt()
}

internal fun buildQuotaWarning(hasWebSearch: Boolean = false): String = buildString {
    appendLine("=== 配额提醒 ===")
    appendLine("工具调用消耗积分，不同操作成本不同：")
    appendLine("- 读操作（list_files, read_file, search_text, inspect）: 1 积分")
    appendLine("- 终止后台命令（kill）: 1 积分")
    appendLine("- 写操作（apply_patch）: 2 积分")
    appendLine("- 终端操作（run_command）: 5 积分")
    appendLine("- 静态网页获取（fetch_web_page）: 5 积分")
    if (hasWebSearch) {
        appendLine("- 联网搜索（web_search）: 5 积分")
    }
    appendLine("- Todo 规划（todo_read, todo_write）: 0 积分")
    appendLine()
    append("剩余积分较少，请评估任务进度：")
    append("如果接近完成请尽快收尾；如果还需要多次操作请继续，系统将自动扩容。")
}

internal fun buildTodoReminder(): String =
    """
    === TODO REMINDER ===
    This session still has unfinished Todo items, and several assistant turns have passed without using the Todo tools.
    Before making more non-Todo tool calls, review the known Todo state and use todo_write to mark every stage that has genuinely finished.
    Do not rewrite an already-pending item merely to signal work in progress. Call todo_read first only if the current state is uncertain.
    """.trimIndent()

/**
 * Dynamic runtime notices belong to the current user turn, not the durable
 * conversation prefix. Keeping them immediately before the latest user message
 * preserves cache reuse for the base system prompt and all prior turns while
 * also avoiding insertion inside an assistant tool-call/result sequence.
 */
internal fun buildModelContextMessages(
    system: AgentMessage.System,
    messages: List<AgentMessage>,
    quotaWarning: String? = null,
    quotaExtensionNotice: String? = null,
    todoReminder: String? = null,
    runtimeNotice: String? = null,
): List<AgentMessage> {
    val notices = buildList {
        quotaWarning?.let { add(AgentMessage.System(it)) }
        quotaExtensionNotice?.let { add(AgentMessage.System(it)) }
        todoReminder?.let { add(AgentMessage.System(it)) }
        runtimeNotice?.let { add(AgentMessage.System(it)) }
    }
    if (notices.isEmpty()) return listOf(system) + messages

    val currentUserIndex = messages.indexOfLast { it is AgentMessage.User || it is AgentMessage.BackgroundEvent }
    if (currentUserIndex < 0) {
        return buildList {
            add(system)
            addAll(messages)
            addAll(notices)
        }
    }
    return buildList {
        add(system)
        addAll(messages.subList(0, currentUserIndex))
        addAll(notices)
        addAll(messages.subList(currentUserIndex, messages.size))
    }
}
