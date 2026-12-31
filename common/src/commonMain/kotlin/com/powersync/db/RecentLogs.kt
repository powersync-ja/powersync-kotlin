package com.powersync.db

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.LoggerConfig
import co.touchlab.kermit.Severity
import com.powersync.internal.DevToolsLogRecord
import com.powersync.internal.InternalPowerSyncAPI
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlin.time.Clock

/**
 * Keeps the latest SDK log lines in a shared flow, for tools such as PowerSync DevTools. A new
 * collector gets the last [RECENT_LOG_COUNT] lines first.
 */
@OptIn(InternalPowerSyncAPI::class)
internal class RecentLogWriter : LogWriter() {
    private val recent =
        MutableSharedFlow<DevToolsLogRecord>(replay = RECENT_LOG_COUNT, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    val records: SharedFlow<DevToolsLogRecord> = recent.asSharedFlow()

    override fun log(
        severity: Severity,
        message: String,
        tag: String,
        throwable: Throwable?,
    ) {
        recent.tryEmit(DevToolsLogRecord(Clock.System.now(), severity, tag, message, throwable))
    }

    private companion object {
        const val RECENT_LOG_COUNT = 8
    }
}

/**
 * The app's logger configuration plus one more writer. It reads the app's configuration on every
 * call, so changes the app makes later still apply.
 */
internal class LoggerConfigWithWriter(
    private val base: LoggerConfig,
    private val writer: LogWriter,
) : LoggerConfig {
    override val minSeverity: Severity
        get() = base.minSeverity

    override val logWriterList: List<LogWriter>
        get() = base.logWriterList + writer
}
