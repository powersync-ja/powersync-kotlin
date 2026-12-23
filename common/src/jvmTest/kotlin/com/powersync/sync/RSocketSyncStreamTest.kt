package com.powersync.sync

import com.powersync.bucket.PowerSyncControlArguments
import com.powersync.connectors.PowerSyncCredentials
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.rsocket.kotlin.RSocketRequestHandler
import io.rsocket.kotlin.ktor.server.RSocketSupport
import io.rsocket.kotlin.ktor.server.rSocket
import io.rsocket.kotlin.payload.Payload
import io.rsocket.kotlin.payload.buildPayload
import io.rsocket.kotlin.payload.data
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import io.ktor.server.websocket.WebSockets as ServerWebSockets

class RSocketSyncStreamTest {
    @Test
    fun closesConnectionWhenStreamCompletes() =
        syncStreamTest(
            response = flow { emit(line()) },
        ) { stream ->
            val received = stream.toList()

            received shouldHaveSize 3
            received.last() shouldBe PowerSyncControlArguments.ResponseStreamEnd
        }

    @Test
    fun closesConnectionWhenStreamFails() =
        syncStreamTest(
            response = flow { throw CancellationException("expected failure") },
        ) { stream ->
            assertFailsWith<Throwable> { stream.collect() }
        }

    @Test
    fun closesConnectionWhenCollectorIsCancelled() =
        syncStreamTest(
            response =
                flow {
                    emit(line())
                    awaitCancellation()
                },
        ) { stream ->
            val receivedLine = CompletableDeferred<Unit>()
            val collector = launch { stream.onEach { receivedLine.complete(Unit) }.collect() }

            receivedLine.await()
            collector.cancelAndJoin()
        }

    private fun line(): Payload = buildPayload { data("{}") }

    private fun syncStreamTest(
        response: Flow<Payload>,
        body: suspend CoroutineScope.(Flow<PowerSyncControlArguments>) -> Unit,
    ) = runBlocking {
        val connectionClosed = CompletableDeferred<Unit>()
        val server =
            embeddedServer(CIO, port = 0, host = "127.0.0.1") {
                install(ServerWebSockets)
                install(RSocketSupport)
                routing {
                    rSocket("sync/stream") {
                        requester.coroutineContext.job.invokeOnCompletion { connectionClosed.complete(Unit) }

                        RSocketRequestHandler {
                            requestStream {
                                it.close()
                                response
                            }
                        }
                    }
                }
            }.startSuspend()
        val client = HttpClient(OkHttp) { install(WebSockets) }

        try {
            val port =
                server.engine
                    .resolvedConnectors()
                    .first()
                    .port
            val stream =
                client.rSocketSyncStream(
                    userAgent = "test",
                    req = JsonObject(emptyMap()),
                    credentials = PowerSyncCredentials(endpoint = "http://127.0.0.1:$port", token = "token"),
                )

            withTimeout(30.seconds) {
                body(stream)
                connectionClosed.await()
            }
        } finally {
            client.close()
            server.stopSuspend()
        }
    }
}
