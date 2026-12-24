package com.powersync.sync

import app.cash.turbine.turbineScope
import com.powersync.db.ColumnType
import com.powersync.internal.InternalPowerSyncAPI
import com.powersync.internal.devToolsCredentials
import com.powersync.internal.devToolsDiagnostics
import com.powersync.internal.devToolsReconnect
import com.powersync.internal.devToolsSyncOptions
import com.powersync.test.TestConnector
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
    fun `log lines reach the recent logs and the app's writers`() =
        databaseTest {
            database.logger.i { "first" }
            database.logger.i { "second" }

            val recent =
                database.recentLogs.records.replayCache
                    .map { it.message }
            ("first" in recent) shouldBe true
            ("second" in recent) shouldBe true
            // The app's own writers still get every line.
            logWriter.logs.any { it.message == "second" } shouldBe true
        }

    @Test
    fun `cursors report SQLite storage types`() =
        databaseTest {
            val types =
                database.get("SELECT 1, 1.5, 'text', x'0102', NULL") { cursor ->
                    (0 until 5).map { cursor.getType(it) }
                }

            types shouldBe listOf(ColumnType.INTEGER, ColumnType.FLOAT, ColumnType.TEXT, ColumnType.BLOB, ColumnType.NULL)
        }

    @Test
    fun `exposes the credentials of the active connection`() =
        databaseTest {
            database.devToolsCredentials shouldBe null
            turbineScope(timeout = 10.0.seconds) {
                val status = database.currentStatus.asFlow().testIn(this)
                database.connect(connector, options = getOptions())
                status.waitFor { it.connected }
                status.cancelAndIgnoreRemainingEvents()
            }
            database.devToolsCredentials shouldBe TestConnector.testCredentials

            database.disconnect()
            database.devToolsCredentials shouldBe null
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
