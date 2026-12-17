package com.powersync.db

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.LoggerConfig
import co.touchlab.kermit.Severity
import kotlinx.coroutines.flow.StateFlow

/**
 * The app's logger configuration plus writers that tools add later. The app's configuration can be
 * immutable, so the extra writers live next to it.
 */
internal class ExtensibleLoggerConfig(
    private val base: LoggerConfig,
    private val extraWriters: StateFlow<List<LogWriter>>,
) : LoggerConfig {
    override val minSeverity: Severity
        get() = base.minSeverity

    override val logWriterList: List<LogWriter>
        get() {
            val extra = extraWriters.value
            return if (extra.isEmpty()) base.logWriterList else base.logWriterList + extra
        }
}
