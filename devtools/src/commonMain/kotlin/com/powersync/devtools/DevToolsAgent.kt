package com.powersync.devtools

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Severity
import com.powersync.ExperimentalCheckpointRequestsApi
import com.powersync.PowerSyncDatabase
import com.powersync.bucket.StreamPriority
import com.powersync.db.SqlCursor
import com.powersync.internal.devToolsAddLogWriter
import com.powersync.internal.devToolsCode
import com.powersync.internal.devToolsCredentials
import com.powersync.internal.devToolsDiagnostics
import com.powersync.internal.devToolsPriority
import com.powersync.internal.devToolsReconnect
import com.powersync.internal.devToolsSchema
import com.powersync.internal.devToolsSyncOptions
import com.powersync.internal.devToolsValue
import com.powersync.sync.ProgressWithOperations
import com.powersync.sync.SyncStatusData
import com.powersync.sync.SyncStreamStatus
import com.powersync.sync.SyncStreamSubscription
import com.powersync.utils.JsonParam
import com.powersync.utils.toJsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * Serves one database to the DevTools page and to agents: the Kotlin side of the diagnostics
 * protocol (`SdkIntegration` and the event shapes in `@powersync/diagnostics-core`).
 */
internal class DevToolsAgent(
    private val database: PowerSyncDatabase,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()

    private val subscribers = mutableMapOf<Int, EventSubscriber>()
    private var nextSubscriberId = 1

    /**
     * The latest snapshot of each replayed event type, sent to every new subscriber.
     */
    private val snapshots = mutableMapOf<String, JsonElement>()

    /**
     * Per-bucket total operation counts from the core diagnostics events.
     */
    private val bucketTargets = mutableMapOf<String, Int>()
    private val streamSubscriptions = mutableMapOf<String, SyncStreamSubscription>()

    /**
     * The latest SDK log lines with their sequence numbers, replayed to new subscribers.
     */
    private val recentLogs = ArrayDeque<Pair<Int, JsonElement>>()
    private var nextLogSequence = 1
    private var removeLogWriter: (() -> Unit)? = null

    // One channel keeps the log lines in the order they were written.
    private val logRecords = Channel<JsonElement>(Channel.UNLIMITED)

    /**
     * Receives the SDK's log lines next to the app's own log writers.
     */
    internal val logCollector = LogCollector { logRecords.trySend(it) }

    fun start() {
        scope.launch {
            database.currentStatus.asFlow().collect { statusChanged(it) }
        }
        scope.launch {
            database.onChange(setOf("ps_buckets", "ps_oplog", "ps_crud")).collect {
                pushBuckets()
                pushUploadQueue()
            }
        }
        scope.launch {
            database.devToolsDiagnostics.collect { coreEvent(it) }
        }

        removeLogWriter = database.devToolsAddLogWriter(logCollector)
        scope.launch {
            for (record in logRecords) addLog(record)
        }
    }

    suspend fun stop() {
        removeLogWriter?.invoke()
        removeLogWriter = null
        scope.cancel()
        val subscriptions =
            mutex.withLock {
                subscribers.values.forEach { it.close() }
                subscribers.clear()
                streamSubscriptions.values.toList().also { streamSubscriptions.clear() }
            }
        for (subscription in subscriptions) {
            attempt { subscription.unsubscribe() }
        }
    }

    // Events

    /**
     * Sends the latest snapshots and the recent log lines, then every new event.
     *
     * Log events carry their sequence number as the event id. A browser that reconnects sends the
     * last one it received ([lastLogSequence]), so it only gets the lines it missed.
     */
    suspend fun subscribe(
        subscriber: EventSubscriber,
        lastLogSequence: Int? = null,
    ): Int =
        mutex.withLock {
            val id = nextSubscriberId++
            subscribers[id] = subscriber
            for (type in listOf("status", "streams", "buckets", "uploadQueue")) {
                snapshots[type]?.let { subscriber.send(event(type, it)) }
            }
            val missed = recentLogs.filter { it.first > (lastLogSequence ?: 0) }
            if (missed.isNotEmpty()) {
                subscriber.send(event("newLogs", JsonArray(missed.map { it.second })), id = missed.last().first)
            }
            id
        }

    suspend fun unsubscribe(id: Int) {
        mutex.withLock { subscribers.remove(id) }
    }

    suspend fun latest(type: String): JsonElement = mutex.withLock { snapshots[type] ?: JsonNull }

    private suspend fun addLog(record: JsonElement) {
        mutex.withLock {
            val sequence = nextLogSequence++
            recentLogs.addLast(sequence to record)
            if (recentLogs.size > RECENT_LOG_LIMIT) recentLogs.removeFirst()
            val event = event("newLogs", JsonArray(listOf(record)))
            subscribers.values.forEach { it.send(event, id = sequence) }
        }
    }

    private suspend fun emit(
        type: String,
        payload: JsonElement,
    ) {
        mutex.withLock {
            if (type != "newLogs" && type != "core") {
                snapshots[type] = payload
            }
            val event = event(type, payload)
            subscribers.values.forEach { it.send(event) }
        }
    }

    private suspend fun statusChanged(status: SyncStatusData) {
        emit("status", syncState(status))
        emit("streams", JsonArray(status.syncStreams.orEmpty().map(::streamState)))
        pushUploadQueue()
        pushBuckets()
    }

    private suspend fun coreEvent(event: JsonElement) {
        emit("core", event)
        val changes = event["BucketStateChange"]["changes"].arrayValue ?: return
        mutex.withLock {
            for (change in changes) {
                val name = change["name"].stringValue ?: continue
                val target = (change["progress"]["target_count"] as? JsonPrimitive)?.intOrNull ?: continue
                bucketTargets[name] = target
            }
        }
        pushBuckets()
    }

    private suspend fun pushUploadQueue() {
        val row =
            attempt {
                database.get("SELECT count(*), sum(length(data)) FROM ps_crud") { cursor ->
                    (cursor.getLong(0) ?: 0L) to cursor.getLong(1)
                }
            } ?: return
        emit("uploadQueue", jsonObjectOf("count" to row.first, "size" to row.second))
    }

    private suspend fun pushBuckets() {
        val downloading = database.currentStatus.downloading
        val rows =
            attempt {
                database.getAll(
                    "SELECT name, count_at_last + count_since_last, downloaded_size, last_op FROM ps_buckets ORDER BY name",
                ) { cursor ->
                    BucketRow(cursor.getString(0) ?: "", cursor.getLong(1) ?: 0L, cursor.getLong(2), cursor.getString(3))
                }
            } ?: return
        val targets = mutex.withLock { bucketTargets.toMap() }
        emit(
            "buckets",
            JsonArray(
                rows.map { row ->
                    jsonObjectOf(
                        "name" to row.name,
                        "downloadedOperations" to row.downloadedOperations,
                        "totalOperations" to targets[row.name],
                        "downloadedSize" to row.downloadedSize,
                        "lastOp" to row.lastOp,
                        "downloading" to downloading,
                    )
                },
            ),
        )
    }

    // SdkIntegration

    /**
     * Runs any SQL. Plain reads use a read connection; everything else runs on the write connection.
     */
    suspend fun runQuery(
        sql: String,
        params: List<JsonElement>,
    ): JsonElement {
        val parameters = params.map { it.toSqlParameter() }
        val mapper = { cursor: SqlCursor ->
            val indices = 0 until cursor.columnCount
            indices.map { cursor.columnName(it) ?: "" } to indices.map { cursor.devToolsValue(it).toJson() }
        }
        val rows =
            if (READ_QUERY.containsMatchIn(sql)) {
                database.getAll(sql, parameters, mapper)
            } else {
                database.writeLock { context -> context.getAll(sql, parameters, mapper) }
            }
        return jsonObjectOf(
            "columns" to rows.firstOrNull()?.first.orEmpty(),
            "rows" to rows.map { JsonArray(it.second) },
        )
    }

    fun getSchema(): JsonElement = database.devToolsSchema() ?: JsonNull

    suspend fun getInfo(includeToken: Boolean): JsonElement {
        val credentials = database.devToolsCredentials()
        val clientId = attempt { database.get("SELECT powersync_client_id()") { it.getString(0) ?: "" } }
        val version = attempt { database.getPowerSyncVersion() }
        val path =
            attempt {
                database.getOptional("SELECT file FROM pragma_database_list WHERE name = 'main'") { it.getString(0) ?: "" }
            }?.takeIf { it.isNotEmpty() }
        val info =
            mutableMapOf(
                "endpoint" to credentials?.endpoint.toJson(),
                "token" to (if (includeToken) credentials?.token else null).toJson(),
                "clientId" to clientId.toJson(),
                "connectionMethod" to JsonPrimitive("http"),
                "params" to (database.devToolsSyncOptions?.params?.toJsonObject() ?: JsonNull),
                "connected" to JsonPrimitive(database.currentStatus.connected),
                "sqliteCoreVersion" to version.toJson(),
                "sdk" to JsonPrimitive("powersync-kotlin"),
                "databasePath" to path.toJson(),
            )
        if (!includeToken) {
            info["userId"] = credentials?.token?.let(::jwtSubject).toJson()
        }
        return JsonObject(info)
    }

    @OptIn(ExperimentalCheckpointRequestsApi::class)
    suspend fun action(
        name: String,
        args: JsonElement?,
    ) {
        when (name) {
            "disconnect" -> {
                database.disconnect()
            }

            "reconnect" -> {
                database.disconnect()
                database.devToolsReconnect()
            }

            "clearData" -> {
                database.disconnectAndClear()
                database.devToolsReconnect()
            }

            "requestCheckpoint" -> {
                val checkpoint = database.requestCheckpoint()
                withTimeout(120.seconds) { checkpoint.waitForSync() }
            }

            "subscribeStream" -> {
                val streamName = args["name"].stringValue ?: throw DevToolsException("subscribeStream needs args.name")
                val params = args["params"].objectValue
                val subscription =
                    database
                        .syncStream(streamName, params?.mapValues { JsonParam.JsonElement(it.value) })
                        .subscribe(
                            ttl = args["ttl"].doubleValue?.seconds,
                            priority = args["priority"].intValue?.let(::StreamPriority),
                        )
                mutex.withLock { streamSubscriptions[streamKey(streamName, params)] = subscription }
            }

            "unsubscribeStream" -> {
                val streamName = args["name"].stringValue ?: throw DevToolsException("unsubscribeStream needs args.name")
                val key = streamKey(streamName, args["params"].objectValue)
                mutex.withLock { streamSubscriptions.remove(key) }?.unsubscribe()
            }

            else -> {
                throw DevToolsException("Unknown action: $name")
            }
        }
    }

    private class BucketRow(
        val name: String,
        val downloadedOperations: Long,
        val downloadedSize: Long?,
        val lastOp: String?,
    )

    internal companion object {
        private const val RECENT_LOG_LIMIT = 64
        private val READ_QUERY = Regex("""^\s*(select|explain)\b""", RegexOption.IGNORE_CASE)

        private fun event(
            type: String,
            payload: JsonElement,
        ): JsonElement = jsonObjectOf("type" to type, "payload" to payload)

        private fun syncState(status: SyncStatusData): JsonElement =
            jsonObjectOf(
                "connected" to status.connected,
                "connecting" to status.connecting,
                "downloading" to status.downloading,
                "uploading" to status.uploading,
                "hasSynced" to status.hasSynced,
                "lastSyncedAt" to status.lastSyncedAt,
                "downloadProgress" to status.downloadProgress?.let(::progress),
                "priorities" to
                    status.priorityStatusEntries.map { entry ->
                        jsonObjectOf(
                            "priority" to entry.priority.devToolsCode,
                            "lastSyncedAt" to entry.lastSyncedAt,
                            "hasSynced" to entry.hasSynced,
                        )
                    },
                "downloadError" to status.downloadError?.let(::errorText),
                "uploadError" to status.uploadError?.let(::errorText),
            )

        private fun streamState(stream: SyncStreamStatus): JsonElement {
            val subscription = stream.subscription
            return jsonObjectOf(
                "name" to subscription.name,
                "priority" to stream.devToolsPriority?.devToolsCode,
                "active" to subscription.active,
                "autoSubscribed" to subscription.isDefault,
                "explicitlySubscribed" to subscription.hasExplicitSubscription,
                "progress" to stream.progress?.let(::progress),
                "params" to subscription.parameters,
                "expiresAt" to subscription.expiresAt,
                "hasSynced" to subscription.hasSynced,
                "lastSyncedAt" to subscription.lastSyncedAt,
            )
        }

        private fun progress(progress: ProgressWithOperations): JsonElement =
            jsonObjectOf(
                "downloadedOperations" to progress.downloadedOperations,
                "totalOperations" to progress.totalOperations,
            )

        private fun errorText(error: Any): String = (error as? Throwable)?.message ?: error.toString()

        private fun streamKey(
            name: String,
            params: JsonObject?,
        ): String = name + "|" + (params ?: JsonNull).toString()

        /**
         * The `sub` claim of a JWT, without verifying it.
         */
        fun jwtSubject(token: String): String? {
            val parts = token.split(".")
            if (parts.size < 2) return null
            return try {
                val payload = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL).decode(parts[1])
                kotlinx.serialization.json.Json
                    .parseToJsonElement(payload.decodeToString())["sub"]
                    .stringValue
            } catch (error: Exception) {
                null
            }
        }
    }
}

/**
 * Runs [block] and returns null if it fails. Cancellation still propagates.
 */
internal suspend fun <T> attempt(block: suspend () -> T): T? =
    try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        null
    }

internal class DevToolsException(
    message: String,
) : Exception(message)

/**
 * One open event stream. The server writes the queued chunks to the response.
 */
internal class EventSubscriber {
    val chunks = Channel<String>(Channel.UNLIMITED)

    fun send(
        event: JsonElement,
        id: Int? = null,
    ) {
        val chunk =
            buildString {
                if (id != null) append("id: ").append(id).append('\n')
                append("data: ").append(event.toString()).append("\n\n")
            }
        chunks.trySend(chunk)
    }

    fun close() {
        chunks.close()
    }
}

/**
 * Collects SDK log lines next to the app's own log writers.
 */
internal class LogCollector(
    private val onRecord: (JsonElement) -> Unit,
) : LogWriter() {
    override fun log(
        severity: Severity,
        message: String,
        tag: String,
        throwable: Throwable?,
    ) {
        val level =
            when (severity) {
                Severity.Verbose, Severity.Debug -> "debug"
                Severity.Info -> "info"
                Severity.Warn -> "warn"
                Severity.Error, Severity.Assert -> "error"
            }
        val text = if (tag.isEmpty()) message else "[$tag] $message"
        onRecord(
            jsonObjectOf(
                "timestamp" to Clock.System.now().toEpochMilliseconds(),
                "level" to level,
                "message" to (if (throwable == null) text else "$text\n$throwable"),
            ),
        )
    }
}
