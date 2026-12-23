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
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.send
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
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
            response = payloadFrame(flags = NEXT or COMPLETE),
        ) { stream ->
            val received = stream.toList()

            received shouldHaveSize 3
            received.last() shouldBe PowerSyncControlArguments.ResponseStreamEnd
        }

    @Test
    fun closesConnectionWhenStreamFails() =
        syncStreamTest(
            response = applicationErrorFrame(),
        ) { stream ->
            assertFailsWith<Throwable> { stream.collect() }
        }

    @Test
    fun closesConnectionWhenCollectorIsCancelled() =
        syncStreamTest(
            response = payloadFrame(flags = NEXT),
        ) { stream ->
            val receivedLine = CompletableDeferred<Unit>()
            val collector = launch { stream.onEach { receivedLine.complete(Unit) }.collect() }

            receivedLine.await()
            collector.cancelAndJoin()
        }

    private fun payloadFrame(flags: Int) = frame(PAYLOAD, flags, "{}".encodeToByteArray())

    private fun applicationErrorFrame() =
        frame(ERROR, flags = 0, byteArrayOf(0, 0, 0x02, 0x01) + "expected failure".encodeToByteArray())

    private fun frame(
        type: Int,
        flags: Int,
        content: ByteArray,
    ) = byteArrayOf(0, 0, 0, STREAM_ID, (type shl 2).toByte(), flags.toByte()) + content

    private fun syncStreamTest(
        response: ByteArray,
        body: suspend CoroutineScope.(Flow<PowerSyncControlArguments>) -> Unit,
    ) = runBlocking {
        val connectionClosed = CompletableDeferred<Unit>()
        val server =
            embeddedServer(CIO, port = 0, host = "127.0.0.1") {
                install(ServerWebSockets)
                routing {
                    webSocket("sync/stream") {
                        try {
                            repeat(2) { incoming.receive() }
                            send(response)
                            incoming.consumeEach { }
                        } finally {
                            connectionClosed.complete(Unit)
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

    private companion object {
        const val STREAM_ID: Byte = 1
        const val PAYLOAD = 0x0A
        const val ERROR = 0x0B
        const val NEXT = 0x20
        const val COMPLETE = 0x40
    }
}
