package com.powersync.devtools

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement

/**
 * Encodes the MCP messages below. Defaults are written out, so that a tool's empty `required`
 * list and `false` hints reach the agent. Null fields are left out.
 */
internal val mcpJson =
    Json {
        encodeDefaults = true
        explicitNulls = false
    }

internal inline fun <reified T> T.toMcpJson(): JsonElement = mcpJson.encodeToJsonElement(this)

/** A JSON-RPC reply: either [result] or [error] is set. */
@Serializable
internal data class McpResponse(
    val jsonrpc: String = "2.0",
    val id: JsonElement,
    val result: JsonElement? = null,
    val error: McpError? = null,
)

@Serializable
internal data class McpError(
    val code: Int,
    val message: String,
)

@Serializable
internal data class McpInitializeResult(
    val protocolVersion: String,
    val capabilities: McpCapabilities = McpCapabilities(),
    val serverInfo: McpServerInfo,
)

@Serializable
internal data class McpCapabilities(
    val tools: JsonObject = JsonObject(emptyMap()),
)

@Serializable
internal data class McpServerInfo(
    val name: String,
    val version: String,
)

@Serializable
internal data class McpToolList(
    val tools: List<McpTool>,
)

@Serializable
internal data class McpTool(
    val name: String,
    val description: String,
    val inputSchema: McpInputSchema = McpInputSchema(),
    val annotations: McpToolAnnotations = McpToolAnnotations(),
)

/** A tool's arguments as a JSON schema object. Each property is a JSON schema of its own. */
@Serializable
internal data class McpInputSchema(
    val properties: Map<String, McpProperty> = emptyMap(),
    val required: List<String> = emptyList(),
    val type: String = "object",
)

@Serializable
internal data class McpProperty(
    val type: String,
    val description: String? = null,
    @SerialName("enum") val allowedValues: List<String>? = null,
)

@Serializable
internal data class McpToolAnnotations(
    val readOnlyHint: Boolean = false,
    val destructiveHint: Boolean = false,
)

/** The result of `tools/call`: the tool's value as JSON text, or an error message. */
@Serializable
internal data class McpToolResult(
    val content: List<McpTextContent>,
    val isError: Boolean? = null,
)

@Serializable
internal data class McpTextContent(
    val type: String = "text",
    val text: String,
)
