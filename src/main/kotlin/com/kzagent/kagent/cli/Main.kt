package com.kzagent.kagent.cli

import com.kzagent.kagent.AgentRuntime
import com.kzagent.kagent.AgentRuntimeFactory
import com.kzagent.kagent.agent.AgentRunResult
import com.kzagent.kagent.agent.SessionReader
import com.kzagent.kagent.config.AppDataDir
import com.kzagent.kagent.config.SecretRedactor
import com.kzagent.kagent.config.FileKitPaths
import com.kzagent.kagent.llm.AgentMessage
import com.kzagent.kagent.tools.TerminalApprovalPolicy
import com.kzagent.kagent.tools.UserQuestion
import com.kzagent.kagent.tools.UserQuestionAnswer
import com.kzagent.kagent.tools.UserQuestionPrompter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration

private const val CLI_MAX_CONSECUTIVE_AUTO_WAKEUPS = 5

fun main(args: Array<String>) {
    FileKitPaths.initialize()
    kotlin.system.exitProcess(runCli(args))
}

fun runCli(args: Array<String>): Int = runBlocking {
    val effectiveArgs = args.ifEmpty { arrayOf("chat") }
    val command = effectiveArgs[0]
    val workspace = Path.of("").toAbsolutePath().normalize()

    try {
        when (command) {
            "mcp" -> runMcpCommand(effectiveArgs.drop(1), workspace)
            "ask" -> {
                val prompt = effectiveArgs.drop(1).joinToString(" ")
                if (prompt.isBlank()) {
                    printUsage()
                    return@runBlocking 0
                }
                ensureCliConfiguration()
                AgentRuntimeFactory.create(workspace, TerminalApprovalPolicy, TerminalUserQuestionPrompter).use { runtime ->
                    var result = runtime.agent.runConversation(prompt)
                    println(formatCliAnswer(result))
                    var wakeups = 0
                    while (wakeups < CLI_MAX_CONSECUTIVE_AUTO_WAKEUPS) {
                        val events = runtime.eventQueue.drainAll()
                        if (events.isNotEmpty()) {
                            wakeups++
                            println()
                            println("[后台事件] ${events.joinToString("；") { it.title }}")
                            result = runtime.agent.runBackgroundEvents(events, result.history)
                            println()
                            println(formatCliAnswer(result))
                            continue
                        }
                        if (runtime.commandTaskManager?.hasRunningNonDaemonTasks() == true) {
                            // 等待非 daemon 后台命令结束，避免 ask 模式提前强杀未完成的命令。
                            delay(100)
                            continue
                        }
                        break
                    }
                    if (runtime.commandTaskManager?.hasRunningTasks() == true) {
                        println()
                        println("正在清理后台命令并退出...")
                    }
                }
            }
            "chat" -> {
                ensureCliConfiguration()
                AgentRuntimeFactory.create(workspace, TerminalApprovalPolicy, TerminalUserQuestionPrompter).use { runtime ->
                    val initialPrompt = effectiveArgs.drop(1).joinToString(" ").takeIf { it.isNotBlank() }
                    interactiveChat(workspace, runtime, initialPrompt)
                }
            }
            else -> printUsage()
        }
        0
    } catch (e: Exception) {
        System.err.println("Error: ${SecretRedactor.redact(e.message ?: e.toString())}")
        1
    }
}

internal object TerminalUserQuestionPrompter : UserQuestionPrompter {
    private val timeout = Duration.ofMinutes(5)
    override suspend fun ask(questions: List<UserQuestion>): List<UserQuestionAnswer> = questions.mapIndexed { index, question ->
        println()
        println("问题 ${index + 1}/${questions.size}: ${question.question}")
        question.options.forEachIndexed { optionIndex, option ->
            println("${optionIndex + 1}. ${option.label} — ${option.description}")
        }
        print("输入选项编号或自由答案（直接回车跳过，5 分钟超时）：")
        val input = withTimeoutOrNull(timeout.toMillis()) {
            withContext(Dispatchers.IO) { readlnOrNull() }
        }?.trim()
        val answer = input?.takeIf { it.isNotEmpty() }?.let { value ->
            value.toIntOrNull()?.let { number -> question.options.getOrNull(number - 1)?.label } ?: value
        }
        UserQuestionAnswer(answer)
    }
}

/**
 * Interactive multi-turn chat loop.
 *
 * - If [initialPrompt] is provided, starts with that question.
 * - Otherwise tries to load the latest session history so the user can continue where they left off.
 * - After each answer, prompts the user for the next question.
 * - Type empty input or "exit" / "quit" to finish.
 */
private suspend fun interactiveChat(
    workspace: java.nio.file.Path,
    runtime: AgentRuntime,
    initialPrompt: String?,
) {
    val sessionsDir = AppDataDir.ensureSessionsDir(workspace)
    val reader = SessionReader(sessionsDir)
    val resumedHistory: List<AgentMessage> = if (initialPrompt == null) {
        reader.loadLatestHistory().orEmpty()
    } else {
        emptyList()
    }
    var history: List<AgentMessage> = resumedHistory

    if (resumedHistory.isNotEmpty()) {
        val lastAssistantMsg = resumedHistory.lastOrNull { it is AgentMessage.Assistant }
        val lastContent = (lastAssistantMsg as? AgentMessage.Assistant)?.content
        println("Resuming previous session with ${resumedHistory.size} existing messages.")
        if (lastContent != null) {
            println("Last assistant reply: ${lastContent.take(200)}${if (lastContent.length > 200) "..." else ""}")
        }
    }

    var turn = 0
    while (true) {
        var wakeups = 0
        while (wakeups < CLI_MAX_CONSECUTIVE_AUTO_WAKEUPS) {
            val events = runtime.eventQueue.drainAll()
            if (events.isEmpty()) break
            wakeups++
            println()
            println("[后台事件] ${events.joinToString("；") { it.title }}")
            val bgResult = runtime.agent.runBackgroundEvents(events, history)
            history = bgResult.history
            println()
            println("Assistant:")
            println(formatCliAnswer(bgResult))
        }

        val prompt: String
        if (turn == 0 && initialPrompt != null) {
            prompt = initialPrompt
            println("You: $prompt")
        } else {
            val runningCount = runtime.commandTaskManager?.listTasks()?.count { it.isRunning } ?: 0
            println()
            if (runningCount > 0) {
                println("（当前有 $runningCount 个后台命令运行中）")
            }
            print("You (empty to exit): ")
            val input = readlnOrNull()?.trim().orEmpty()
            if (input.isEmpty() || input == "exit" || input == "quit") {
                if (runtime.commandTaskManager?.hasRunningTasks() == true) {
                    println("正在清理运行中的后台命令...")
                }
                println("Chat ended.")
                break
            }
            prompt = input
        }

        val result = runtime.agent.runConversation(prompt, history)
        history = result.history

        println()
        println("Assistant:")
        println(formatCliAnswer(result))

        turn++
    }
}

internal fun formatCliAnswer(result: AgentRunResult): String = buildString {
    append(result.answer)
    if (result.annotations.isNotEmpty()) {
        appendLine()
        appendLine()
        appendLine("参考来源：")
        result.annotations.forEachIndexed { index, citation ->
            val title = citation.title?.takeIf(String::isNotBlank)
            val line = if (title != null) "[${index + 1}] $title - ${citation.url}" else "[${index + 1}] ${citation.url}"
            if (index > 0) appendLine()
            append(line)
        }
    }
    val usage = result.webSearchUsage?.takeIf { it.hasUsage }
    if (usage != null) {
        appendLine()
        appendLine()
        append("本次联网搜索：${usage.toolUsage} 次调用 / ${usage.pageUsage} 页")
    }
}

fun printUsage() {
    println(
        """
        Usage:
          ./gradlew run
          ./gradlew run --args="app"
          ./gradlew run --args="ask \"列出当前项目文件\""
          ./gradlew run --args="chat"
          ./gradlew run --args="chat \"列出当前项目文件\""

        Commands:
          app   - Launch the desktop application in a new session using the current directory.
          ask   - Ask a single question and get an answer.
          mcp   - Manage MCP servers: list/add/import/test/tools/enable/disable/remove.
          chat  - Interactive multi-turn chat. Provide an optional initial question.
                 After each answer, type your next question. Empty line to exit.
          (no command) - Same as chat.

        Missing provider credentials start an interactive setup before ask/chat.
        Enter /cancel or send EOF to exit setup without saving.

        Configuration JSON (%APPDATA%/kzagent/config.json on Windows,
        ~/Library/Application Support/kzagent/config.json on macOS,
        or ~/.config/kzagent/config.json on Linux):
          {
            "providers": [
              { "id": "deepseek", "name": "DeepSeek", "kind": "DEEPSEEK",
                "apiKey": "...", "baseUrl": "https://api.deepseek.com" },
              { "id": "custom", "name": "My Provider", "kind": "OPENAI_COMPATIBLE",
                "apiKey": "...", "baseUrl": "https://api.example.com/v1" }
            ],
            "defaultModel": { "provider": "deepseek", "modelId": "deepseek-v4-pro" },
            "sensitivePathProtection": false,
            "approvalMode": "AUTO"   // AUTO | MANUAL | FULL
          }

        You can add any number of providers. kind may be DEEPSEEK, OPENROUTER,
        MIMOCODE (Xiaomi MiMo Code), or OPENAI_COMPATIBLE (a generic OpenAI-compatible
        endpoint). MiMo Code defaults to https://api.xiaomimimo.com/v1.
        Legacy config.properties (deepseek.* / openrouter.* keys) is auto-migrated.
        DEEPSEEK_API_KEY, OPENROUTER_API_KEY and MIMOCODE_API_KEY take priority when no
        matching provider is configured in the JSON file.
        """.trimIndent(),
    )
}
