package com.powersync.internal

import co.touchlab.kermit.LogWriter
import com.powersync.PowerSyncDatabase
import com.powersync.bucket.StreamPriority
import com.powersync.build.LIBRARY_VERSION
import com.powersync.connectors.PowerSyncCredentials
import com.powersync.db.PowerSyncDatabaseImpl
import com.powersync.db.SqlCursor
import com.powersync.db.StatementBasedCursor
import com.powersync.sync.SyncOptions
import com.powersync.sync.SyncStreamStatus
import com.powersync.utils.JsonUtil
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.encodeToJsonElement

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
public val PowerSyncDatabase.devToolsSyncOptions: SyncOptions? get() = impl?.lastConnection?.value?.options

/**
 * The credentials of the last connection, from the connector's cache when it has them.
 */
@InternalPowerSyncAPI
public suspend fun PowerSyncDatabase.devToolsCredentials(): PowerSyncCredentials? = impl?.lastCredentials()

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
 * Adds [writer] next to the app's own log writers. Returns a function that removes it.
 */
@InternalPowerSyncAPI
public fun PowerSyncDatabase.devToolsAddLogWriter(writer: LogWriter): () -> Unit {
    val writers = impl?.extraLogWriters ?: return {}
    writers.update { it + writer }
    return { writers.update { current -> current.filter { it !== writer } } }
}

/**
 * The priority number, where 0 is the highest priority.
 */
@InternalPowerSyncAPI
public val StreamPriority.devToolsCode: Int get() = code

/**
 * The priority the sync service reported for this stream, or null before it has reported one.
 */
@InternalPowerSyncAPI
public val SyncStreamStatus.devToolsPriority: StreamPriority? get() = internal.priority

/**
 * The value at [index] with its SQLite storage type: [Long], [Double], [String], [ByteArray], or
 * null.
 */
@InternalPowerSyncAPI
public fun SqlCursor.devToolsValue(index: Int): Any? = if (this is StatementBasedCursor) getTypedValue(index) else getString(index)
