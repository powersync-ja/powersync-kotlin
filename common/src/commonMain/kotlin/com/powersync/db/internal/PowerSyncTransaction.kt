package com.powersync.db.internal

import com.powersync.ExperimentalPowerSyncAPI
import com.powersync.PowerSyncException
import com.powersync.db.SqlCursor
import com.powersync.db.driver.SQLiteConnectionLease
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

public interface PowerSyncTransaction : ConnectionContext

internal abstract class BasePowerSyncTransactionImpl(
    protected val lease: SQLiteConnectionLease,
) : PowerSyncTransaction,
    ConnectionContext {
    protected val delegate = lease.asContext()

    private suspend fun checkInTransaction() {
        if (!lease.isInTransaction()) {
            throw PowerSyncException("Tried executing statement on a transaction that has been rolled back", cause = null)
        }
    }

    override suspend fun executeAsync(
        sql: String,
        parameters: List<Any?>?,
    ): Long {
        checkInTransaction()
        return delegate.executeAsync(sql, parameters)
    }

    override suspend fun <RowType : Any> getOptionalAsync(
        sql: String,
        parameters: List<Any?>?,
        mapper: (SqlCursor) -> RowType,
    ): RowType? {
        checkInTransaction()
        return delegate.getOptionalAsync(sql, parameters, mapper)
    }

    override suspend fun <RowType : Any> getAllAsync(
        sql: String,
        parameters: List<Any?>?,
        mapper: (SqlCursor) -> RowType,
    ): List<RowType> {
        checkInTransaction()
        return delegate.getAllAsync(sql, parameters, mapper)
    }

    override suspend fun <RowType : Any> getAsync(
        sql: String,
        parameters: List<Any?>?,
        mapper: (SqlCursor) -> RowType,
    ): RowType {
        checkInTransaction()
        return delegate.getAsync(sql, parameters, mapper)
    }
}

internal expect fun createTransactionImpl(original: SQLiteConnectionLease): PowerSyncTransaction

@OptIn(ExperimentalPowerSyncAPI::class)
internal suspend fun <T> SQLiteConnectionLease.runTransaction(cb: suspend (PowerSyncTransaction) -> T): T {
    execTransactionControl("BEGIN")
    return try {
        // Being cancelled during BEGIN doesn't throw, so check before invoking the callback.
        currentCoroutineContext().ensureActive()
        val result = cb(createTransactionImpl(this))

        check(isInTransaction())
        execTransactionControl("COMMIT")
        result
    } catch (e: Throwable) {
        withContext(NonCancellable) {
            if (isInTransaction()) {
                execSQL("ROLLBACK")
            }
        }

        throw e
    }
}

/**
 * Runs a statement starting or ending a transaction.
 *
 * On the web, a worker may complete a statement even if the coroutine waiting for it is cancelled.
 * We need the outcome to know whether the transaction is still open, so this can't be cancelled.
 */
private suspend fun SQLiteConnectionLease.execTransactionControl(sql: String) {
    withContext(NonCancellable) { execSQL(sql) }
}
