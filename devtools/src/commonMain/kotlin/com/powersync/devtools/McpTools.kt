package com.powersync.devtools

import com.powersync.internal.devToolsLibraryVersion
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The MCP tools: the same names and descriptions as the JS hosts (`tools.ts` in
 * `@powersync/diagnostics`), with named arguments instead of devframe's positional ones.
 */
internal object McpTools {
    private val actionNames = listOf("reconnect", "disconnect", "clearData", "requestCheckpoint", "subscribeStream", "unsubscribeStream")

    val list: JsonArray =
        JsonArray(
            listOf(
                tool(
                    "powersync_query",
                    "Run SQL against the PowerSync SQLite database. App tables are views; the sync client state is in the ps_* tables (ps_buckets, ps_oplog, ps_crud, ps_stream_subscriptions). Returns columns and rows.",
                    properties =
                        jsonObjectOf(
                            "sql" to jsonObjectOf("type" to "string", "description" to "SQL to run against the local SQLite database."),
                            "params" to jsonObjectOf("type" to "array", "description" to "Positional parameters for `?` placeholders."),
                        ),
                    required = listOf("sql"),
                ),
                tool(
                    "powersync_schema",
                    "The client schema as the PowerSync SQLite core receives it: tables, columns, indexes.",
                    readOnly = true,
                ),
                tool(
                    "powersync_info",
                    "Connection info of the PowerSync client: endpoint, user id, client id, connection method, core version.",
                    readOnly = true,
                ),
                tool(
                    "powersync_status",
                    "The latest sync status the PowerSync client reported: connected, downloading, progress, last sync, errors. Null until it has reported.",
                    readOnly = true,
                ),
                tool(
                    "powersync_upload-queue",
                    "Pending local changes waiting to upload, as last reported: count and size. Null until reported.",
                    readOnly = true,
                ),
                tool(
                    "powersync_action",
                    "Run a control action on the PowerSync client: reconnect, disconnect, clearData (wipes local data and re-syncs), requestCheckpoint, subscribeStream, unsubscribeStream.",
                    properties =
                        jsonObjectOf(
                            "action" to jsonObjectOf("type" to "string", "enum" to actionNames),
                            "args" to
                                jsonObjectOf(
                                    "type" to "object",
                                    "description" to
                                        "Stream name and options, for subscribeStream and unsubscribeStream only: { name, params?, ttl?, priority? }.",
                                ),
                        ),
                    required = listOf("action"),
                    destructive = true,
                ),
            ),
        )

    private fun tool(
        name: String,
        description: String,
        properties: JsonObject = JsonObject(emptyMap()),
        required: List<String> = emptyList(),
        readOnly: Boolean = false,
        destructive: Boolean = false,
    ): JsonElement =
        jsonObjectOf(
            "name" to name,
            "description" to description,
            "inputSchema" to jsonObjectOf("type" to "object", "properties" to properties, "required" to required),
            "annotations" to jsonObjectOf("readOnlyHint" to readOnly, "destructiveHint" to destructive),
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

        fun result(value: JsonElement) = jsonObjectOf("jsonrpc" to "2.0", "id" to id, "result" to value)

        return when (method) {
            "initialize" -> {
                val version = message["params"]["protocolVersion"].stringValue ?: "2025-06-18"
                result(
                    jsonObjectOf(
                        "protocolVersion" to version,
                        "capabilities" to jsonObjectOf("tools" to JsonObject(emptyMap())),
                        "serverInfo" to jsonObjectOf("name" to "powersync-devtools", "version" to devToolsLibraryVersion),
                    ),
                )
            }

            "ping" -> {
                result(JsonObject(emptyMap()))
            }

            "tools/list" -> {
                result(jsonObjectOf("tools" to list))
            }

            "tools/call" -> {
                val name = message["params"]["name"].stringValue ?: ""
                val arguments = message["params"]["arguments"]
                try {
                    val value = call(name, arguments, agent)
                    result(jsonObjectOf("content" to listOf(jsonObjectOf("type" to "text", "text" to value.toString()))))
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    toolError(::result, error)
                }
            }

            else -> {
                jsonObjectOf(
                    "jsonrpc" to "2.0",
                    "id" to id,
                    "error" to jsonObjectOf("code" to -32601, "message" to "Method not found: $method"),
                )
            }
        }
    }

    private fun toolError(
        result: (JsonElement) -> JsonElement,
        error: Exception,
    ): JsonElement =
        result(
            jsonObjectOf(
                "content" to listOf(jsonObjectOf("type" to "text", "text" to (error.message ?: error.toString()))),
                "isError" to JsonPrimitive(true),
            ),
        )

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
                agent.latest("status")
            }

            "powersync_upload-queue" -> {
                agent.latest("uploadQueue")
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
