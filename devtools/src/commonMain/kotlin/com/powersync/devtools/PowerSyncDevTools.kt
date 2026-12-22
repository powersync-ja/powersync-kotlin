package com.powersync.devtools

import com.powersync.PowerSyncDatabase
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * PowerSync DevTools for a running app: a small server on the device's loopback interface that
 * serves the DevTools page and MCP tools for coding agents.
 *
 * The server serves a short HTML page that loads the page's script and stylesheet from
 * [DEFAULT_PAGE_BASE_URL], the hosted build of `@powersync/diagnostics-ui`. The page has the
 * server's own origin, so browsers neither block its calls to the app nor ask for permission.
 *
 * ```kotlin
 * val devTools = PowerSyncDevTools.start(database)
 * ```
 *
 * The server runs in development builds only. On Android, `start` returns null unless the app is
 * debuggable, and on Apple platforms unless the binary is a debug build. To also keep this
 * library's code out of an Android release build, add it with `debugImplementation` and call
 * `start` from a debug-only source set. On the JVM, `start` always starts the server, so call it
 * in development builds only.
 *
 * The page and MCP endpoint are reachable from the same machine only. For an Android emulator or
 * device, forward the port with `adb forward tcp:<port> tcp:<port>`. The printed URL carries a
 * token that every request must present: random, unless the app passes its own.
 */
public class PowerSyncDevTools private constructor(
    /**
     * The DevTools page, including the token.
     */
    public val url: String,
    /**
     * The MCP endpoint. Send the token as `Authorization: Bearer <token>`.
     */
    public val mcpUrl: String,
    /**
     * The secret that every request must send.
     */
    public val token: String,
    private val server: EmbeddedServer<*, *>,
    internal val agent: DevToolsAgent,
) {
    /**
     * Stops the server.
     */
    public suspend fun stop() {
        server.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 1000)
        agent.stop()
    }

    public companion object {
        /**
         * The hosted DevTools page for protocol version 1.
         */
        public const val DEFAULT_PAGE_BASE_URL: String = "https://powersync-ja.github.io/powersync-js/devtools/v1/"

        /**
         * Starts DevTools for [database] and prints the page URL. [port] 0 picks a free port.
         *
         * [token] is the secret that every request must send. By default it is random and changes
         * on every start. Pass a fixed token to keep a coding agent's MCP configuration working
         * across restarts. It must have at least 16 letters and digits.
         *
         * [pageBaseUrl] is where the page's `assets/devtools.js` and `assets/devtools.css` are
         * hosted. Change it only to test another build of the page.
         *
         * Returns null in Android builds that are not debuggable, and in release builds of Apple
         * apps. This library has no target for a physical Apple Watch, which blocks the network
         * listener that the server needs. The watchOS simulator allows it.
         *
         * @throws IllegalArgumentException if [token] is shorter than 16 characters or has
         * characters other than ASCII letters and digits.
         */
        public suspend fun start(
            database: PowerSyncDatabase,
            port: Int = 0,
            token: String? = null,
            pageBaseUrl: String = DEFAULT_PAGE_BASE_URL,
        ): PowerSyncDevTools? {
            require(token == null || isValidToken(token)) { "The DevTools token needs at least 16 letters and digits." }
            if (!isDevToolsAvailable) return null
            val secret = token ?: randomToken()
            val agent = DevToolsAgent(database)
            val router = Router(agent, secret, shellPage(pageBaseUrl))
            // The engine binds the port in a coroutine of its own. The handler keeps a bind failure,
            // such as a port in use, from crashing the app, so that `start` can throw it instead.
            val serverFailure = CompletableDeferred<Throwable>()
            val failureHandler = CoroutineExceptionHandler { _, error -> serverFailure.complete(error) }
            val server =
                CoroutineScope(SupervisorJob()).embeddedServer(
                    CIO,
                    port = port,
                    host = "127.0.0.1",
                    parentCoroutineContext = failureHandler,
                ) { router.install(this) }
            val boundPort =
                try {
                    server.startSuspend(wait = false)
                    server.engine
                        .resolvedConnectors()
                        .first()
                        .port
                } catch (error: Throwable) {
                    currentCoroutineContext().ensureActive()
                    server.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 0)
                    throw if (serverFailure.isCompleted) serverFailure.await() else error
                }
            agent.start()

            val base = "http://127.0.0.1:$boundPort"
            val devTools =
                PowerSyncDevTools(
                    url = "$base/#token=$secret",
                    mcpUrl = "$base/__mcp",
                    token = secret,
                    server = server,
                    agent = agent,
                )
            println("PowerSync DevTools: ${devTools.url}")
            println("PowerSync DevTools MCP: ${devTools.mcpUrl} (header Authorization: Bearer $secret)")
            return devTools
        }
    }
}

/**
 * The page the server serves at `/`: it loads the hosted script and stylesheet, and explains the
 * problem when they cannot be loaded, for example without internet access.
 */
private fun shellPage(pageBaseUrl: String): String {
    // A quote would end the HTML attributes and the script string below.
    val base = pageBaseUrl.replace("'", "%27").let { if (it.endsWith("/")) it else "$it/" }
    val failure = "PowerSync DevTools could not load its page from $base. DevTools needs internet access."
    return """
        <!doctype html>
        <html lang="en">
          <head>
            <meta charset="UTF-8" />
            <meta name="viewport" content="width=device-width, initial-scale=1.0" />
            <title>PowerSync DevTools</title>
            <link rel="icon" href="${base}powersync-icon.svg" />
            <link rel="stylesheet" crossorigin href="${base}assets/devtools.css" />
            <script type="module" crossorigin src="${base}assets/devtools.js" onerror="document.body.textContent = '$failure'"></script>
          </head>
          <body style="margin: 0">
            <div id="app"></div>
          </body>
        </html>
        """.trimIndent()
}

/**
 * The token goes into the printed link and the event stream URL unchanged, so it must be URL-safe.
 */
private fun isValidToken(token: String): Boolean = token.length >= 16 && token.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }

@OptIn(ExperimentalUuidApi::class)
private fun randomToken(): String = Uuid.random().toHexString()

/**
 * Maps requests to the page, the DevTools protocol and MCP.
 */
private class Router(
    private val agent: DevToolsAgent,
    private val token: String,
    private val page: String,
) {
    fun install(application: Application) {
        // Browsers send `Origin` on cross-origin requests; only loopback pages may call in.
        application.intercept(ApplicationCallPipeline.Plugins) {
            val origin = call.request.headers[HttpHeaders.Origin]
            if (origin != null && !isLoopback(origin)) {
                call.respondJson(jsonObjectOf("error" to jsonObjectOf("message" to "Forbidden origin")), HttpStatusCode.Forbidden)
                finish()
            }
        }

        application.routing {
            get("/__powersync/host.json") {
                call.respondJson(jsonObjectOf("protocol" to 1, "sdk" to "kotlin"))
            }
            post("/__powersync/rpc") {
                if (authorized(call)) rpc(call) else unauthorized(call)
            }
            get("/__powersync/events") {
                if (authorized(call)) events(call) else unauthorized(call)
            }
            post("/__mcp") {
                if (authorized(call)) mcp(call) else unauthorized(call)
            }
            get("/") {
                call.respondText(page, ContentType.Text.Html)
            }
            get("/index.html") {
                call.respondText(page, ContentType.Text.Html)
            }
        }
    }

    private suspend fun rpc(call: ApplicationCall) {
        val message = parse(call.receiveText())
        val method = message["method"].stringValue
        if (method == null) {
            call.respondJson(jsonObjectOf("error" to jsonObjectOf("message" to "Invalid request")), HttpStatusCode.BadRequest)
            return
        }
        val params = message["params"]
        try {
            val result =
                when (method) {
                    "runQuery" -> {
                        val sql = params["sql"].stringValue ?: throw DevToolsException("runQuery needs sql")
                        agent.runQuery(sql, params["params"].arrayValue.orEmpty())
                    }

                    "getSchema" -> {
                        agent.getSchema()
                    }

                    // The page decodes the token to show the user id, as on the web.
                    "getInfo" -> {
                        agent.getInfo(includeToken = true)
                    }

                    "action" -> {
                        val action = params["action"].stringValue ?: throw DevToolsException("action needs action")
                        agent.action(action, params["args"])
                        JsonNull
                    }

                    else -> {
                        throw DevToolsException("Unknown method: $method")
                    }
                }
            call.respondJson(jsonObjectOf("result" to result))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            call.respondJson(jsonObjectOf("error" to jsonObjectOf("message" to (error.message ?: error.toString()))))
        }
    }

    private suspend fun events(call: ApplicationCall) {
        val subscriber = EventSubscriber()
        val id = agent.subscribe(subscriber, call.request.headers["Last-Event-ID"]?.toIntOrNull())
        call.response.header(HttpHeaders.CacheControl, "no-store")
        try {
            call.respondBytesWriter(ContentType.Text.EventStream) {
                while (true) {
                    // A comment line now and then finds out when the browser has gone away.
                    val chunk = withTimeoutOrNull(15.seconds) { subscriber.chunks.receiveCatching() }
                    if (chunk != null && chunk.isClosed) break
                    writeStringUtf8(chunk?.getOrNull() ?: ": keep-alive\n\n")
                    flush()
                }
            }
        } finally {
            agent.unsubscribe(id)
        }
    }

    private suspend fun mcp(call: ApplicationCall) {
        val message = parse(call.receiveText())
        if (message == null) {
            call.respondJson(jsonObjectOf("error" to "Invalid JSON"), HttpStatusCode.BadRequest)
            return
        }
        val reply = McpTools.handle(message, agent)
        if (reply != null) {
            call.respondJson(reply)
        } else {
            call.respondText("", ContentType.Application.Json, HttpStatusCode.Accepted)
        }
    }

    private fun authorized(call: ApplicationCall): Boolean {
        val presented =
            call.request.headers[HttpHeaders.Authorization]?.removePrefix("Bearer ")
                ?: call.request.queryParameters["token"]
                ?: return false
        if (presented.length != token.length) return false
        // Compares every character, so the time taken does not reveal the token.
        return presented.indices.fold(0) { difference, index -> difference or (presented[index].code xor token[index].code) } == 0
    }

    private suspend fun unauthorized(call: ApplicationCall) {
        call.respondJson(jsonObjectOf("error" to jsonObjectOf("message" to "Missing or wrong DevTools token")), HttpStatusCode.Unauthorized)
    }

    private fun parse(text: String): JsonElement? =
        try {
            Json.parseToJsonElement(text)
        } catch (error: Exception) {
            null
        }

    private fun isLoopback(origin: String): Boolean {
        val host =
            try {
                Url(origin).host
            } catch (error: Exception) {
                return false
            }
        return host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]"
    }
}

private suspend fun ApplicationCall.respondJson(
    value: JsonElement,
    status: HttpStatusCode = HttpStatusCode.OK,
) {
    respondText(value.toString(), ContentType.Application.Json, status)
}
