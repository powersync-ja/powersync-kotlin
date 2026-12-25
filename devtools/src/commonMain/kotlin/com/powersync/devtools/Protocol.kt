package com.powersync.devtools

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement

// The data that the DevTools page reads. These types must match the shapes of the diagnostics
// protocol in the JavaScript SDK:
// https://github.com/powersync-ja/powersync-js/blob/main/tools/diagnostics-core/src/shapes.ts

/**
 * Writes nulls, because the page expects every field to be present.
 */
internal val protocolJson = Json { encodeDefaults = true }

internal inline fun <reified T> T.toProtocolJson(): JsonElement = protocolJson.encodeToJsonElement(this)

/**
 * The event types of the event stream (`SdkEvent` in `integration.ts`).
 */
@Serializable
internal enum class EventType {
    @SerialName("status")
    STATUS,

    @SerialName("streams")
    STREAMS,

    @SerialName("buckets")
    BUCKETS,

    @SerialName("uploadQueue")
    UPLOAD_QUEUE,

    @SerialName("newLogs")
    NEW_LOGS,

    @SerialName("core")
    CORE,
    ;

    /**
     * Whether a new subscriber gets the latest event of this type first.
     */
    val isReplayed: Boolean get() = this != NEW_LOGS && this != CORE
}

/**
 * One event on the event stream (`SdkEvent` in `integration.ts`).
 */
@Serializable
internal data class ProtocolEvent(
    val type: EventType,
    val payload: JsonElement,
)

/**
 * `ProgressState`
 */
@Serializable
internal data class ProgressState(
    val downloadedOperations: Int,
    val totalOperations: Int,
)

/**
 * `PriorityState`
 */
@Serializable
internal data class PriorityState(
    val priority: Int,
    val lastSyncedAt: Long?,
    val hasSynced: Boolean?,
)

/**
 * `SyncState`
 */
@Serializable
internal data class SyncState(
    val connected: Boolean,
    val connecting: Boolean,
    val downloading: Boolean,
    val uploading: Boolean,
    val hasSynced: Boolean?,
    val lastSyncedAt: Long?,
    val downloadProgress: ProgressState?,
    val priorities: List<PriorityState>,
    val downloadError: String?,
    val uploadError: String?,
)

/**
 * `StreamState`
 */
@Serializable
internal data class StreamState(
    val name: String?,
    val priority: Int?,
    val active: Boolean,
    val autoSubscribed: Boolean,
    val explicitlySubscribed: Boolean,
    val progress: ProgressState?,
    val params: JsonElement?,
    val expiresAt: Long?,
    val hasSynced: Boolean,
    val lastSyncedAt: Long?,
)

/**
 * `BucketState`
 */
@Serializable
internal data class BucketState(
    val name: String,
    val downloadedOperations: Long,
    val totalOperations: Int?,
    val downloadedSize: Long?,
    val lastOp: String?,
    val downloading: Boolean,
)

/**
 * `UploadQueueState`
 */
@Serializable
internal data class UploadQueueState(
    val count: Long,
    val size: Long?,
)

/**
 * `LogRecord`
 */
@Serializable
internal data class LogRecord(
    val timestamp: Long,
    val level: String,
    val message: String,
)

/**
 * `ProtocolInfo`. [token] is for the page, and [userId] is for agents, which do not get the token.
 */
@Serializable
internal data class ProtocolInfo(
    val endpoint: String?,
    val token: String?,
    val clientId: String?,
    val connectionMethod: String?,
    val params: JsonObject?,
    val connected: Boolean,
    val sqliteCoreVersion: String?,
    val sdk: String?,
    val databasePath: String?,
    val userId: String? = null,
)

/**
 * `QueryResult`. The rows are dynamic, so each value stays a [JsonElement].
 */
@Serializable
internal data class QueryResult(
    val columns: List<String>,
    val rows: List<List<JsonElement>>,
)
