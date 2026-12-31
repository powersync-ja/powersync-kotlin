package com.powersync.devtools

import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import co.touchlab.kermit.StaticConfig
import com.powersync.PowerSyncDatabase
import com.powersync.db.schema.Column
import com.powersync.db.schema.Schema
import com.powersync.db.schema.Table
import com.powersync.inMemory
import com.powersync.internal.DevToolsLogRecord
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.BindException
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Clock

class DevToolsServerTest {
    private val client = HttpClient(OkHttp)
    private val scope = CoroutineScope(SupervisorJob())

    @AfterTest
    fun tearDown() =
        runBlocking {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            client.close()
        }

    private fun openDatabase(logger: Logger? = null): PowerSyncDatabase =
        PowerSyncDatabase.inMemory(
            schema = Schema(Table("todos", listOf(Column.text("description"), Column.integer("done")))),
            scope = GlobalScope,
            logger = logger,
        )

    private suspend fun start(
        token: String? = null,
        pageBaseUrl: String = DEFAULT_DEVTOOLS_PAGE_BASE_URL,
    ): DevToolsCredentials = scope.launchPowerSyncDevTools(openDatabase(), token = token, pageBaseUrl = pageBaseUrl)

    private fun base(devTools: DevToolsCredentials) = devTools.mcpUrl.removeSuffix("__mcp")

    private suspend fun request(
        devTools: DevToolsCredentials,
        path: String,
        method: HttpMethod = HttpMethod.Get,
        body: JsonElement? = null,
        token: String? = null,
        origin: String? = null,
    ): Pair<Int, String> {
        val response =
            client.request(base(devTools) + path) {
                this.method = method
                if (token != null) header("Authorization", "Bearer $token")
                if (origin != null) header("Origin", origin)
                if (body != null) {
                    contentType(ContentType.Application.Json)
                    setBody(body.toString())
                }
            }
        return response.status.value to response.bodyAsText()
    }

    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private fun rpc(
        method: String,
        params: JsonElement? = null,
    ): JsonElement = jsonObjectOf("method" to method, "params" to params)

    @Test
    fun servesThePageAndHostInfo() =
        runBlocking {
            val devTools = start()

            val (pageStatus, html) = request(devTools, "")
            assertEquals(200, pageStatus)
            assertTrue(html.contains("<div id=\"app\">"))
            assertTrue(html.contains("src=\"https://powersync-ja.github.io/powersync-js/devtools/v1/assets/devtools.js\""))
            assertTrue(html.contains("href=\"https://powersync-ja.github.io/powersync-js/devtools/v1/assets/devtools.css\""))

            assertEquals(404, request(devTools, "assets/devtools.js").first)

            val (hostStatus, host) = request(devTools, "__powersync/host.json")
            assertEquals(200, hostStatus)
            assertEquals("kotlin", json(host).jsonObject["sdk"]?.jsonPrimitive?.content)
        }

    @Test
    fun loadsThePageFromAnotherHost() =
        runBlocking {
            val devTools = start(pageBaseUrl = "http://127.0.0.1:8790")
            assertTrue(request(devTools, "").second.contains("src=\"http://127.0.0.1:8790/assets/devtools.js\""))
        }

    @Test
    fun rejectsOtherWebsites() =
        runBlocking {
            val devTools = start()
            assertEquals(403, request(devTools, "__powersync/host.json", origin = "https://example.com").first)
            assertEquals(200, request(devTools, "__powersync/host.json", origin = "http://127.0.0.1:1234").first)
        }

    @Test
    fun replaysTheLast64LogLines() =
        runBlocking {
            val logs = MutableSharedFlow<DevToolsLogRecord>(extraBufferCapacity = 100)
            val agent = DevToolsAgent(openDatabase(), logs)
            val running = scope.launch { agent.run() }
            delay(200)
            for (line in 1..70) logs.emit(DevToolsLogRecord(Clock.System.now(), Severity.Info, "test", "line $line", null))
            delay(200)

            // A new page gets the last 64 lines in one event, with the sequence of the last line as its id.
            val (firstId, firstLines) = firstLogEvent(agent, lastEventId = null)
            assertEquals(64, firstLines.size)
            assertTrue("[test] line 70" in firstLines)
            assertFalse("[test] line 6" in firstLines)

            // A page that reconnects only gets the lines it missed.
            logs.emit(DevToolsLogRecord(Clock.System.now(), Severity.Info, "test", "line 71", null))
            delay(200)
            val (_, missedLines) = firstLogEvent(agent, lastEventId = firstId)
            assertEquals(listOf("[test] line 71"), missedLines)
            running.cancelAndJoin()
        }

    @Test
    fun receivesTheSdkLogLines() =
        runBlocking {
            val logger = Logger(StaticConfig(minSeverity = Severity.Verbose, logWriterList = emptyList()), "PowerSync")
            val devTools = scope.launchPowerSyncDevTools(openDatabase(logger))
            // Opening the database logs the SQLite and PowerSync versions at debug level. The line
            // can come in the replayed logs or in a later log event, depending on timing.
            val lines =
                client
                    .prepareGet(base(devTools) + "__powersync/events?token=${devTools.token}")
                    .execute { response -> logLinesUntil(response.bodyAsChannel()) { it.contains("PowerSyncVersion") } }
            assertTrue(lines.any { it.contains("PowerSyncVersion") }, lines.toString())
        }

    /**
     * Subscribes to [agent] and returns the first log event: its id and its messages.
     */
    private suspend fun firstLogEvent(
        agent: DevToolsAgent,
        lastEventId: String?,
    ): Pair<String?, List<String>> {
        val subscriber = EventSubscriber()
        val id = agent.subscribe(subscriber, lastEventId?.toInt())
        try {
            while (true) {
                val chunk = withTimeout(5_000) { subscriber.chunks.receive() }
                if (!chunk.contains("\"newLogs\"")) continue
                val lines = chunk.lines()
                val eventId = lines.firstOrNull { it.startsWith("id: ") }?.removePrefix("id: ")
                val data = lines.first { it.startsWith("data: ") }.removePrefix("data: ")
                return eventId to json(data).jsonObject["payload"]!!.jsonArray.map { it.jsonObject["message"]!!.jsonPrimitive.content }
            }
        } finally {
            agent.unsubscribe(id)
        }
    }

    /**
     * Reads the log events of an event stream until a message matches [found], and returns every
     * message read so far. Gives up after 5 seconds without a new line.
     */
    private suspend fun logLinesUntil(
        channel: ByteReadChannel,
        found: (String) -> Boolean,
    ): List<String> {
        val messages = mutableListOf<String>()
        while (true) {
            val line = withTimeout(5_000) { channel.readUTF8Line() } ?: break
            if (!line.startsWith("data: ") || !line.contains("\"newLogs\"")) continue
            val payload = json(line.removePrefix("data: ")).jsonObject["payload"]!!.jsonArray
            messages += payload.map { it.jsonObject["message"]!!.jsonPrimitive.content }
            if (messages.any(found)) break
        }
        return messages
    }

    @Test
    fun usesAFixedToken() =
        runBlocking {
            val devTools = start(token = "fixedToken0123456789")
            assertEquals("fixedToken0123456789", devTools.token)
            assertTrue(devTools.url.endsWith("#token=fixedToken0123456789"))
            assertEquals(
                200,
                request(devTools, "__powersync/rpc", HttpMethod.Post, rpc("getSchema"), token = "fixedToken0123456789").first,
            )
        }

    @Test
    fun rejectsUnsafeTokens() =
        runBlocking {
            for (token in listOf("shorttoken", "has spaces in the token", "has-dash-0123456789", "hasénonascii0123456789")) {
                assertFailsWith<IllegalArgumentException>(token) { start(token = token) }
            }
        }

    @Test
    fun stopsWhenTheScopeIsCancelled() =
        runBlocking {
            val devToolsScope = CoroutineScope(SupervisorJob())
            val devTools = devToolsScope.launchPowerSyncDevTools(openDatabase())
            assertEquals(200, request(devTools, "__powersync/host.json").first)

            devToolsScope.coroutineContext[Job]!!.cancelAndJoin()
            try {
                request(devTools, "__powersync/host.json")
                fail("The stopped server still answered")
            } catch (error: ConnectException) {
                // The port is closed.
            }
        }

    @Test
    fun throwsWhenThePortIsTaken() =
        runBlocking {
            val uncaught = mutableListOf<Throwable>()
            val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
            try {
                ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { taken ->
                    assertFailsWith<BindException> {
                        withTimeout(10_000) { scope.launchPowerSyncDevTools(openDatabase(), port = taken.localPort) }
                    }
                }
                delay(500)
                assertEquals(emptyList(), uncaught)
                // The failure does not cancel the app's scope.
                assertTrue(scope.isActive)
            } finally {
                Thread.setDefaultUncaughtExceptionHandler(previousHandler)
            }
        }

    @Test
    fun rejectsRequestsWithoutTheToken() =
        runBlocking {
            val devTools = start()
            val (status, body) = request(devTools, "__powersync/rpc", HttpMethod.Post, rpc("getSchema"))
            assertEquals(401, status)
            assertEquals(
                "Missing or wrong DevTools token",
                json(body)
                    .jsonObject["error"]!!
                    .jsonObject["message"]!!
                    .jsonPrimitive.content,
            )
            val list = jsonObjectOf("jsonrpc" to "2.0", "id" to 1, "method" to "tools/list")
            assertEquals(401, request(devTools, "__mcp", HttpMethod.Post, list, token = "wrong").first)
        }

    @Test
    fun runsReadsAndWritesOverRpc() =
        runBlocking {
            val devTools = start()

            suspend fun runQuery(sql: String): JsonObject {
                val (_, body) =
                    request(
                        devTools,
                        "__powersync/rpc",
                        HttpMethod.Post,
                        rpc("runQuery", jsonObjectOf("sql" to sql)),
                        devTools.token,
                    )
                return json(body).jsonObject
            }

            runQuery("INSERT INTO todos (id, description, done) VALUES (uuid(), 'from devtools', 0)")
            val result = runQuery("SELECT description, done, x'0102' AS blob, NULL AS empty FROM todos")["result"]!!.jsonObject
            assertEquals(listOf("description", "done", "blob", "empty"), result["columns"]!!.jsonArray.map { it.jsonPrimitive.content })
            val row = result["rows"]!!.jsonArray[0].jsonArray
            assertEquals(JsonPrimitive("from devtools"), row[0])
            assertEquals(JsonPrimitive(0), row[1])
            assertEquals(jsonObjectOf("binary" to "AQI="), row[2])
            assertEquals(JsonNull, row[3])

            val crud = runQuery("SELECT count(*) AS n FROM ps_crud")["result"]!!.jsonObject
            assertEquals(JsonPrimitive(1), crud["rows"]!!.jsonArray[0].jsonArray[0])

            val (_, schema) = request(devTools, "__powersync/rpc", HttpMethod.Post, rpc("getSchema"), devTools.token)
            val tables = json(schema).jsonObject["result"]!!.jsonObject["tables"]!!.jsonArray
            assertEquals("todos", tables[0].jsonObject["name"]!!.jsonPrimitive.content)
        }

    @Test
    fun servesTheSixToolsOverMcp() =
        runBlocking {
            val devTools = start()

            suspend fun mcp(message: JsonElement): JsonObject {
                val (_, body) = request(devTools, "__mcp", HttpMethod.Post, message, devTools.token)
                return json(body).jsonObject["result"]!!.jsonObject
            }

            val initialize =
                mcp(
                    jsonObjectOf(
                        "jsonrpc" to "2.0",
                        "id" to 1,
                        "method" to "initialize",
                        "params" to jsonObjectOf("protocolVersion" to "2025-06-18"),
                    ),
                )
            assertEquals("2025-06-18", initialize["protocolVersion"]!!.jsonPrimitive.content)

            val tools = mcp(jsonObjectOf("jsonrpc" to "2.0", "id" to 2, "method" to "tools/list"))["tools"] as JsonArray
            assertEquals(
                listOf(
                    "powersync_query",
                    "powersync_schema",
                    "powersync_info",
                    "powersync_status",
                    "powersync_upload-queue",
                    "powersync_action",
                ),
                tools.map { it.jsonObject["name"]!!.jsonPrimitive.content },
            )

            val call =
                mcp(
                    jsonObjectOf(
                        "jsonrpc" to "2.0",
                        "id" to 3,
                        "method" to "tools/call",
                        "params" to jsonObjectOf("name" to "powersync_query", "arguments" to jsonObjectOf("sql" to "SELECT 1 + 1 AS two")),
                    ),
                )
            val text =
                call["content"]!!
                    .jsonArray[0]
                    .jsonObject["text"]!!
                    .jsonPrimitive.content
            assertTrue(text.contains("\"two\""))
            assertTrue(text.contains("[[2]]"))
        }
}
