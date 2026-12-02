package com.powersync

import androidx.sqlite.SQLiteConnection
import app.cash.turbine.test
import app.cash.turbine.turbineScope
import co.touchlab.kermit.ExperimentalKermitApi
import com.powersync.db.ActiveDatabaseGroup
import com.powersync.db.crud.CrudEntry
import com.powersync.db.crud.CrudTransaction
import com.powersync.db.getString
import com.powersync.db.schema.PendingStatement
import com.powersync.db.schema.PendingStatementParameter
import com.powersync.db.schema.RawTable
import com.powersync.db.schema.Schema
import com.powersync.db.schema.TableOptions
import com.powersync.test.getTempDir
import com.powersync.test.waitFor
import com.powersync.testutils.UserRow
import com.powersync.testutils.databaseTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalKermitApi::class)
class DatabaseTest {
    @Test
    fun testLinksPowerSync() =
        databaseTest {
            database.get("SELECT powersync_rs_version();") { it.getString(0)!! }
        }

    @Test
    fun testWAL() =
        databaseTest {
            val mode =
                database.get(
                    "PRAGMA journal_mode",
                    mapper = { it.getString(0)!! },
                )
            mode shouldBe "wal"
        }

    @Test
    fun testRecursiveTriggers() =
        databaseTest {
            database.get("PRAGMA recursive_triggers", mapper = { it.getLong(0)!! }) shouldBe 1
            database.writeTransaction { tx ->
                tx.get("PRAGMA recursive_triggers", mapper = { it.getLong(0)!! }) shouldBe 1
            }
        }

    @Test
    fun testReplaceRunsDeleteTriggers() =
        databaseTest {
            val deletes =
                database.writeTransaction { tx ->
                    tx.execute("CREATE TEMP TABLE deleted_users (id TEXT)")
                    tx.execute(
                        """
                        CREATE TEMP TRIGGER users_delete AFTER DELETE ON ps_data__users
                        BEGIN
                          INSERT INTO deleted_users VALUES (OLD.id);
                        END
                        """.trimIndent(),
                    )

                    // Replacing an existing row only runs DELETE triggers with recursive_triggers.
                    tx.execute("REPLACE INTO ps_data__users (id, data) VALUES ('a', '{}')")
                    tx.execute("REPLACE INTO ps_data__users (id, data) VALUES ('a', '{}')")
                    tx.get("SELECT count(*) FROM deleted_users", mapper = { it.getLong(0)!! })
                }
            deletes shouldBe 1
        }

    @Test
    fun testFTS() =
        databaseTest {
            val mode =
                database.get(
                    "SELECT sqlite_compileoption_used('ENABLE_FTS5');",
                    mapper = { it.getLong(0)!! },
                )
            mode shouldBe 1
        }

    @Test
    fun testInitializationErrorsAreRethrown() =
        databaseTest(createInitialDatabase = false) {
            val db =
                createPowerSyncDatabaseImpl(
                    factory =
                        object : PersistentConnectionFactory {
                            override fun resolveDefaultDatabasePath(dbFilename: String): String = dbFilename

                            override fun openConnection(
                                path: String,
                                openFlags: Int,
                            ): SQLiteConnection = openInMemoryConnection()

                            override fun openInMemoryConnection(): SQLiteConnection =
                                throw PowerSyncException("simulated failure to open database", null)
                        },
                    schema = Schema(UserRow.table),
                    dbFilename = databaseName,
                    dbDirectory = testDirectory,
                    logger = logger,
                    scope = scope,
                )

            val exception = shouldThrow<PowerSyncException> { db.execute("SELECT 1") }
            exception.message shouldBe "simulated failure to open database"

            db.close()
        }

    @Test
    fun testConcurrentReads() =
        databaseTest(createInitialDatabase = false) {
            database = openDatabase(databaseIoDispatcher = Dispatchers.IO)
            database.execute(
                "INSERT INTO users (id, name, email) VALUES (uuid(), ?, ?)",
                listOf(
                    "steven",
                    "s@journeyapps.com",
                ),
            )

            val pausedTransaction = CompletableDeferred<Unit>()
            val transactionItemCreated = CompletableDeferred<Unit>()
            // Start a long running writeTransaction
            val transactionJob =
                scope.async {
                    database.writeTransaction { tx ->
                        // Create another user
                        // External readers should not see this user while the transaction is open
                        tx.execute(
                            "INSERT INTO users (id, name, email) VALUES (uuid(), ?, ?)",
                            listOf(
                                "steven",
                                "s@journeyapps.com",
                            ),
                        )

                        transactionItemCreated.complete(Unit)

                        // Block this transaction until we free it
                        runBlocking {
                            pausedTransaction.await()
                        }
                    }
                }

            // Make sure to wait for the item to have been created in the transaction
            transactionItemCreated.await()
            // Try and read while the write transaction is busy
            val result = database.getAll("SELECT * FROM users") { UserRow.from(it) }
            // The transaction is not commited yet, we should only read 1 user
            assertEquals(result.size, 1)

            // Let the transaction complete
            pausedTransaction.complete(Unit)
            transactionJob.await()

            val afterTx = database.getAll("SELECT * FROM users") { UserRow.from(it) }
            assertEquals(afterTx.size, 2)
        }

    @Test
    fun testTransactionReads() =
        databaseTest {
            database.execute(
                "INSERT INTO users (id, name, email) VALUES (uuid(), ?, ?)",
                listOf(
                    "steven",
                    "s@journeyapps.com",
                ),
            )

            database.writeTransaction { tx ->
                val userCount =
                    tx.getAll("SELECT COUNT(*) as count FROM users") { cursor -> cursor.getLong(0)!! }
                assertEquals(userCount[0], 1)

                tx.execute(
                    "INSERT INTO users (id, name, email) VALUES (uuid(), ?, ?)",
                    listOf(
                        "steven",
                        "s@journeyapps.com",
                    ),
                )

                // Getters inside the transaction should be able to see the latest update
                val userCount2 =
                    tx.getAll("SELECT COUNT(*) as count FROM users") { cursor -> cursor.getLong(0)!! }
                assertEquals(userCount2[0], 2)
            }
        }

    @Test
    fun testTableUpdates() =
        databaseTest {
            turbineScope {
                val query = database.watch("SELECT * FROM users") { UserRow.from(it) }.testIn(this)

                // Wait for initial query
                query.awaitItem() shouldHaveSize 0

                database.execute(
                    "INSERT INTO users (id, name, email) VALUES (uuid(), ?, ?)",
                    listOf("Test", "test@example.org"),
                )
                query.awaitItem() shouldHaveSize 1

                database.writeTransaction {
                    it.execute(
                        "INSERT INTO users (id, name, email) VALUES (uuid(), ?, ?)",
                        listOf("Test2", "test2@example.org"),
                    )
                    it.execute(
                        "INSERT INTO users (id, name, email) VALUES (uuid(), ?, ?)",
                        listOf("Test3", "test3@example.org"),
                    )
                }

                query.awaitItem() shouldHaveSize 3

                try {
                    database.writeTransaction {
                        it.execute("DELETE FROM users;")
                        it.execute("syntax error, revert please (this is intentional from the unit test)")
                    }
                } catch (e: Exception) {
                    // Ignore
                }

                database.execute(
                    "INSERT INTO users (id, name, email) VALUES (uuid(), ?, ?)",
                    listOf("Test4", "test4@example.org"),
                )
                query.awaitItem() shouldHaveSize 4

                query.expectNoEvents()
                query.cancel()
            }
        }

    @Test
    fun testTableChangesUpdates() =
        databaseTest {
            turbineScope {
                val query =
                    database
                        .onChange(
                            tables = setOf("users"),
                        ).testIn(this)

                database.execute(
                    "INSERT INTO users (id, name, email) VALUES (uuid(), ?, ?)",
                    listOf("Test", "test@example.org"),
                )

                var changeSet = query.awaitItem()
                // The initial result
                changeSet shouldHaveSize 0

                changeSet = query.awaitItem()
                changeSet shouldBe setOf("users")

                query.cancel()
            }
        }

    @Test
    fun testClosingReadPool() =
        databaseTest(createInitialDatabase = false) {
            database = openDatabase(databaseIoDispatcher = Dispatchers.IO)
            val pausedLock = CompletableDeferred<Unit>()
            val inLock = CompletableDeferred<Unit>()
            // Request a lock
            val lockJob =
                scope.async {
                    database.readLock {
                        inLock.complete(Unit)
                        runBlocking {
                            pausedLock.await()
                        }
                    }
                }

            // Wait for the lock to be active
            inLock.await()

            // Close the database. This should close the read pool
            // The pool should wait for jobs to complete before closing
            val closeJob =
                scope.async {
                    database.close()
                }

            // Wait a little for testing
            // Spawns in a different context for the delay to actually take effect
            scope.async { withContext(Dispatchers.Default) { delay(500) } }.await()

            // The database should not close yet
            assertEquals(actual = database.closed, expected = false)

            // Any new readLocks should throw
            val exception = shouldThrow<PowerSyncException> { database.readLock {} }
            exception.message shouldBe "Cannot process connection pool request"

            // Release the lock
            pausedLock.complete(Unit)
            lockJob.await()
            closeJob.await()

            database.closed shouldBe true
        }

    @Test
    fun testClosingWriteConnection() =
        databaseTest(createInitialDatabase = false) {
            database = openDatabase(databaseIoDispatcher = Dispatchers.IO)
            val pausedLock = CompletableDeferred<Unit>()
            val inLock = CompletableDeferred<Unit>()
            // Request a write lock that keeps using the connection after close() is called
            val lockJob =
                scope.async {
                    database.writeLock { tx ->
                        inLock.complete(Unit)
                        runBlocking {
                            pausedLock.await()
                        }
                        tx.get("SELECT 1") { it.getLong(0)!! }
                    }
                }

            // Wait for the lock to be active
            inLock.await()

            // Close the database. The write connection must not be closed while it's in use
            val closeJob =
                scope.async {
                    database.close()
                }

            try {
                // Wait a little for testing
                // Spawns in a different context for the delay to actually take effect
                scope.async { withContext(Dispatchers.Default) { delay(500) } }.await()

                // The database should not close yet
                assertEquals(actual = database.closed, expected = false)
            } finally {
                // Release the lock, the write can still use its connection
                pausedLock.complete(Unit)
            }

            lockJob.await() shouldBe 1L
            closeJob.await()

            database.closed shouldBe true

            // Any new writeLocks should throw
            val exception = shouldThrow<PowerSyncException> { database.writeLock {} }
            exception.message shouldBe "Cannot process connection pool request"
        }

    @Test
    fun openDBWithDirectory() =
        databaseTest {
            val tempDir = getTempDir()

            // On platforms that support it, openDatabase() from our test utils should use a temporary
            // location.
            val path = database.get("SELECT file FROM pragma_database_list;") { it.getString(0)!! }
            path shouldContain tempDir
        }

    @Test
    fun warnsMultipleInstances() =
        databaseTest {
            // Opens a second DB with the same database filename
            val db2 = openDatabase()
            waitFor {
                assertNotNull(
                    logWriter.logs.find {
                        it.message == ActiveDatabaseGroup.multipleInstancesMessage
                    },
                )
            }
            db2.close()
        }

    @Test
    fun readConnectionsReadOnly() =
        databaseTest {
            val exception =
                shouldThrow<PowerSyncException> {
                    database.getOptional(
                        """
                        INSERT INTO 
                             users (id, name, email)
                         VALUES
                             (uuid(), ?, ?) 
                         RETURNING *
                        """.trimIndent(),
                        parameters = listOf("steven", "steven@journeyapps.com"),
                    ) {}
                }

            // The exception messages differ slightly between drivers
            exception.message shouldContain "write a readonly database"
        }

    @Test
    fun basicReadTransaction() =
        databaseTest {
            val count =
                database.readTransaction { it ->
                    it.get("SELECT COUNT(*) from users") { it.getLong(0)!! }
                }
            count shouldBe 0
        }

    @Test
    fun localOnlyCRUD() =
        databaseTest {
            database.updateSchema(
                schema =
                    Schema(
                        UserRow.table.copy(
                            // Updating the existing "users" view to localOnly causes an error
                            // no such table: main.ps_data_local__users.
                            // Perhaps this is a bug in the core extension
                            name = "local_users",
                            options =
                                TableOptions(
                                    localOnly = true,
                                ),
                        ),
                    ),
            )

            database.execute(
                """
                    INSERT INTO
                       local_users (id, name, email)
                    VALUES
                     (uuid(), "one", "two@t.com")
                    """,
            )

            val count = database.get("SELECT COUNT(*) FROM local_users") { it.getLong(0)!! }
            count shouldBe 1

            // No CRUD entries should be present for local only tables
            val crudItems = database.getAll("SELECT id from ps_crud") { it.getLong(0)!! }
            crudItems shouldHaveSize 0
        }

    @Test
    fun insertOnlyCRUD() =
        databaseTest {
            database.updateSchema(schema = Schema(UserRow.table.copy(options = TableOptions(insertOnly = true))))

            database.execute(
                """
                    INSERT INTO
                       users (id, name, email)
                    VALUES
                     (uuid(), "one", "two@t.com")
                    """,
            )

            val crudItems = database.getAll("SELECT id from ps_crud") { it.getLong(0)!! }
            crudItems shouldHaveSize 1

            val count = database.get("SELECT COUNT(*) from users") { it.getLong(0)!! }
            count shouldBe 0
        }

    @Test
    fun viewOverride() =
        databaseTest {
            database.updateSchema(schema = Schema(UserRow.table.copy(viewNameOverride = "people")))

            database.execute(
                """
                    INSERT INTO
                       people (id, name, email)
                    VALUES
                     (uuid(), "one", "two@t.com")
                    """,
            )

            val crudItems = database.getAll("SELECT id from ps_crud") { it.getLong(0)!! }
            crudItems shouldHaveSize 1

            val count = database.get("SELECT COUNT(*) from people") { it.getLong(0)!! }
            count shouldBe 1
        }

    @Test
    fun testCrudTransaction() =
        databaseTest {
            database.execute(
                "INSERT INTO users (id, name, email) VALUES (uuid(), ?, ?)",
                listOf("a", "a@example.org"),
            )

            database.writeTransaction {
                it.execute(
                    "INSERT INTO users (id, name, email) VALUES (uuid(), ?, ?)",
                    listOf("b", "b@example.org"),
                )
                it.execute(
                    "INSERT INTO users (id, name, email) VALUES (uuid(), ?, ?)",
                    listOf("c", "c@example.org"),
                )
            }

            var transaction = database.getNextCrudTransaction()
            transaction!!.crud shouldHaveSize 1
            transaction.complete(null)

            transaction = database.getNextCrudTransaction()
            transaction!!.crud shouldHaveSize 2
            transaction.complete(null)

            database.getNextCrudTransaction() shouldBe null
        }

    @Test
    fun testCrudTransactions() =
        databaseTest {
            suspend fun insertInTransaction(size: Int) {
                database.writeTransaction { tx ->
                    repeat(size) {
                        tx.execute("INSERT INTO users (id, name, email) VALUES (uuid(), null, null)")
                    }
                }
            }

            // Before inserting data, the flow should be empty
            database.getCrudTransactions().test { awaitComplete() }

            insertInTransaction(5)
            insertInTransaction(10)
            insertInTransaction(15)

            val batch = mutableListOf<CrudEntry>()
            var lastTx: CrudTransaction? = null
            database.getCrudTransactions().takeWhile { batch.size < 10 }.collect {
                batch.addAll(it.crud)
                lastTx = it
            }

            batch shouldHaveSize 15
            lastTx!!.complete(null)

            val finalTx = database.getNextCrudTransaction()
            finalTx!!.crud shouldHaveSize 15
        }

    @Test
    fun testCrudBatch() =
        databaseTest {
            database.execute(
                "INSERT INTO users (id, name, email) VALUES (uuid(), ?, ?)",
                listOf("a", "a@example.org"),
            )

            database.writeTransaction {
                it.execute(
                    "INSERT INTO users (id, name, email) VALUES (uuid(), ?, ?)",
                    listOf("b", "b@example.org"),
                )
                it.execute(
                    "INSERT INTO users (id, name, email) VALUES (uuid(), ?, ?)",
                    listOf("c", "c@example.org"),
                )
            }

            // Purposely limit to less than the number of available ops
            var batch = database.getCrudBatch(2) ?: error("Batch should not be null")
            batch.hasMore shouldBe true
            batch.crud shouldHaveSize 2
            batch.complete(null)

            batch = database.getCrudBatch(1000) ?: error("Batch should not be null")
            batch.crud shouldHaveSize 1
            batch.hasMore shouldBe false
            batch.complete(null)

            database.getCrudBatch() shouldBe null
        }

    @Test
    @OptIn(ExperimentalPowerSyncAPI::class)
    fun testUseRawReadOnly() =
        databaseTest {
            database.execute(
                "INSERT INTO users (id, name, email) VALUES (uuid(), ?, ?)",
                listOf("a", "a@example.org"),
            )

            database.useConnection(true) {
                it.usePrepared("SELECT * FROM users") { stmt ->
                    stmt.step() shouldBe true
                    stmt.getText(1) shouldBe "a"
                    stmt.getText(2) shouldBe "a@example.org"
                }
            }
        }

    @Test
    @OptIn(ExperimentalPowerSyncAPI::class)
    fun testUseRawWrite() =
        databaseTest {
            val didWrite = CompletableDeferred<Unit>()

            val job =
                scope.launch {
                    database.useConnection(readOnly = false) { raw ->
                        raw.usePrepared("INSERT INTO users (id, name, email) VALUES (uuid(), ?, ?)") { stmt ->
                            stmt.bindText(1, "name")
                            stmt.bindText(2, "email")
                            stmt.step() shouldBe false

                            stmt.reset()
                            stmt.step() shouldBe false
                        }

                        didWrite.complete(Unit)
                        awaitCancellation()
                    }
                }

            didWrite.await()
            database.getAll("SELECT * FROM users") { it.getString("name") } shouldHaveSize 2

            // Verify that the statement indeed holds a lock on the database.
            val hadOtherWrite = CompletableDeferred<Unit>()
            scope.launch {
                database.execute(
                    "INSERT INTO users (id, name, email) VALUES (uuid(), ?, ?)",
                    listOf("another", "a@example.org"),
                )
                hadOtherWrite.complete(Unit)
            }

            delay(100.milliseconds)
            hadOtherWrite.isCompleted shouldBe false
            job.cancelAndJoin()
            hadOtherWrite.await()
        }

    @Test
    fun testSoftClear() =
        databaseTest {
            database.execute("INSERT INTO users (id, name) VALUES (uuid(), ?)", listOf("testuser"))
            database.execute("INSERT INTO ps_buckets (name, last_applied_op) VALUES (?, ?)", listOf("bkt", 10))

            // Doing a soft-clear should delete data but keep the bucket around.
            database.disconnectAndClear(soft = true)
            database.getAll("SELECT name FROM ps_buckets") { it.getString("name") } shouldHaveSize 1

            // Doing a default clear also deletes buckets
            database.disconnectAndClear()
            database.getAll("SELECT name FROM ps_buckets") { it.getString("name") } shouldHaveSize 0
        }

    @Test
    @OptIn(ExperimentalPowerSyncAPI::class)
    fun testRawTablesClear() =
        databaseTest(createInitialDatabase = false) {
            val db =
                openDatabase(
                    Schema(
                        listOf(
                            RawTable(
                                name = "lists",
                                put =
                                    PendingStatement(
                                        "INSERT OR REPLACE INTO lists (id, name) VALUES (?, ?)",
                                        listOf(
                                            PendingStatementParameter.Id,
                                            PendingStatementParameter.Column("name"),
                                        ),
                                    ),
                                delete =
                                    PendingStatement(
                                        "DELETE FROM lists WHERE id = ?",
                                        listOf(PendingStatementParameter.Id),
                                    ),
                                clear = "DELETE FROM lists",
                            ),
                        ),
                    ),
                )

            db.execute("CREATE TABLE lists (id TEXT NOT NULL PRIMARY KEY, name TEXT)")
            db.execute("INSERT INTO lists (id, name) VALUES (uuid(), ?)", listOf("list"))

            db.getAll("SELECT * FROM lists") { } shouldHaveSize 1
            db.disconnectAndClear()
            db.getAll("SELECT * FROM lists") { } shouldHaveSize 0
        }
}
