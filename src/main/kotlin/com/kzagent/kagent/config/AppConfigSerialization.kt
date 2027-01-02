package com.kzagent.kagent.config

import com.kzagent.kagent.tools.ApprovalMode
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Serialization-friendly mirror of [AppConfig] without invariant checks. Deserializing
 * through this intermediate prevents [AppConfig]'s constructor validation from firing
 * before environment-variable fallback providers are applied.
 */
@Serializable
internal data class AppConfigDto(
    val providers: List<ProviderConfig> = emptyList(),
    val defaultModel: ModelSelection = ModelSelection(
        AppConfig.DEFAULT_PROVIDER_ID,
        AppConfig.DEFAULT_MODEL,
        AppConfig.DEFAULT_CONTEXT_WINDOW_SIZE,
    ),
    val sensitivePathProtection: Boolean = AppConfig.DEFAULT_SENSITIVE_PATH_PROTECTION,
    val contextWindowSize: Int = AppConfig.DEFAULT_CONTEXT_WINDOW_SIZE,
    val userPrompt: String = "",
    val approvalMode: ApprovalMode = AppConfig.DEFAULT_APPROVAL_MODE,
    val skills: SkillsConfig = SkillsConfig(),
    val maxParallelToolCalls: Int = AppConfig.DEFAULT_MAX_PARALLEL_TOOL_CALLS,
) {
    fun toAppConfig(): AppConfig = AppConfig(
        providers = providers,
        defaultModel = defaultModel,
        sensitivePathProtection = sensitivePathProtection,
        contextWindowSize = contextWindowSize,
        userPrompt = userPrompt,
        approvalMode = approvalMode,
        skills = skills,
        maxParallelToolCalls = maxParallelToolCalls,
    )
}

/**
 * User-level skill discovery settings.
 */
@Serializable
data class SkillsConfig(
    val enabled: Boolean = true,
    val disabled: List<String> = emptyList(),
    val extraDirectories: List<String> = emptyList(),
)

object JsonConfigCodec {
    val json: Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }

    fun encode(config: AppConfig): String = json.encodeToString(config.toDto())

    /** Decodes JSON into the invariant-checked model (used where construction-time validation is desired). */
    fun decode(text: String): AppConfig = decodeDto(text).toAppConfig()

    /** Decodes JSON into the unvalidated DTO, deferring checks until callers apply environment fallbacks. */
    internal fun decodeDto(text: String): AppConfigDto = json.decodeFromString(text)
}
