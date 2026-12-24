package com.kzagent.kagent.tools

import java.nio.file.Path
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class ToolDefinition(
    val name: String,
    val description: String,
    val parameters: JsonObject,
    val requiresApproval: Boolean,
    val cost: Int = 1,
    /** Computes the debit after arguments have passed JSON parsing. */
    val costForArguments: (JsonObject) -> Int = { cost },
    val sanitizeArguments: (String) -> String = { it },
    val handler: suspend (JsonObject) -> ToolResult,
)

data class ToolResult(
    val content: String,
    val isError: Boolean = false,
    /** Internal metadata consumed by CodingAgent; never included in model-visible tool output. */
    val readPaths: List<Path> = emptyList(),
    /** Internal metadata used by the desktop status UI; never sent to the model. */
    val approvalSource: ApprovalSource? = null,
    /** Optional pre-existing output/task id in ToolOutputStore to avoid duplicate spooling on truncation. */
    val outputRefId: String? = null,
) {
    companion object {
        fun ok(
            content: String,
            readPaths: List<Path> = emptyList(),
            approvalSource: ApprovalSource? = null,
            outputRefId: String? = null,
        ) = ToolResult(
            content = content,
            isError = false,
            readPaths = readPaths,
            approvalSource = approvalSource,
            outputRefId = outputRefId,
        )

        fun error(
            content: String,
            approvalSource: ApprovalSource? = null,
            outputRefId: String? = null,
        ) = ToolResult(
            content = content,
            isError = true,
            approvalSource = approvalSource,
            outputRefId = outputRefId,
        )
    }
}

class ToolRegistry(tools: List<ToolDefinition>) {
    init { require(tools.map { it.name }.distinct().size == tools.size) { "Duplicate tool names" } }
    private val byName = tools.associateBy { it.name }

    fun estimatedSchemaTokens(): Int = toolSchemas().sumOf { (it.toString().length + 2) / 3 }

    fun get(name: String): ToolDefinition? = byName[name]

    operator fun plus(other: ToolRegistry): ToolRegistry =
        ToolRegistry(byName.values + other.byName.values)

    fun toolSchemas(): List<JsonObject> = byName.values.map { tool ->
        buildJsonObject {
            put("type", "function")
            put(
                "function",
                buildJsonObject {
                    put("name", tool.name)
                    put("description", tool.description)
                    put("parameters", tool.parameters)
                },
            )
        }
    }
}
