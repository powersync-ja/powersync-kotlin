# Changelog

## 1.17.0 (unreleased)

- Add PowerSync DevTools for Android, Apple and JVM targets. The new `com.powersync:devtools`
  library serves DevTools and an MCP endpoint for coding agents from your app during development.
  See [PowerSync DevTools for Kotlin](https://docs.powersync.com/tools/devtools/kotlin).
- Add `SyncOptions.diagnostics`, which asks the core extension for diagnostics events, such as the
  total number of operations in each bucket.
- Add `SqlCursor.getType`, which returns the SQLite storage type of a column as a `ColumnType`.
- Make `StreamPriority.priorityCode` public.
- Fix the RSocket sync transport leaving its WebSocket connection open after a sync stream ended,
  which leaked one connection per token refresh.
- Fix `SupabaseUploader` and the deprecated `SupabaseConnector` discarding queued writes after a
  transient failure. The error code passed to `handleError` is now read from the
  `PostgrestRestException` thrown by the upload itself, so an error from another request on the same
  client no longer applies to it. `errorCode` is null for other exception types, including a
  `PostgrestRestException` wrapped by an `uploadCrudEntry` override.
- A `42501` error returned with HTTP 401 (for example while the session is still being restored) is
  now retried instead of discarded. This also applies to an app that uploads while signed out and is
  denied by row-level security: the upload keeps retrying and blocks the queue until the user signs
  in, or `handleError` is overridden to handle it.
- Web: Fix transactions staying open when their coroutine is cancelled while the transaction starts,
  which made all later transactions fail.
- Web: Fix integers outside of the 32-bit range being truncated when reading them from query results.

## 1.16.3

- Update the PowerSync core extension to
  [0.5.5](https://github.com/powersync-ja/powersync-sqlite-core/releases/tag/v0.5.5). Synced changes
  to existing rows are now applied as an `UPDATE` instead of a `DELETE` followed by an `INSERT`, so
  they run `UPDATE` triggers on internal `ps_data__` tables and keep their rowid.

## 1.16.2

- Enable `PRAGMA recursive_triggers` on all connections, matching the other PowerSync SDKs.
  `REPLACE` statements now run `DELETE` triggers for the rows they replace.
- Managed tables (the `direct` table option) are now in
  [beta](https://docs.powersync.com/resources/feature-status).

## 1.16.1

- Fix closing a Room database after closing PowerSync: `RoomConnectionPool` kept collecting Room
  updates after `close()`. This could cause uncaught exceptions and crash the process.
- Add Supabase integration of `Authenticator` and `MutationUploader` interfaces.

## 1.16.0

- Deprecate `crudThrottleMs`, `retryDelayMs`, `params` and `appMetadata` parameters on
  `PowerSyncDatabase.connect()`. Pass them via the `SyncOptions` class instead.
- Introduce `Authenticator` and `MutationUploader` as superinterfaces of `PowerSyncBackendConnector`.
- Allow connecting in download-only or upload-only mode (through overloads of `connect()`).
- Fix closing a database while a write is running: `close()` closed the write connection while the
  write could still be using it, which could corrupt SQLite's memory and crash the process. It now
  waits for the write to complete, and later writes throw a `PowerSyncException`.
- Update PowerSync SQLite core extension to 0.5.4 ([release notes](https://github.com/powersync-ja/powersync-sqlite-core/releases/tag/v0.5.4)).
- Support [direct tables](https://docs.powersync.com/client-sdks/advanced/performance-optimization#managed-views-vs-managed-tables).

## 1.15.2

- Fix CRUD uploads not being retried on failure.
- For Kotlin/Native, update bundled SQLite version to 3.53.4.

## 1.15.1

- Fix broken CRUD upload when R8 is enabled ([#377](https://github.com/powersync-ja/powersync-kotlin/issues/377)).

## 1.15.0

- Update Kotlin to 2.4.10.
- Compile against Android SDK 37.
- Web: Use navigator locks to guard the sync client.
- Add `SyncOptions.checkpointMode`. When set to `CheckpointMode.Requests()`, the sync client uses a
  a new protocol for checkpoints after crud uploads with better support for switching users.
- Add `PowerSyncDatabase.requestCheckpoint()`, which can be used to request sync updates explicitly
  and wait for those to complete.

## 1.14.1

- Fix publish structure for Sonatype bundles.

## 1.14.0

- __Breaking change__ (for Room integration): The Room integration uses Room 3.0 now.
- Add `WebConnectionFactory`, which can be used to open PowerSync databases on the web.
  Note that web support is experimental and incomplete, with multi-tab support known to be broken in
  this version.

## 1.13.0

- __Breaking change__: Aligning with Kotlin and Androidx multiplatform libraries, this 
  release removes support for `x86_64` Apple targets (`iosX64()`, `macosX64()`, `tvosX64()` and `watchosX64()`).
- Fix a deadlock where a read query cancelled at the wrong moment would permanently leak a
  connection from the read pool, eventually causing `updateSchema()` (and other operations that
  acquire all connections) to hang. This is the underlying cause of #356.
- Fix sync status to make `syncStreams` return null when the database is initializing.
- Fix errors when subscribing to Sync Streams with object or array parameters.
- Room integration: Fix writes to fts5 tables crashing the update notification mechanism.
- Support versions 3.6.0 of the Supabase client libraries.

## 1.12.0

- Remove the legacy Kotlin sync client. `newSyncClientImplementation` is now the only supported
  option.
- Avoid reconnect delay on reconnects due to a prefetched token.
- On native Apple platforms, it is no longer necessary to depend on the PowerSync SQLite core
  extension through external dependencies. Like on all other platforms, the Kotlin SDK will now link
  the core extension directly.
  You can remove dependencies on `https://github.com/powersync-ja/powersync-sqlite-core-swift.git`
  or the `powersync-sqlite-core` CocoaPod.

## 1.11.2

- Don't attempt to create WebSocket connections on watchOS.
- Update default SQLite cache size to 50MB, this was previously erroneously set to 200MB
- Move dispatching responsibility into `SQLiteConnectionPool` implementations after obtaining a
  connection lease.
  Implementers of `SQLiteConnectionPool` should dispatch blocking SQLite callbacks to an
  appropriate dispatcher such as `Dispatchers.IO`. This should prevent the worker pool from
  expanding when large numbers of concurrent operations are requested.
- Skip creating `ps_crud` entries when clearing raw tables.

## 1.11.1

- Fix RSocket connection bugs on iOS (and other platforms using the RSocket sync transport):
    - Fix false `connected: true` status when using an invalid token. `ConnectionEstablished` is now
      only emitted when the first data frame arrives from the server, matching the HTTP path which
      waits for a `200 OK`.
    - Fix sync loop terminating permanently when the server rejects the connection with an RSocket
      ERROR frame (e.g. invalid JWT). `RSocketError` extends `Throwable` not `Exception`, so it was
      not caught by the retry loop.
    - Fix sync loop stalling indefinitely after a transport-layer failure (dead socket, network
      dropout).

## 1.11.0

- __Breaking__: On tables, the `localOnly`, `insertOnly`, `trackMetadata`, `trackPreviousValues` and
  `ignoreEmptyUpdates` options are now stored in a `TableOptions` class. Existing constructors
  continue to work, but calling `copy` with any of these parameters no longer works.
- Make raw tables easier to use:
    - Introduce the `RawTableSchema` class storing the name of a raw table in the database. When
      set,
      `put` and `delete` statements can be inferred automatically.
    - Add `RawTable.jsonDescription`, which can be passed to the
      `powersync_create_raw_table_crud_trigger`
      SQL function to auto-create triggers forwarding writes to `ps_crud`.
- Update PowerSync core extension to version 0.4.11.
- Remove the experimental label from Sync Stream APIs.
- Compose: add `composeSyncStream` helper method to subscribe to Sync Streams in a composition.

## 1.10.4

(Note: Version `1.10.3` has been skipped due to publishing issues requiring another release)

- __Important__: Due to changes in our build setup, the library can no longer determine
  whether it is running in debug mode on Android. This changes the default log severity
  from `Verbose` to `Warn`. We recommend passing a logger explicitly:
  ```Kotlin
  PowerSyncDatabase(
    // ... other parameters
    logger = Logger(
        config = StaticConfig(
            logWriterList = listOf(platformLogWriter()),
            minSeverity = if (BuildConfig.isDebug) {
                Severity.Verbose
            } else {
                Severity.Warn
            },
        ),
        tag = "PowerSync",
    )
  )
  ```
- Fix sync client crash with Ktor versions 3.4.0.
- [Internal] Update Android Gradle plugin to version 9.0.
- [Internal] Support tvOS in framework for Swift SDK.

## 1.10.2

- Exceptions that occur while initializing a PowerSync database are now rethrown when the database
  is used.
- [Internal] Updated PowerSyncKotlin build to use SKIEE's `produceDistributableFramework`.

## 1.10.1

- Fix XCFramework for Swift SDK to contain version numbers.

## 1.10.0

- Add `appMetadata` parameter to `PowerSyncDatabase.connect()` to include application metadata in
  sync requests. This metadata is merged into sync requests and displayed in PowerSync service logs.

Note: This requires a PowerSync service version `>=1.17.0` in order for logs to display metadata.

```kotlin
database.connect(
    connector = connector,
    appMetadata = mapOf(
        "appVersion" to "1.0.0",
        "deviceId" to "device456"
    )
)
```

## 1.9.0

- Updated user agent string formats to allow viewing version distributions in the new PowerSync
  dashboard.
- Sync options: `newClientImplementation` is now the default.
- Make `androidx.sqlite:sqlite-bundled` an API dependency of `:core` to avoid toolchain warnings.
- On Apple platforms, use a websocket protocol as a workaround to clients not supporting
  backpressure in HTTP response
  streams.

## 1.8.1

- Add POM name and description for `:common` project.

## 1.8.0

- Refactor SDK: `com.powersync:powersync-core` has an identical API, but now depends on
  `com.powersync:powersync-common` where most logic is implemented.
    - __POTENTIALLY BREAKING CHANGE__: If you were injecting a `DatabaseDriverFactory` into Koin or
      Dagger, note that the
      `PowerSyncDatabase()` factory method now takes a more generic `PersistentConnectionFactory`.
    - If you're using `PowerSyncDatabase.inMemory`, you explicitly have to import
      `com.powersync.inMemory` now.
- Update the PowerSync core extension to version 0.4.8.
- Add the `soft` flag to `disconnectAndClear()` which keeps an internal copy of synced data in the
  database, allowing
  faster re-sync if a compatible token is used in the next `connect()` call.
- Add the `clear` parameter to `RawTable` to run a statement helping the core extension clear raw
  tables.

## 1.7.0

- Add `PowerSyncDatabase.inMemory` to create an in-memory SQLite database with PowerSync.
  This may be useful for testing.
- The Supabase connector can now be subclassed to customize how rows are uploaded and how errors are
  handled.
- Experimental support for sync streams.
- [Swift] Added helpers for creating Swift SQLite connection pools.

## 1.6.1

* Fix `dlopen failed: library "libpowersync.so.so" not found` errors on Android.

## 1.6.0

* Remove internal SQLDelight and SQLiter dependencies.
* Add `rawConnection` getter to `ConnectionContext`, which is a `SQLiteConnection` instance from
  `androidx.sqlite` that can be used to step through statements in a custom way.
* Fix an issue where `watch()` would run queries more often than intended.
* Add an integration for the Room database library ([readme](integrations/room/README.md)).
* Add the `com.powersync:integration-sqldelight` module providing a SQLDelight driver based on open
  PowerSync instances. See [the readme](integrations/sqldelight/README.md) for details.

## 1.5.1

* Fix issue in legacy sync client where local writes made offline could have their upload delayed
  until a keepalive event was received. This could also cause downloaded updates to be delayed even
  further until all uploads were
  completed.
* [Internal] Update core extension to 0.4.5

## 1.5.0

* Add `PowerSyncDatabase.getCrudTransactions()`, returning a flow of transactions. This is useful
  to upload multiple transactions in a batch.
* Fix modifying severity of the global Kermit logger
* Add `PowerSync` tag for the logs
* Fix `null` values in CRUD entries being reported as `"null"` strings.
* [INTERNAL] Added helpers for Swift read and write lock exception handling.

## 1.4.0

* Added the ability to log PowerSync service HTTP request information via specifying a
  `SyncClientConfiguration` in the `SyncOptions.clientConfiguration` parameter used in
  `PowerSyncDatabase.connect()` calls.
* `CrudEntry`: Introduce `SqliteRow` interface for `opData` and `previousValues`, providing typed
  access to the underlying values.
* Update core extension to 0.4.2, fixing a bug where `hasSynced` would turn `false` when losing
  connectivity.

## 1.3.1

* Update SQLite to 3.50.3.
* Android: Ensure JNI libraries are 16KB-aligned.
* Support receiving binary sync lines over HTTP when the Rust client is enabled.
* Remove the experimental websocket transport mode.
* Update to Kotlin 2.2.0.
* Migrate to `kotlin.time` APIs where appropriate.

## 1.3.0

* Support tables created outside of PowerSync with the `RawTable` API.
  For more information,
  see [the documentation](https://docs.powersync.com/usage/use-case-examples/raw-tables).
* Fix `runWrapped` catching cancellation exceptions.
* Fix errors in `PowerSyncBackendConnector.fetchCredentials()` crashing Android apps.

## 1.2.2

* Supabase: Avoid creating `Json` serializers multiple times.
* Fix local writes not being uploaded correctly when using WebSockets as a transport protocol.

## 1.2.1

* [Supabase Connector] Fixed issue where only `400` HTTP status code errors where reported as
  connection errors. The connector now reports errors for codes `>=400`.
* Update PowerSync core extension to `0.4.1`, fixing an issue with the new Rust client.
* Rust sync client: Fix writes made while offline not being uploaded reliably.
* Add watchOS support.

## 1.2.0

* Add a new sync client implementation written in Rust instead of Kotlin. While this client is still
  experimental, we intend to make it the default in the future. The main benefit of this client is
  faster sync performance, but upcoming features will also require this client. We encourage
  interested users to try it out by opting in to `ExperimentalPowerSyncAPI` and passing options when
  connecting:
  ```Kotlin
  //@file:OptIn(ExperimentalPowerSyncAPI::class)
  database.connect(MyConnector(), options = SyncOptions(
    newClientImplementation = true,
  ))
  ```
  Switching between the clients can be done at any time without compatibility issues. If you run
  into issues with the new client, please reach out to us!
* In addition to HTTP streams, the Kotlin SDK also supports fetching sync instructions from the
  PowerSync service in a binary format. This requires the new sync client, and can then be enabled
  on the sync options:
  ```Kotlin
  //@file:OptIn(ExperimentalPowerSyncAPI::class)
  database.connect(MyConnector(), options = SyncOptions(
    newClientImplementation = true,
    method = ConnectionMethod.WebSocket()
  ))
  ```
* [Android, JVM] Use version `0.4.0` of `powersync-sqlite-core`.

## 1.1.1

* Fix reported progress around compactions / defrags on the sync service.
* [Android] Set `temp_store_directory`, avoiding crashes for large materialized views.

## 1.1.0

* Add `trackPreviousValues` option on `Table` which sets `CrudEntry.previousValues` to previous
  values on updates.
* Add `trackMetadata` option on `Table` which adds a `_metadata` column that can be used for
  updates.
  The configured metadata is available through `CrudEntry.metadata`.
* Add `ignoreEmptyUpdates` option which skips creating CRUD entries for updates that don't change
  any values.

## 1.0.1

* [Internal] Version bump for broken Swift release pipeline

## 1.0.0

* Bump SDK to V1/Stable feature status
* Fixed `CrudBatch` `hasMore` always returning false.
* Added `triggerImmediately` to `onChange` method.
* Report real-time progress information about downloads through `SyncStatus.downloadProgress`.
* Compose: Add `composeState()` extension method on `SyncStatus`.
* [Internal] Added helper method for Swift `PowerSyncException` throwing.

## 1.0.0-BETA32

* Added `onChange` method to the PowerSync client. This allows for observing table changes.
* Removed unnecessary `User-Id` header from internal PowerSync service requests.
* Fix loading native PowerSync extension for Java targets.

## 1.0.0-BETA31

* Added helpers for Attachment syncing.
* Fix `getNextCrudTransaction()` only returning a single item.

## 1.0.0-BETA30

* Fix a deadlock when calling `connect()` immediately after opening a database.
  The issue has been introduced in version `1.0.0-BETA29`.

## 1.0.0-BETA29

* Fix potential race condition between jobs in `connect()` and `disconnect()`.
* [JVM Windows] Fixed PowerSync Extension temporary file deletion error on process shutdown.
* [iOS] Fixed issue where automatic driver migrations would fail with the error:

```
Sqlite operation failure database is locked attempted to run migration and failed. closing connection
```

* Fix race condition causing data received during uploads not to be applied.

## 1.0.0-BETA28

* Update PowerSync SQLite core extension to 0.3.12.
* Added queing protection and warnings when connecting multiple PowerSync clients to the same
  database file.
* Improved concurrent SQLite connection support accross various platforms. All platforms now use a
  single write connection and multiple read connections for concurrent read queries.
* Added the ability to open a SQLite database given a custom `dbDirectory` path. This is currently
  not supported on iOS due to internal driver restrictions.
* Internaly improved the linking of SQLite for iOS.
* Enabled Full Text Search on iOS platforms.
* Added the ability to update the schema for existing PowerSync clients.
* Fixed bug where local only, insert only and view name overrides were not applied for schema
  tables.
* The Android SQLite driver now uses
  the [Xerial JDBC library](https://github.com/xerial/sqlite-jdbc). This removes the requirement for
  users to add the jitpack Maven repository to their projects.

```diff
// settings.gradle.kts example
    repositories {
        google()
-        maven("https://jitpack.io") {
-            content { includeGroup("com.github.requery") }
-        }
        mavenCentral()
    }
```

## 1.0.0-BETA27

* Improved watch query internals. Added the ability to throttle watched queries.
* Fixed `uploading` and `downloading` sync status indicators.

## 1.0.0-BETA26

* Support bucket priorities and partial syncs.
* Android: Add ProGuard rules to prevent methods called through JNI from being minified or removed.

## 1.0.0-BETA25

* JVM: Lower minimum supported version from 17 to 8.

## 1.0.0-BETA24

* Improve internal handling of watch queries to avoid issues where updates are not being received
  due to transaction commits occurring after the query is run.
* Fix issue in JVM build where `columnNames` was throwing an error due to the index of the JDBC
  driver starting at 1 instead of 0 as in the other drivers/
* Throw and not just catch `CancellationExceptions` in `runWrappedSuspending`

## 1.0.0-BETA23

* Make `execute` and `PowerSyncTransaction` functions throwable for Swift

## 1.0.0-BETA22

* Fix `updateHasSynced` internal null pointer exception

## 1.0.0-BETA21

* Improve error handling for Swift by adding @Throws annotation so errors can be handled in Swift
* Throw PowerSync exceptions for all public facing methods

## 1.0.0-BETA20

* Add cursor optional functions: `getStringOptional`, `getLongOptional`, `getDoubleOptional`,
  `getBooleanOptional` and `getBytesOptional` when using the column name which allow for optional
  return types
* Throw errors for invalid column on all cursor functions
* `getString`, `getLong`, `getBytes`, `getDouble` and `getBoolean` used with the column name will
  now throw an error for non-null values and expect a non optional return type

## 1.0.0-BETA19

* Allow cursor to get values by column name e.g. `getStringOptional("id")`
* BREAKING CHANGE: If you were using `SqlCursor` from SqlDelight previously for your own custom
  mapper then you must now change to `SqlCursor` exported by the PowerSync module.

  Previously you would import it like this:

  ```kotlin
  import app.cash.sqldelight.db.SqlCursor
  ```

  now it has been changed to:

  ```kotlin
  import com.powersync.db.SqlCursor
  ```

## 1.0.0-BETA18

* BREAKING CHANGE: Move from async sqldelight calls to synchronous calls. This will only affect
  `readTransaction` and `writeTransaction`where the callback function is no longer asynchronous.

## 1.0.0-BETA17

* Add fix for Windows using JVM build

## 1.0.0-BETA16

* Add `close` method to database methods
* Throw when error is a `CancellationError` and remove invalidation for all errors in
  `streamingSync` catch.

## 1.0.0-BETA15

* Update powersync-sqlite-core to 0.3.8
* Increase maximum amount of columns from 63 to 1999

## 1.0.0-BETA14

* Add JVM compatibility
* Revert previous iOS changes as they resulted in further issues.

## 1.0.0-BETA13

* Move iOS database driver to use IO dispatcher which should avoid race conditions and improve
  performance.

## 1.0.0-BETA12

* Use transaction context in `writeTransaction` in `BucketStorageImpl`.

## 1.0.0-BETA11

* Update version to fix deployment issue of previous release

## 1.0.0-BETA10

* Change Swift package name from `PowerSync` to `PowerSyncKotlin`

## 1.0.0-BETA9

* Re-enable SKIE `SuspendInterop`
* Move transaction functions out of `PowerSyncTransactionFactory` to avoid threading issues in Swift
  SDK

## 1.0.0-BETA8

* Disable SKIE `SuspendInterop` plugin to fix overriding `suspend` functions in Swift

## 1.0.0-BETA7

* Update supabase connector to use supabase-kt version 3
* Handle Postgres error codes in supabase connector

## 1.0.0-BETA6

* Fix Custom Write Checkpoint application logic

## 1.0.0-BETA5

* Fix `hasSynced` not updating after `disconnectAndClear`
* Fix error being thrown in iOS app launch

## 1.0.0-BETA4

* Fix sync status being reset when `update` function is run

## 1.0.0-BETA3

* Add `waitForFirstSync` function - which resolves after the initial sync is completed
* Upgrade to Kotlin 2.0.20 - should not cause any issues with users who are still on Kotlin 1.9
* Upgrade `powersync-sqlite-core` to 0.3.0 - improves incremental sync performance
* Add client sync parameters - which allows you specify sync parameters from the
  client https://docs.powersync.com/usage/sync-rules/advanced-topics/client-parameters-beta

```kotlin
val params = JsonParam.Map(
    mapOf(
        "name" to JsonParam.String("John Doe"),
        "age" to JsonParam.Number(30),
        "isStudent" to JsonParam.Boolean(false)
    )
)

connect(
    ...
params = params
)
```

* Add schema validation when schema is generated
* Add warning message if there is a crudItem in the queue that has not yet been synced and after a
  delay rerun the upload

## 1.0.0-BETA2

* Publish persistence package

## 1.0.0-BETA1

* Improve API by changing from Builder pattern to simply instantiating the database
  `PowerSyncDatabase`
  E.g. `val db = PowerSyncDatabase(factory, schema)`
* Use callback context in transactions
  E.g. `db.writeTransaction{ ctx -> ctx.execute(...) }`
* Removed unnecessary expiredAt field
* Added table max column validation as there is a hard limit of 63 columns
* Moved SQLDelight models to a separate module to reduce export size
* Replaced default Logger with [Kermit Logger](https://kermit.touchlab.co/) which allows users to
  more easily use and/or change Logger settings
* Add `retryDelay` and `crudThrottle` options when setting up database connection
* Changed `_viewNameOverride` to `viewNameOverride`
