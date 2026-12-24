package com.powersync.devtools

import com.powersync.internal.devToolsLibraryVersion
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * The MCP tools: the same names and descriptions as the JS hosts (`tools.ts` in
 * `@powersync/diagnostics`), with named arguments instead of devframe's positional ones.
 */
internal object McpTools {
    private val actionNames = listOf("reconnect", "disconnect", "clearData", "requestCheckpoint", "subscribeStream", "unsubscribeStream")

    val tools: List<McpTool> =
        listOf(
            McpTool(
                "powersync_query",
                "Run SQL against the PowerSync SQLite database. App tables are views; the sync client state is in the ps_* tables (ps_buckets, ps_oplog, ps_crud, ps_stream_subscriptions). Returns columns and rows.",
                McpInputSchema(
                    properties =
                        mapOf(
                            "sql" to McpProperty("string", "SQL to run against the local SQLite database."),
                            "params" to McpProperty("array", "Positional parameters for `?` placeholders."),
                        ),
                    required = listOf("sql"),
                ),
            ),
            McpTool(
                "powersync_schema",
                "The client schema as the PowerSync SQLite core receives it: tables, columns, indexes.",
                annotations = McpToolAnnotations(readOnlyHint = true),
            ),
            McpTool(
                "powersync_info",
                "Connection info of the PowerSync client: endpoint, user id, client id, connection method, core version.",
                annotations = McpToolAnnotations(readOnlyHint = true),
            ),
            McpTool(
                "powersync_status",
                "The latest sync status the PowerSync client reported: connected, downloading, progress, last sync, errors. Null until it has reported.",
                annotations = McpToolAnnotations(readOnlyHint = true),
            ),
            McpTool(
                "powersync_upload-queue",
                "Pending local changes waiting to upload, as last reported: count and size. Null until reported.",
                annotations = McpToolAnnotations(readOnlyHint = true),
            ),
            McpTool(
                "powersync_action",
                "Run a control action on the PowerSync client: reconnect, disconnect, clearData (wipes local data and re-syncs), requestCheckpoint, subscribeStream, unsubscribeStream.",
                McpInputSchema(
                    properties =
                        mapOf(
                            "action" to McpProperty("string", allowedValues = actionNames),
                            "args" to
                                McpProperty(
                                    "object",
                                    "Stream name and options, for subscribeStream and unsubscribeStream only: { name, params?, ttl?, priority? }.",
                                ),
                        ),
                    required = listOf("action"),
                ),
                McpToolAnnotations(destructiveHint = true),
            ),
        )

    /**
     * Answers one JSON-RPC message. Returns null for notifications, which get no reply.
     */
    suspend fun handle(
        message: JsonElement,
        agent: DevToolsAgent,
    ): JsonElement? {
        val id = message["id"] ?: return null
        val method = message["method"].stringValue ?: ""

        fun result(value: JsonElement) = McpResponse(id = id, result = value).toMcpJson()

        return when (method) {
            "initialize" -> {
                val version = message["params"]["protocolVersion"].stringValue ?: "2025-06-18"
                result(
                    McpInitializeResult(
                        protocolVersion = version,
                        serverInfo = McpServerInfo("powersync-devtools", devToolsLibraryVersion),
                    ).toMcpJson(),
                )
            }

            "ping" -> {
                result(JsonObject(emptyMap()))
            }

            "tools/list" -> {
                result(McpToolList(tools).toMcpJson())
            }

            "tools/call" -> {
                val name = message["params"]["name"].stringValue ?: ""
                val arguments = message["params"]["arguments"]
                val toolResult =
                    try {
                        McpToolResult(listOf(McpTextContent(text = call(name, arguments, agent).toString())))
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        McpToolResult(listOf(McpTextContent(text = error.message ?: error.toString())), isError = true)
                    }
                result(toolResult.toMcpJson())
            }

            else -> {
                McpResponse(id = id, error = McpError(-32601, "Method not found: $method")).toMcpJson()
            }
        }
    }

    private suspend fun call(
        name: String,
        arguments: JsonElement?,
        agent: DevToolsAgent,
    ): JsonElement =
        when (name) {
            "powersync_query" -> {
                val sql = arguments["sql"].stringValue ?: throw DevToolsException("query needs sql")
                agent.runQuery(sql, arguments["params"].arrayValue.orEmpty())
            }

            "powersync_schema" -> {
                agent.getSchema()
            }

            // Agents get the user id, not the session token.
            "powersync_info" -> {
                agent.getInfo(includeToken = false)
            }

            "powersync_status" -> {
                agent.latest(EventType.STATUS)
            }

            "powersync_upload-queue" -> {
                agent.latest(EventType.UPLOAD_QUEUE)
            }

            "powersync_action" -> {
                val action = arguments["action"].stringValue ?: throw DevToolsException("action needs action")
                agent.action(action, arguments["args"])
                jsonObjectOf("ok" to true)
            }

            else -> {
                throw DevToolsException("Unknown tool: $name")
            }
        }
}
