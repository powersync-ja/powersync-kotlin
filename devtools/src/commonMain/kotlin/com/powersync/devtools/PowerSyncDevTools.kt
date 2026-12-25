package com.powersync.devtools

import com.powersync.PowerSyncDatabase
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.auth.AuthScheme
import io.ktor.http.auth.HttpAuthHeader
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.bearer
import io.ktor.server.auth.parseAuthorizationHeader
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.statuspages.StatusPages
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * The hosted DevTools page for protocol version 1.
 */
public const val DEFAULT_DEVTOOLS_PAGE_BASE_URL: String = "https://powersync-ja.github.io/powersync-js/devtools/v1/"

/**
 * How to reach a running PowerSync DevTools server.
 */
public data class DevToolsCredentials(
    /**
     * The DevTools page, including the token.
     */
    val url: String,
    /**
     * The MCP endpoint. Send the token as `Authorization: Bearer <token>`.
     */
    val mcpUrl: String,
    /**
     * The secret that every request must send.
     */
    val token: String,
)

/**
 * Starts PowerSync DevTools for [database] in this scope and prints the page URL. DevTools is a
 * small server on the device's loopback interface that serves the DevTools page and MCP tools for
 * coding agents. It runs until this scope is cancelled.
 *
 * ```kotlin
 * lifecycleScope.launch {
 *     val devTools = launchPowerSyncDevTools(database)
 * }
 * ```
 *
 * The server starts in every build, so call this in development builds only. To keep this library
 * out of an Android release build, add it with `debugImplementation` and call this function from a
 * debug-only source set.
 *
 * The server serves a short HTML page that loads the page's script and stylesheet from
 * [pageBaseUrl]. The page has the server's own origin, so browsers neither block its calls to the
 * app nor ask for permission. Change [pageBaseUrl] only to test another build of the page.
 *
 * The page and MCP endpoint are reachable from the same machine only. For an Android emulator or
 * device, forward the port with `adb forward tcp:<port> tcp:<port>`. [port] 0 picks a free port.
 *
 * [token] is the secret that every request must send. By default it is random and changes on every
 * start. Pass a fixed token to keep a coding agent's MCP configuration working across restarts. It
 * must have at least 16 letters and digits.
 *
 * This library has no target for a physical Apple Watch, which blocks the network listener that
 * the server needs. The watchOS simulator allows it.
 *
 * @throws IllegalArgumentException if [token] is shorter than 16 characters or has characters
 * other than ASCII letters and digits.
 */
public suspend fun CoroutineScope.launchPowerSyncDevTools(
    database: PowerSyncDatabase,
    port: Int = 0,
    token: String? = null,
    pageBaseUrl: String = DEFAULT_DEVTOOLS_PAGE_BASE_URL,
): DevToolsCredentials {
    require(token == null || isValidToken(token)) { "The DevTools token needs at least 16 letters and digits." }
    val started = CompletableDeferred<DevToolsCredentials>()
    val server =
        launch {
            try {
                serveDevTools(database, port, token ?: randomToken(), pageBaseUrl, started)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                // A failure before the server is up goes to the caller. A later one stops DevTools
                // without failing the app's scope.
                started.completeExceptionally(error)
            }
        }
    return try {
        started.await()
    } catch (error: CancellationException) {
        server.cancel()
        throw error
    }
}

/**
 * Runs the server until the calling coroutine is cancelled. Completes [started] once the port is
 * bound.
 */
private suspend fun serveDevTools(
    database: PowerSyncDatabase,
    port: Int,
    token: String,
    pageBaseUrl: String,
    started: CompletableDeferred<DevToolsCredentials>,
): Nothing =
    coroutineScope {
        val agent = DevToolsAgent(database)
        val router = Router(agent, token, shellPage(pageBaseUrl))
        val server = embeddedServer(CIO, port = port, host = "127.0.0.1") { router.install(this) }
        try {
            val boundPort =
                try {
                    server.startSuspend(wait = false)
                    server.engine
                        .resolvedConnectors()
                        .first()
                        .port
                } catch (error: Throwable) {
                    currentCoroutineContext().ensureActive()
                    throw error
                }
            launch { agent.run() }

            val base = "http://127.0.0.1:$boundPort"
            val credentials = DevToolsCredentials(url = "$base/#token=$token", mcpUrl = "$base/__mcp", token = token)
            println("PowerSync DevTools: ${credentials.url}")
            println("PowerSync DevTools MCP: ${credentials.mcpUrl} (header Authorization: Bearer $token)")
            started.complete(credentials)
            awaitCancellation()
        } finally {
            withContext(NonCancellable) { server.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 1000) }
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
private const val AUTH_PROVIDER = "devtools-token"

/**
 * The principal of a request that sent the right token.
 */
private object DevToolsPrincipal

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

        application.install(Authentication) {
            bearer(AUTH_PROVIDER) {
                // The page's event stream cannot set headers, so it sends the token as a query
                // parameter.
                authHeader { call ->
                    call.request.parseAuthorizationHeader()
                        ?: call.request.queryParameters["token"]?.let { HttpAuthHeader.Single(AuthScheme.Bearer, it) }
                }
                authenticate { credential -> if (matchesToken(credential.token)) DevToolsPrincipal else null }
            }
        }

        // The page reads the error message from the body.
        application.install(StatusPages) {
            status(HttpStatusCode.Unauthorized) { call, status ->
                call.respondJson(jsonObjectOf("error" to jsonObjectOf("message" to "Missing or wrong DevTools token")), status)
            }
        }

        application.routing {
            get("/__powersync/host.json") {
                call.respondJson(jsonObjectOf("protocol" to 1, "sdk" to "kotlin"))
            }
            authenticate(AUTH_PROVIDER) {
                post("/__powersync/rpc") { rpc(call) }
                get("/__powersync/events") { events(call) }
                post("/__mcp") { mcp(call) }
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

    private fun matchesToken(presented: String): Boolean {
        if (presented.length != token.length) return false
        // Compares every character, so the time taken does not reveal the token.
        return presented.indices.fold(0) { difference, index -> difference or (presented[index].code xor token[index].code) } == 0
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
