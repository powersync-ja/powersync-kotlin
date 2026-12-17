package com.powersync.sync

import app.cash.turbine.turbineScope
import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Severity
import com.powersync.internal.InternalPowerSyncAPI
import com.powersync.internal.devToolsAddLogWriter
import com.powersync.internal.devToolsDiagnostics
import com.powersync.internal.devToolsReconnect
import com.powersync.internal.devToolsSyncOptions
import com.powersync.internal.devToolsValue
import com.powersync.testutils.BucketChecksum
import com.powersync.testutils.Checkpoint
import com.powersync.testutils.SyncLine
import com.powersync.testutils.databaseTest
import com.powersync.testutils.waitFor
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

@OptIn(InternalPowerSyncAPI::class)
class DevToolsSupportTest : AbstractSyncTest() {
    @Test
    fun `added log writers receive SDK log lines until removed`() =
        databaseTest {
            val messages = mutableListOf<String>()
            val writer =
                object : LogWriter() {
                    override fun log(
                        severity: Severity,
                        message: String,
                        tag: String,
                        throwable: Throwable?,
                    ) {
                        messages += message
                    }
                }

            val remove = database.devToolsAddLogWriter(writer)
            database.logger.i { "first" }
            remove()
            database.logger.i { "second" }

            ("first" in messages) shouldBe true
            ("second" in messages) shouldBe false
            // The app's own writers still get every line.
            logWriter.logs.any { it.message == "second" } shouldBe true
        }

    @Test
    fun `cursor values keep their SQLite storage types`() =
        databaseTest {
            val values =
                database.get("SELECT 1, 1.5, 'text', x'0102', NULL") { cursor ->
                    (0 until 5).map { cursor.devToolsValue(it) }
                }

            values[0] shouldBe 1L
            values[1] shouldBe 1.5
            values[2] shouldBe "text"
            (values[3] as ByteArray).toList() shouldBe listOf<Byte>(1, 2)
            values[4] shouldBe null
        }

    @Test
    fun `emits core diagnostics events when connected with diagnostics`() =
        databaseTest {
            turbineScope(timeout = 10.0.seconds) {
                val events = database.devToolsDiagnostics.testIn(this)
                val status = database.currentStatus.asFlow().testIn(this)

                database.connect(connector, options = getOptions().copy(diagnostics = true))
                status.waitFor { it.connected }
                syncLines.send(
                    SyncLine.FullCheckpoint(
                        Checkpoint(lastOpId = "1", checksums = listOf(BucketChecksum(bucket = "bkt", checksum = 0))),
                    ),
                )

                events
                    .awaitItem()
                    .jsonObject.keys
                    .isNotEmpty() shouldBe true
                events.cancelAndIgnoreRemainingEvents()
                status.cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun `reconnects with the options of the last connect`() =
        databaseTest {
            val options = getOptions().copy(appMetadata = mapOf("app" to "test"))
            database.connect(connector, options = options)
            database.devToolsSyncOptions shouldBe options

            database.disconnect()
            turbineScope(timeout = 10.0.seconds) {
                val status = database.currentStatus.asFlow().testIn(this)
                database.devToolsReconnect()
                status.waitFor { it.connected }
                status.cancelAndIgnoreRemainingEvents()
            }
            database.devToolsSyncOptions shouldBe options
        }
}
