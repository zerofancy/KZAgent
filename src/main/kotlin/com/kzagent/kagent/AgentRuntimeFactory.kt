package com.kzagent.kagent

import com.kzagent.kagent.mcp.McpRuntime
import com.kzagent.kagent.agent.AgentObserver
import com.kzagent.kagent.agent.AgentsInstructionsLoader
import com.kzagent.kagent.agent.CodingAgent
import com.kzagent.kagent.agent.NoOpAgentObserver
import com.kzagent.kagent.agent.PromptBuilder
import com.kzagent.kagent.agent.SessionEvent
import com.kzagent.kagent.agent.SessionEventQueue
import com.kzagent.kagent.agent.SessionReader
import com.kzagent.kagent.agent.SessionWriter
import com.kzagent.kagent.config.AppDataDir
import com.kzagent.kagent.config.AppConfigLoader
import com.kzagent.kagent.config.ModelSelection
import com.kzagent.kagent.config.ProviderKind
import com.kzagent.kagent.llm.OpenAiCompatibleClient
import com.kzagent.kagent.skill.SkillRegistry
import com.kzagent.kagent.skill.readSkillTool
import com.kzagent.kagent.tools.ApprovalPolicy
import com.kzagent.kagent.tools.AskUserTools
import com.kzagent.kagent.tools.CommandTaskManager
import com.kzagent.kagent.tools.CommandTaskSnapshot
import com.kzagent.kagent.tools.LocalTools
import com.kzagent.kagent.tools.MimoWebSearchService
import com.kzagent.kagent.tools.ModeApprovalPolicy
import com.kzagent.kagent.tools.PathGuard
import com.kzagent.kagent.tools.SessionApprovalMemory
import com.kzagent.kagent.tools.TodoTools
import com.kzagent.kagent.tools.ToolOutputFiles
import com.kzagent.kagent.tools.ToolOutputGuard
import com.kzagent.kagent.tools.ToolOutputStore
import com.kzagent.kagent.tools.ToolRegistry
import com.kzagent.kagent.tools.WebContentExtractor
import com.kzagent.kagent.tools.WebPageService
import com.kzagent.kagent.tools.WebSearchTools
import com.kzagent.kagent.tools.UserQuestionPrompter
import com.kzagent.kagent.todo.TodoFiles
import com.kzagent.kagent.todo.TodoSnapshot
import com.kzagent.kagent.todo.TodoStore
import java.nio.file.Path
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class AgentRuntime(
    val workspace: Path,
    val agent: CodingAgent,
    val sessionReader: SessionReader,
    val contextWindowSize: Int,
    val modelSelection: ModelSelection,
    val todoState: StateFlow<TodoSnapshot>,
    val mcp: McpRuntime? = null,
    val commandTaskManager: CommandTaskManager? = null,
    val eventQueue: SessionEventQueue = SessionEventQueue(),
    val commandTasks: StateFlow<List<CommandTaskSnapshot>> =
        commandTaskManager?.tasks ?: MutableStateFlow<List<CommandTaskSnapshot>>(emptyList()).asStateFlow(),
    private val closeAction: () -> Unit = {},
) : AutoCloseable {
    override fun close() = closeAction()
}

object AgentRuntimeFactory {
    fun create(
        workspace: Path,
        approvalPolicy: ApprovalPolicy,
        userQuestionPrompter: UserQuestionPrompter,
        observer: AgentObserver = NoOpAgentObserver,
        sessionFile: Path? = null,
        modelSelection: ModelSelection? = null,
    ): AgentRuntime {
        val root = workspace.toAbsolutePath().normalize()
        val sessionsDir = AppDataDir.ensureSessionsDir(root)
        val config = AppConfigLoader.load()
        val selection = modelSelection ?: config.defaultModel
        val providerConfig = requireNotNull(config.provider(selection.provider)) {
            "Provider ${selection.provider} is not configured."
        }
        val model = OpenAiCompatibleClient(selection.provider, providerConfig, selection)
        val effectiveApprovalPolicy = ModeApprovalPolicy(
            mode = config.approvalMode,
            humanPolicy = approvalPolicy,
            approvalAgent = null,
            sessionMemory = SessionApprovalMemory(),
        )
        val pathGuard = PathGuard(root)
        val instructionsLoader = AgentsInstructionsLoader(pathGuard.root)
        // Root guidance is a session-level snapshot. Rebuilding the runtime is
        // intentionally required before edits to the root AGENTS.md take effect.
        val rootInstructions = instructionsLoader.loadRoot()?.content.orEmpty()
        val writer = if (sessionFile != null) {
            SessionWriter(sessionFile)
        } else {
            SessionWriter.createNew(sessionsDir)
        }
        val effectiveContextWindowSize = selection.contextWindowSize ?: config.contextWindowSize
        val todoStore = TodoStore(TodoFiles.forSession(writer.sessionPath))
        val outputStore = ToolOutputStore(ToolOutputFiles.forSession(writer.sessionPath))
        val eventQueue = SessionEventQueue()
        val commandTaskManager = CommandTaskManager(
            workspace = pathGuard.root,
            outputStore = outputStore,
            onBackgroundTaskFinished = { snapshot, outputPreview ->
                eventQueue.enqueue(
                    SessionEvent.BackgroundCommandFinished(
                        snapshot = snapshot,
                        outputPreview = outputPreview,
                    ),
                )
            },
        )
        val outputGuard = ToolOutputGuard(
            outputStore = outputStore,
            contextWindowSize = effectiveContextWindowSize,
        )
        val localTools = LocalTools(
            pathGuard = pathGuard,
            approvalPolicy = effectiveApprovalPolicy,
            sensitivePathProtection = config.sensitivePathProtection,
            webPageService = WebPageService(WebContentExtractor(model)),
            outputStore = outputStore,
            commandTaskManager = commandTaskManager,
        ).registry()
        val skillsDir = AppDataDir.ensureSkillsRoot()
        val skillRegistry = if (config.skills.enabled) {
            SkillRegistry.load(skillsDir, config.skills)
        } else null
        val skillSummaries = skillRegistry?.summaries(skillsDir).orEmpty()
        val skillToolRegistry = skillRegistry?.let { ToolRegistry(listOf(it.readSkillTool())) }
            ?: ToolRegistry(emptyList())
        val mcp = McpRuntime(pathGuard.root, effectiveApprovalPolicy)
        // Only MiMo currently provides a server-side web_search plugin; register it as an
        // explicit tool so the agent decides when to search instead of searching every turn.
        val webSearchEnabled = providerConfig.kind == ProviderKind.MIMOCODE
        val webSearchToolRegistry = if (webSearchEnabled) {
            WebSearchTools(MimoWebSearchService(model)).registry()
        } else {
            ToolRegistry(emptyList())
        }
        val baseTools = localTools +
            webSearchToolRegistry +
            TodoTools(todoStore).registry() +
            AskUserTools(userQuestionPrompter).registry() +
            skillToolRegistry
        val agent = CodingAgent(
            model = model,
            tools = baseTools,
            prepareTools = { baseTools + mcp.prepareTurn(effectiveContextWindowSize) },
            toolNotice = { mcp.notice },
            promptBuilder = PromptBuilder(
                workspace = pathGuard.root,
                userPrompt = config.userPrompt,
                rootInstructions = rootInstructions,
                skillSummaries = skillSummaries,
                webSearchEnabled = webSearchEnabled,
            ),
            sessionWriter = writer,
            observer = observer,
            instructionsLoader = instructionsLoader,
            contextWindowSize = effectiveContextWindowSize,
            todoStore = todoStore,
            outputGuard = outputGuard,
            eventQueue = eventQueue,
            maxParallelToolCalls = config.maxParallelToolCalls,
        )
        return AgentRuntime(
            workspace = pathGuard.root,
            agent = agent,
            sessionReader = SessionReader(sessionsDir),
            contextWindowSize = effectiveContextWindowSize,
            modelSelection = selection,
            todoState = todoStore.state,
            mcp = mcp,
            commandTaskManager = commandTaskManager,
            eventQueue = eventQueue,
            closeAction = {
                try {
                    commandTaskManager.close()
                } finally {
                    try {
                        mcp.close()
                    } finally {
                        model.close()
                    }
                }
            },
        )
    }
}
