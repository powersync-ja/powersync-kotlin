package com.powersync.db.internal

import androidx.sqlite.SQLiteStatement
import com.powersync.db.driver.SQLiteConnectionLease
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

class RunTransactionTest {
    // Regression tests for https://github.com/powersync-ja/powersync-kotlin/issues/418

    @Test
    fun rollsBackWhenCancelledDuringBegin() =
        runTest {
            val lease = FakeLease(suspendOn = "BEGIN")
            var invokedCallback = false
            val transaction = async { lease.runTransaction { invokedCallback = true } }

            cancelDuringStatement(lease, transaction)
            invokedCallback shouldBe false
            lease.statements shouldContainExactly listOf("BEGIN", "ROLLBACK")
            lease.isInTransaction() shouldBe false
        }

    @Test
    fun commitsWhenCancelledDuringCommit() =
        runTest {
            val lease = FakeLease(suspendOn = "COMMIT")
            val transaction = async { lease.runTransaction { } }

            cancelDuringStatement(lease, transaction)
            lease.statements shouldContainExactly listOf("BEGIN", "COMMIT")
            lease.isInTransaction() shouldBe false
        }

    @Test
    fun rollsBackWhenCancelledInCallback() =
        runTest {
            val lease = FakeLease()
            val inCallback = CompletableDeferred<Unit>()
            val transaction =
                async {
                    lease.runTransaction {
                        inCallback.complete(Unit)
                        awaitCancellation()
                    }
                }

            inCallback.await()
            transaction.cancel()
            shouldThrow<CancellationException> { transaction.await() }
            lease.statements shouldContainExactly listOf("BEGIN", "ROLLBACK")
            lease.isInTransaction() shouldBe false
        }

    private suspend fun TestScope.cancelDuringStatement(
        lease: FakeLease,
        transaction: Deferred<Unit>,
    ) {
        lease.reachedStatement.await()
        transaction.cancel()
        testScheduler.runCurrent()
        lease.completeStatement.complete(Unit)
        shouldThrow<CancellationException> { transaction.await() }
    }
}

/**
 * A lease running statements like the web worker does: Cancelling the caller doesn't stop a
 * statement that has already been sent, but hides its result from the caller.
 */
private class FakeLease(
    private val suspendOn: String? = null,
) : SQLiteConnectionLease {
    val statements = mutableListOf<String>()
    val reachedStatement = CompletableDeferred<Unit>()
    val completeStatement = CompletableDeferred<Unit>()

    private var knownInTransaction = false

    override suspend fun isInTransaction(): Boolean {
        currentCoroutineContext().ensureActive()
        return knownInTransaction
    }

    override suspend fun execSQL(sql: String) {
        statements.add(sql)
        if (sql == suspendOn) {
            reachedStatement.complete(Unit)
            completeStatement.await()
        }

        currentCoroutineContext().ensureActive()
        knownInTransaction = sql == "BEGIN"
    }

    override suspend fun <R> usePreparedAsync(
        sql: String,
        block: suspend (SQLiteStatement) -> R,
    ): R = error("Not used in this test")
}
