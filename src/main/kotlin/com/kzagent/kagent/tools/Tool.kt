package com.kzagent.kagent.tools

import java.nio.file.Path
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Default maximum in-flight parallel-safe tool calls per batch, matching the DSH agent loop.
 * `1` executes parallel-safe calls serially; the limit bounds concurrency, not total call count.
 */
const val DEFAULT_MAX_PARALLEL_TOOL_CALLS = 10

data class ToolDefinition(
    val name: String,
    val description: String,
    val parameters: JsonObject,
    val requiresApproval: Boolean,
    val cost: Int = 1,
    /**
     * True for read-only tools without observable side effects. Consecutive calls to these tools
     * in one assistant response are executed concurrently; results are still returned in order.
     */
    val parallelizable: Boolean = false,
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

fun objectSchema(properties: Map<String, JsonObject>, required: List<String>): JsonObject =
    buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            for ((name, schema) in properties) {
                put(name, schema)
            }
        })
        put("required", JsonArray(required.map { JsonPrimitive(it) }))
        put("additionalProperties", false)
    }

fun stringSchema(description: String): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
}

fun intSchema(description: String): JsonObject = buildJsonObject {
    put("type", "integer")
    put("description", description)
}

fun booleanSchema(description: String): JsonObject = buildJsonObject {
    put("type", "boolean")
    put("description", description)
}
