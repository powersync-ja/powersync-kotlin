package com.powersync.db

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import com.powersync.ExperimentalCheckpointRequestsApi
import com.powersync.ExperimentalPowerSyncAPI
import com.powersync.PowerSyncDatabase
import com.powersync.PowerSyncException
import com.powersync.bucket.BucketStorage
import com.powersync.bucket.StreamPriority
import com.powersync.bucket.targetCheckpointRequestId
import com.powersync.connectors.Authenticator
import com.powersync.connectors.CustomCheckpointRequestConnector
import com.powersync.connectors.MutationUploader
import com.powersync.connectors.PowerSyncBackendConnector
import com.powersync.connectors.PowerSyncCredentials
import com.powersync.db.crud.CrudBatch
import com.powersync.db.crud.CrudEntry
import com.powersync.db.crud.CrudRow
import com.powersync.db.crud.CrudTransaction
import com.powersync.db.driver.SQLiteConnectionLease
import com.powersync.db.driver.SQLiteConnectionPool
import com.powersync.db.internal.InternalDatabaseImpl
import com.powersync.db.internal.InternalTable
import com.powersync.db.internal.PowerSyncVersion
import com.powersync.db.schema.Schema
import com.powersync.sync.CheckpointMode
import com.powersync.sync.CheckpointRequest
import com.powersync.sync.CheckpointRequestException
import com.powersync.sync.StreamingSyncClient
import com.powersync.sync.SyncOptions
import com.powersync.sync.SyncStatus
import com.powersync.sync.SyncStatusData
import com.powersync.sync.SyncStream
import com.powersync.utils.HeldMutex
import com.powersync.utils.JsonParam
import com.powersync.utils.JsonUtil
import com.powersync.utils.toJsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlin.time.Duration.Companion.milliseconds

/**
 * A PowerSync managed database.
 *
 * Use one instance per database file.
 *
 * Use [PowerSyncDatabase.connect] to connect to the PowerSync service, to keep the local database in sync with the remote database.
 *
 * All changes to local tables are automatically recorded, whether connected or not. Once connected, the changes are uploaded.
 */
@OptIn(ExperimentalPowerSyncAPI::class)
internal class PowerSyncDatabaseImpl(
    var schema: Schema,
    val scope: CoroutineScope,
    pool: SQLiteConnectionPool,
    appLogger: Logger,
    private val activeDatabaseGroup: Pair<ActiveDatabaseResource, Any>,
) : PowerSyncDatabase {
    companion object {
        internal val streamConflictMessage =
            """
            Another PowerSync client is already connected to this database.
            Multiple connections to the same database should be avoided. 
            Please check your PowerSync client instantiation logic.
            This connection attempt will be queued and will only be executed after
            currently connecting clients are disconnected.
            """.trimIndent()
    }

    /**
     * Log writers that tools add next to the app's own, for example PowerSync DevTools.
     */
    internal val extraLogWriters = MutableStateFlow<List<LogWriter>>(emptyList())

    val logger: Logger = Logger(ExtensibleLoggerConfig(appLogger.config, extraLogWriters), appLogger.tag)

    /**
     * The arguments of the last [connect], so tooling can connect again after a disconnect.
     */
    internal val lastConnection = MutableStateFlow<LastConnection?>(null)

    internal class LastConnection(
        val authenticator: Authenticator?,
        val powerSyncUrl: String?,
        val uploader: MutationUploader?,
        val options: SyncOptions,
    )

    private val diagnosticsEvents = MutableSharedFlow<JsonElement>(extraBufferCapacity = 64)

    /**
     * The core's diagnostics events, emitted while connected with [SyncOptions.diagnostics].
     */
    internal val diagnostics: SharedFlow<JsonElement> = diagnosticsEvents.asSharedFlow()

    internal fun emitDiagnostics(event: JsonElement) {
        diagnosticsEvents.tryEmit(event)
    }

    override val identifier: String
        get() = activeDatabaseGroup.first.group.identifier

    private val resource = activeDatabaseGroup.first
    private val streams = StreamTracker(this)

    private val internalDb = InternalDatabaseImpl(pool, logger)

    internal val bucketStorage: BucketStorage = BucketStorage(internalDb, logger)

    override var closed = false

    /**
     * The current sync status.
     */
    override val currentStatus: SyncStatus = SyncStatus()

    private val mutex = Mutex()
    private var syncClient: Pair<Job, StreamingSyncClient>? = null

    // This is set before the initialization job completes
    private lateinit var powerSyncVersion: String
    private val initializeResult = CompletableDeferred<Unit>()
    private val initializeJob =
        scope.launch {
            initializeResult.completeWith(runCatching { initialize() })
        }

    private suspend fun initialize() {
        val sqliteVersion = internalDb.get("SELECT sqlite_version()") { it.getString(0)!! }
        logger.d { "SQLiteVersion: $sqliteVersion" }
        powerSyncVersion = internalDb.get("SELECT powersync_rs_version()") { it.getString(0)!! }
        checkVersion(powerSyncVersion)
        logger.d { "PowerSyncVersion: $powerSyncVersion" }

        internalDb.writeTransactionAsync { tx ->
            tx.getOptionalAsync("SELECT powersync_init()") {}
        }

        updateSchemaInternal(schema)
        resolveOfflineSyncStatus()
    }

    private suspend fun waitReady() {
        initializeResult.await()
    }

    override suspend fun updateSchema(schema: Schema) =
        runWrapped {
            waitReady()
            updateSchemaInternal(schema)
        }

    private suspend fun updateSchemaInternal(schema: Schema) {
        mutex.withLock {
            if (this.syncClient != null) {
                throw PowerSyncException(
                    "Cannot update schema while connected",
                    cause = Exception("PowerSync client is already connected"),
                )
            }
            val schemaJson = JsonUtil.json.encodeToString(schema)
            internalDb.updateSchema(schemaJson)
            this.schema = schema
        }
    }

    internal suspend inline fun <T> inspectCurrentStreamClient(inspect: (StreamingSyncClient?) -> T): T =
        mutex.withLock {
            inspect(syncClient?.second)
        }

    @Deprecated("")
    override suspend fun connect(
        connector: PowerSyncBackendConnector,
        crudThrottleMs: Long,
        retryDelayMs: Long,
        params: Map<String, JsonParam?>,
        options: SyncOptions,
        appMetadata: Map<String, String>,
    ) {
        connect(
            connector,
            options.merge(
                crudThrottleMs = crudThrottleMs,
                retryDelayMs = retryDelayMs,
                params = params,
                appMetadata = appMetadata,
            ),
        )
    }

    override suspend fun connect(
        connector: PowerSyncBackendConnector,
        options: SyncOptions,
    ) {
        connectInternal(connector, null, connector, options)
    }

    override suspend fun connect(
        endpoint: String,
        authenticator: Authenticator,
        uploader: MutationUploader?,
        options: SyncOptions,
    ) {
        connectInternal(authenticator, endpoint, uploader, options)
    }

    override suspend fun connect(
        uploader: MutationUploader,
        options: SyncOptions,
    ) {
        connectInternal(null, null, uploader, options)
    }

    /**
     * Connects again with the arguments of the last [connect].
     */
    internal suspend fun reconnect() {
        val last =
            lastConnection.value
                ?: throw PowerSyncException("The database has not connected yet, so there is nothing to reconnect.", null)
        connectInternal(last.authenticator, last.powerSyncUrl, last.uploader, last.options)
    }

    /**
     * The credentials of the last connection, from the connector's cache when it has them.
     */
    internal suspend fun lastCredentials(): PowerSyncCredentials? {
        val last = lastConnection.value ?: return null
        val authenticator = last.authenticator ?: return null
        return try {
            if (authenticator is PowerSyncBackendConnector) {
                authenticator.getCredentialsCached()
            } else {
                last.powerSyncUrl?.let { PowerSyncCredentials(endpoint = it, token = authenticator.resolveCredentials()) }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            null
        }
    }

    private suspend fun connectInternal(
        authenticator: Authenticator?,
        powerSyncUrl: String?,
        uploader: MutationUploader?,
        options: SyncOptions,
    ) {
        waitReady()
        mutex.withLock {
            disconnectInternal()
            lastConnection.value = LastConnection(authenticator, powerSyncUrl, uploader, options)

            startConnectTask {
                StreamingSyncClient(
                    status = currentStatus,
                    database = this,
                    authenticator,
                    uploader,
                    powerSyncUrl,
                    logger,
                    options,
                    schema = schema,
                    activeSubscriptions = streams.currentlyReferencedStreams,
                )
            }
        }
    }

    private fun startConnectTask(createStream: () -> StreamingSyncClient) {
        val db = this
        val stream = createStream()
        val syncJob =
            scope.launch {
                launch {
                    // Get a global lock for checking mutex maps
                    val streamMutex = resource.group.syncMutex

                    // Poke the streaming mutex to see if another client is using it
                    var obtainedLock: HeldMutex? = null
                    try {
                        // This call will throw if the lock is already held by this db client.
                        // We should never reach that point since we disconnect before connecting.
                        obtainedLock = streamMutex.tryAcquire(db)
                        if (obtainedLock == null) {
                            // The mutex is held already by another PowerSync instance (owner).
                            // (The tryLock should throw if this client already holds the lock).
                            logger.w(streamConflictMessage)
                        }
                    } catch (_: IllegalStateException) {
                        logger.e { "The streaming sync client did not disconnect before connecting" }
                    }

                    // This effectively queues operations
                    if (obtainedLock == null) {
                        // This will throw a CancellationException if the job was cancelled while waiting.
                        obtainedLock = streamMutex.acquire(db)
                    }

                    // We have a lock if we reached here
                    obtainedLock.use {
                        ensureActive()
                        stream.streamingSync()
                    }
                }

                launch {
                    internalDb
                        .updatesOnTables()
                        .filter { it.contains(InternalTable.CRUD) }
                        .collect { stream.triggerCrudUpload() }
                }

                try {
                    awaitCancellation()
                } catch (e: DisconnectRequestedException) {
                    stream.invalidateCredentials()
                    throw e
                }
            }
        syncClient = syncJob to stream
    }

    override suspend fun getCrudBatch(limit: Int): CrudBatch? {
        waitReady()
        if (!bucketStorage.hasCrud()) {
            return null
        }

        var entries =
            internalDb.getAll(
                "SELECT id, tx_id, data FROM ps_crud ORDER BY id ASC LIMIT ?",
                listOf(limit.toLong() + 1),
            ) {
                CrudEntry.fromRow(
                    CrudRow(
                        id = it.getString("id"),
                        data = it.getString("data"),
                        txId = it.getLongOptional("tx_id")?.toInt(),
                    ),
                )
            }

        if (entries.isEmpty()) {
            return null
        }

        val hasMore = entries.size > limit
        if (hasMore) {
            entries = entries.dropLast(1)
        }

        return CrudBatch(entries, hasMore, complete = { writeCheckpoint ->
            handleWriteCheckpoint(entries.last().clientId, writeCheckpoint)
        })
    }

    override fun getCrudTransactions(): Flow<CrudTransaction> =
        flow {
            waitReady()
            var lastItemId = -1

            // Note: We try to avoid filtering on tx_id here because there's no index on that column.
            // Starting at the first entry we want and then joining by rowid is more efficient. This is
            // sound because there can't be concurrent write transactions, so transaction ids are
            // increasing when we iterate over rowids.
            val query =
                """
                WITH RECURSIVE crud_entries AS (
                  SELECT id, tx_id, data FROM ps_crud WHERE id = (SELECT min(id) FROM ps_crud WHERE id > ?)
                  UNION ALL
                  SELECT ps_crud.id, ps_crud.tx_id, ps_crud.data FROM ps_crud
                    INNER JOIN crud_entries ON crud_entries.id + 1 = rowid
                  WHERE crud_entries.tx_id = ps_crud.tx_id
                )
                SELECT * FROM crud_entries;
                """.trimIndent()

            while (true) {
                val items = getAll(query, listOf(lastItemId), bucketStorage::mapCrudEntry)
                if (items.isEmpty()) {
                    break
                }

                val txId = items[0].transactionId
                val lastId = items.last().clientId

                lastItemId = lastId
                emit(
                    CrudTransaction(
                        crud = items,
                        transactionId = items[0].transactionId,
                        complete = { writeCheckpoint ->
                            logger.i {
                                "[CrudTransaction::complete] Completing transaction $txId (client ids until <=$lastId) with checkpoint $writeCheckpoint"
                            }
                            handleWriteCheckpoint(lastId, writeCheckpoint)
                        },
                    ),
                )
            }
        }

    override fun syncStream(
        name: String,
        parameters: Map<String, JsonParam>?,
    ): SyncStream = PendingStream(streams, name, parameters)

    @ExperimentalCheckpointRequestsApi
    override suspend fun requestCheckpoint(): CheckpointRequest {
        waitReady()

        return inspectCurrentStreamClient { client ->
            if (client == null) {
                throw CheckpointRequestException.Disconnected()
            }
            if (client.options.checkpointMode !is CheckpointMode.Requests) {
                throw CheckpointRequestException.Disabled()
            }
            if (client.authenticator == null) {
                throw CheckpointRequestException.Disconnected()
            }

            client.requestCheckpoint(this)
        }
    }

    override suspend fun getPowerSyncVersion(): String {
        // The initialization sets powerSyncVersion.
        waitReady()
        return powerSyncVersion
    }

    override suspend fun <T> useConnection(
        readOnly: Boolean,
        block: suspend (SQLiteConnectionLease) -> T,
    ): T {
        waitReady()
        return internalDb.useConnection(readOnly, block)
    }

    override suspend fun <RowType : Any> get(
        sql: String,
        parameters: List<Any?>?,
        mapper: (SqlCursor) -> RowType,
    ): RowType {
        waitReady()
        return internalDb.get(sql, parameters, mapper)
    }

    override suspend fun <RowType : Any> getAll(
        sql: String,
        parameters: List<Any?>?,
        mapper: (SqlCursor) -> RowType,
    ): List<RowType> {
        waitReady()
        return internalDb.getAll(sql, parameters, mapper)
    }

    override suspend fun <RowType : Any> getOptional(
        sql: String,
        parameters: List<Any?>?,
        mapper: (SqlCursor) -> RowType,
    ): RowType? {
        waitReady()
        return internalDb.getOptional(sql, parameters, mapper)
    }

    override fun onChange(
        tables: Set<String>,
        throttleMs: Long,
        triggerImmediately: Boolean,
    ): Flow<Set<String>> =
        flow {
            waitReady()
            emitAll(
                internalDb.onChange(tables, throttleMs, triggerImmediately),
            )
        }

    override fun <RowType : Any> watch(
        sql: String,
        parameters: List<Any?>?,
        throttleMs: Long,
        mapper: (SqlCursor) -> RowType,
    ): Flow<List<RowType>> =
        flow {
            waitReady()
            emitAll(internalDb.watch(sql, parameters, throttleMs, mapper))
        }

    override suspend fun execute(
        sql: String,
        parameters: List<Any?>?,
    ): Long {
        waitReady()
        return internalDb.execute(sql, parameters)
    }

    private suspend fun handleWriteCheckpoint(
        lastTransactionId: Int,
        writeCheckpoint: String?,
    ) {
        internalDb.writeTransactionAsync { transaction ->
            transaction.executeAsync(
                "DELETE FROM ps_crud WHERE id <= ?",
                listOf(lastTransactionId.toLong()),
            )

            val resolvedCheckpoint =
                writeCheckpoint
                    .takeIf { !bucketStorage.hasCrud(transaction) }
                    ?.toLong()
                    ?: BucketStorage.MAX_OP_ID

            transaction.targetCheckpointRequestId(resolvedCheckpoint)
        }
    }

    override suspend fun disconnect() {
        waitReady()
        mutex.withLock { disconnectInternal() }
    }

    private suspend fun disconnectInternal() {
        val syncJob = syncClient?.first
        if (syncJob != null && syncJob.isActive) {
            // Using this exception type will also make the sync job invalidate credentials.
            syncJob.cancel(DisconnectRequestedException())
            syncJob.join()
            syncClient = null
        }
    }

    override suspend fun disconnectAndClear(
        clearLocal: Boolean,
        soft: Boolean,
    ) {
        disconnect()

        var flags = 0
        if (clearLocal) {
            flags = flags or 1 // MASK_CLEAR_LOCAL
        }
        if (soft) {
            flags = flags or 2 // MASK_SOFT_CLEAR
        }

        internalDb.writeTransactionAsync { tx ->
            tx.getOptionalAsync("SELECT powersync_clear(?)", listOf(flags)) {}
        }
        resolveOfflineSyncStatus()
    }

    internal suspend fun resolveOfflineSyncStatusIfNotConnected() {
        mutex.withLock {
            if (syncClient == null) {
                // Not connected or connecting
                resolveOfflineSyncStatus()
            }
        }
    }

    private suspend fun resolveOfflineSyncStatus() {
        val offlineSyncStatus = bucketStorage.resolveOfflineSyncStatus()
        currentStatus.update {
            copy(core = offlineSyncStatus)
        }
    }

    override suspend fun waitForFirstSync() = waitForFirstSyncImpl(null)

    override suspend fun waitForFirstSync(priority: StreamPriority) = waitForFirstSyncImpl(priority)

    private suspend fun waitForFirstSyncImpl(priority: StreamPriority?) {
        val predicate: (SyncStatusData) -> Boolean =
            if (priority == null) {
                { it.hasSynced == true }
            } else {
                { it.statusForPriority(priority).hasSynced == true }
            }

        waitForStatusMatching(predicate)
    }

    internal suspend fun waitForStatusMatching(predicate: (SyncStatusData) -> Boolean) {
        if (predicate(currentStatus)) {
            return
        }

        currentStatus.asFlow().first(predicate)
    }

    override suspend fun close() =
        runWrapped {
            mutex.withLock {
                if (closed) {
                    return@withLock
                }
                initializeJob.cancelAndJoin()
                disconnectInternal()
                internalDb.close()
                resource.dispose()
                closed = true
            }
        }

    /**
     * Check that a supported version of the powersync extension is loaded.
     */
    private fun checkVersion(powerSyncVersion: String) {
        val version = PowerSyncVersion.parse(powerSyncVersion)
        if (version < PowerSyncVersion.MINIMUM) {
            PowerSyncVersion.mismatchError(powerSyncVersion)
        }
    }
}

internal class DisconnectRequestedException : CancellationException("disconnect() called")
