package com.powersync.demos

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.ComposeUIViewController
import com.powersync.DatabaseDriverFactory
import com.powersync.PowerSyncDatabase
import com.powersync.db.schema.Schema
import com.powersync.devtools.PowerSyncDevTools
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import platform.UIKit.UIViewController

fun MainViewController(): UIViewController = ComposeUIViewController {
    App(openPowerSync = ::openPowerSyncDatabase, modifier = Modifier.fillMaxSize())
}

private fun openPowerSyncDatabase(schema: Schema): PowerSyncDatabase {
    val database = PowerSyncDatabase(DatabaseDriverFactory(), schema)
    // PowerSync DevTools, in debug builds. On a simulator, open the link that the app prints.
    MainScope().launch {
        PowerSyncDevTools.start(
            database,
            pageBaseUrl = Config.POWERSYNC_DEVTOOLS_PAGE.ifEmpty { PowerSyncDevTools.DEFAULT_PAGE_BASE_URL },
        )
    }
    return database
}
