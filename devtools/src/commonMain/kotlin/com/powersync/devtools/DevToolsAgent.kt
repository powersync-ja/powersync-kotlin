package com.powersync.devtools

import co.touchlab.kermit.Severity
import com.powersync.ExperimentalCheckpointRequestsApi
import com.powersync.PowerSyncDatabase
import com.powersync.bucket.StreamPriority
import com.powersync.db.ColumnType
import com.powersync.db.SqlCursor
import com.powersync.internal.DevToolsLogRecord
import com.powersync.internal.devToolsCredentials
import com.powersync.internal.devToolsDiagnostics
import com.powersync.internal.devToolsLogs
import com.powersync.internal.devToolsPriority
import com.powersync.internal.devToolsReconnect
import com.powersync.internal.devToolsSchema
import com.powersync.internal.devToolsSyncOptions
import com.powersync.sync.ProgressWithOperations
import com.powersync.sync.SyncStatusData
import com.powersync.sync.SyncStreamStatus
import com.powersync.sync.SyncStreamSubscription
import com.powersync.utils.JsonParam
import com.powersync.utils.toJsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlin.io.encoding.Base64
import kotlin.time.Duration.Companion.seconds

/**
 * Serves one database to the DevTools page and to agents: the Kotlin side of the diagnostics
 * protocol (`SdkIntegration` in `@powersync/diagnostics-core`).
 */
internal class DevToolsAgent(
    private val database: PowerSyncDatabase,
    private val logs: Flow<DevToolsLogRecord> = database.devToolsLogs,
) {
    private val mutex = Mutex()

    private val subscribers = mutableMapOf<Int, EventSubscriber>()
    private var nextSubscriberId = 1

    /**
     * The latest event of each replayed type, sent to every new subscriber.
     */
    private val snapshots = mutableMapOf<EventType, JsonElement>()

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

    /**
     * Follows the database until the calling coroutine is cancelled, then closes every event
     * stream and removes the stream subscriptions that DevTools added.
     */
    suspend fun run(): Nothing {
        try {
            coroutineScope {
                launch { database.currentStatus.asFlow().collect { statusChanged(it) } }
                launch {
                    database.onChange(setOf("ps_buckets", "ps_oplog", "ps_crud")).collect {
                        pushBuckets()
                        pushUploadQueue()
                    }
                }
                launch { database.devToolsDiagnostics.collect { coreEvent(it) } }
                launch { logs.collect { addLog(logRecord(it)) } }
                awaitCancellation()
            }
        } finally {
            withContext(NonCancellable) { close() }
        }
    }

    private suspend fun close() {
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
            for (type in EventType.entries.filter { it.isReplayed }) {
                snapshots[type]?.let { subscriber.send(ProtocolEvent(type, it)) }
            }
            val missed = recentLogs.filter { it.first > (lastLogSequence ?: 0) }
            if (missed.isNotEmpty()) {
                subscriber.send(ProtocolEvent(EventType.NEW_LOGS, JsonArray(missed.map { it.second })), id = missed.last().first)
            }
            id
        }

    suspend fun unsubscribe(id: Int) {
        mutex.withLock { subscribers.remove(id) }
    }

    suspend fun latest(type: EventType): JsonElement = mutex.withLock { snapshots[type] ?: JsonNull }

    private suspend fun addLog(record: LogRecord) {
        val payload = record.toProtocolJson()
        mutex.withLock {
            val sequence = nextLogSequence++
            recentLogs.addLast(sequence to payload)
            if (recentLogs.size > RECENT_LOG_LIMIT) recentLogs.removeFirst()
            val event = ProtocolEvent(EventType.NEW_LOGS, JsonArray(listOf(payload)))
            subscribers.values.forEach { it.send(event, id = sequence) }
        }
    }

    private suspend fun emit(
        type: EventType,
        payload: JsonElement,
    ) {
        mutex.withLock {
            if (type.isReplayed) {
                snapshots[type] = payload
            }
            val event = ProtocolEvent(type, payload)
            subscribers.values.forEach { it.send(event) }
        }
    }

    private suspend fun statusChanged(status: SyncStatusData) {
        emit(EventType.STATUS, syncState(status).toProtocolJson())
        emit(
            EventType.STREAMS,
            status.syncStreams
                .orEmpty()
                .map(::streamState)
                .toProtocolJson(),
        )
        pushUploadQueue()
        pushBuckets()
    }

    private suspend fun coreEvent(event: JsonElement) {
        emit(EventType.CORE, event)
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
        val queue =
            attempt {
                database.get("SELECT count(*), sum(length(data)) FROM ps_crud") { cursor ->
                    UploadQueueState(count = cursor.getLong(0) ?: 0L, size = cursor.getLong(1))
                }
            } ?: return
        emit(EventType.UPLOAD_QUEUE, queue.toProtocolJson())
    }

    private suspend fun pushBuckets() {
        val downloading = database.currentStatus.downloading
        val targets = mutex.withLock { bucketTargets.toMap() }
        val buckets =
            attempt {
                database.getAll(
                    "SELECT name, count_at_last + count_since_last, downloaded_size, last_op FROM ps_buckets ORDER BY name",
                ) { cursor ->
                    val name = cursor.getString(0) ?: ""
                    BucketState(
                        name = name,
                        downloadedOperations = cursor.getLong(1) ?: 0L,
                        totalOperations = targets[name],
                        downloadedSize = cursor.getLong(2),
                        lastOp = cursor.getString(3),
                        downloading = downloading,
                    )
                }
            } ?: return
        emit(EventType.BUCKETS, buckets.toProtocolJson())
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
            indices.map { cursor.columnName(it) ?: "" } to indices.map { cursor.jsonValue(it) }
        }
        val rows =
            if (READ_QUERY.containsMatchIn(sql)) {
                database.getAll(sql, parameters, mapper)
            } else {
                database.writeLock { context -> context.getAll(sql, parameters, mapper) }
            }
        return QueryResult(
            columns = rows.firstOrNull()?.first.orEmpty(),
            rows = rows.map { it.second },
        ).toProtocolJson()
    }

    fun getSchema(): JsonElement = database.devToolsSchema() ?: JsonNull

    suspend fun getInfo(includeToken: Boolean): JsonElement {
        val credentials = database.devToolsCredentials
        val clientId = attempt { database.get("SELECT powersync_client_id()") { it.getString(0) ?: "" } }
        val version = attempt { database.getPowerSyncVersion() }
        val path =
            attempt {
                database.getOptional("SELECT file FROM pragma_database_list WHERE name = 'main'") { it.getString(0) ?: "" }
            }?.takeIf { it.isNotEmpty() }
        return ProtocolInfo(
            endpoint = credentials?.endpoint,
            token = if (includeToken) credentials?.token else null,
            clientId = clientId,
            connectionMethod = "http",
            params = database.devToolsSyncOptions?.params?.toJsonObject(),
            connected = database.currentStatus.connected,
            sqliteCoreVersion = version,
            sdk = "powersync-kotlin",
            databasePath = path,
            userId = if (includeToken) null else credentials?.token?.let(::jwtSubject),
        ).toProtocolJson()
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

    internal companion object {
        private const val RECENT_LOG_LIMIT = 64
        private val READ_QUERY = Regex("""^\s*(select|explain)\b""", RegexOption.IGNORE_CASE)

        private fun syncState(status: SyncStatusData): SyncState =
            SyncState(
                connected = status.connected,
                connecting = status.connecting,
                downloading = status.downloading,
                uploading = status.uploading,
                hasSynced = status.hasSynced,
                lastSyncedAt = status.lastSyncedAt?.toEpochMilliseconds(),
                downloadProgress = status.downloadProgress?.let(::progress),
                priorities =
                    status.priorityStatusEntries.map { entry ->
                        PriorityState(
                            priority = entry.priority.priorityCode,
                            lastSyncedAt = entry.lastSyncedAt?.toEpochMilliseconds(),
                            hasSynced = entry.hasSynced,
                        )
                    },
                downloadError = status.downloadError?.let(::errorText),
                uploadError = status.uploadError?.let(::errorText),
            )

        private fun streamState(stream: SyncStreamStatus): StreamState {
            val subscription = stream.subscription
            return StreamState(
                name = subscription.name,
                priority = stream.devToolsPriority?.priorityCode,
                active = subscription.active,
                autoSubscribed = subscription.isDefault,
                explicitlySubscribed = subscription.hasExplicitSubscription,
                progress = stream.progress?.let(::progress),
                params = subscription.parameters.toJson(),
                expiresAt = subscription.expiresAt?.toEpochMilliseconds(),
                hasSynced = subscription.hasSynced,
                lastSyncedAt = subscription.lastSyncedAt?.toEpochMilliseconds(),
            )
        }

        private fun progress(progress: ProgressWithOperations): ProgressState =
            ProgressState(
                downloadedOperations = progress.downloadedOperations,
                totalOperations = progress.totalOperations,
            )

        /**
         * The value at [index], read with the getter for its SQLite storage type. Blobs become
         * `{ "binary": "<base64>" }`.
         */
        private fun SqlCursor.jsonValue(index: Int): JsonElement =
            when (getType(index)) {
                ColumnType.INTEGER -> JsonPrimitive(getLong(index))
                ColumnType.FLOAT -> JsonPrimitive(getDouble(index))
                ColumnType.TEXT -> JsonPrimitive(getString(index))
                ColumnType.BLOB -> getBytes(index).toJson()
                ColumnType.NULL -> JsonNull
            }

        private fun logRecord(record: DevToolsLogRecord): LogRecord {
            val level =
                when (record.severity) {
                    Severity.Verbose, Severity.Debug -> "debug"
                    Severity.Info -> "info"
                    Severity.Warn -> "warn"
                    Severity.Error, Severity.Assert -> "error"
                }
            val text = if (record.tag.isEmpty()) record.message else "[${record.tag}] ${record.message}"
            return LogRecord(
                timestamp = record.timestamp.toEpochMilliseconds(),
                level = level,
                message = if (record.throwable == null) text else "$text\n${record.throwable}",
            )
        }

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
        event: ProtocolEvent,
        id: Int? = null,
    ) {
        val chunk =
            buildString {
                if (id != null) append("id: ").append(id).append('\n')
                append("data: ").append(protocolJson.encodeToString(event)).append("\n\n")
            }
        chunks.trySend(chunk)
    }

    fun close() {
        chunks.close()
    }
}
