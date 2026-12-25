package com.powersync.internal

import co.touchlab.kermit.Severity
import com.powersync.PowerSyncDatabase
import com.powersync.bucket.StreamPriority
import com.powersync.build.LIBRARY_VERSION
import com.powersync.connectors.PowerSyncCredentials
import com.powersync.db.PowerSyncDatabaseImpl
import com.powersync.sync.SyncOptions
import com.powersync.sync.SyncStreamStatus
import com.powersync.utils.JsonUtil
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlin.time.Instant

// What PowerSync DevTools read from a database beyond the public API.

/**
 * The SDK version, which PowerSync DevTools report as their own version.
 */
@InternalPowerSyncAPI
public val devToolsLibraryVersion: String get() = LIBRARY_VERSION

private val PowerSyncDatabase.impl: PowerSyncDatabaseImpl? get() = this as? PowerSyncDatabaseImpl

/**
 * The schema the database currently uses, as the SQLite core receives it.
 */
@InternalPowerSyncAPI
public fun PowerSyncDatabase.devToolsSchema(): JsonElement? = impl?.let { JsonUtil.json.encodeToJsonElement(it.schema) }

/**
 * The options of the last `connect`, or null before the first one.
 */
@InternalPowerSyncAPI
public val PowerSyncDatabase.devToolsSyncOptions: SyncOptions? get() = impl?.lastConnection?.options

/**
 * The credentials that the sync client last used, or null while disconnected.
 */
@InternalPowerSyncAPI
public val PowerSyncDatabase.devToolsCredentials: PowerSyncCredentials? get() = impl?.currentCredentials

/**
 * Connects again with the arguments of the last `connect`.
 */
@InternalPowerSyncAPI
public suspend fun PowerSyncDatabase.devToolsReconnect() {
    impl?.reconnect()
}

/**
 * The core's diagnostics events, emitted while connected with [SyncOptions.diagnostics].
 */
@InternalPowerSyncAPI
public val PowerSyncDatabase.devToolsDiagnostics: Flow<JsonElement> get() = impl?.diagnostics ?: emptyFlow()

/**
 * The SDK's log lines. A new collector gets the latest lines first.
 */
@InternalPowerSyncAPI
public val PowerSyncDatabase.devToolsLogs: Flow<DevToolsLogRecord> get() = impl?.recentLogs?.records ?: emptyFlow()

/**
 * A log line the SDK wrote.
 */
@InternalPowerSyncAPI
public class DevToolsLogRecord(
    public val timestamp: Instant,
    public val severity: Severity,
    public val tag: String,
    public val message: String,
    public val throwable: Throwable?,
)

/**
 * The priority the sync service reported for this stream, or null before it has reported one.
 */
@InternalPowerSyncAPI
public val SyncStreamStatus.devToolsPriority: StreamPriority? get() = internal.priority
