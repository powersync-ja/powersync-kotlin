package com.powersync.demos

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import co.touchlab.kermit.Logger
import com.powersync.PowerSyncDatabase
import com.powersync.androidexample.BuildConfig
import com.powersync.devtools.DEFAULT_DEVTOOLS_PAGE_BASE_URL
import com.powersync.devtools.launchPowerSyncDevTools
import java.io.IOException

/**
 * Serves PowerSync DevTools while the composable is shown. This file is in the debug source set,
 * so release builds contain neither it nor the DevTools library. To open DevTools from your
 * computer, run `adb forward tcp:4723 tcp:4723` and open the link that the app logs.
 */
@Composable
fun PowerSyncDevToolsEffect(db: PowerSyncDatabase) {
    LaunchedEffect(db) {
        // The server stops when the effect leaves the composition. Starting throws if the port is
        // in use, for example while the previous activity stops its server.
        try {
            launchPowerSyncDevTools(
                db,
                port = 4723,
                token = BuildConfig.POWERSYNC_DEVTOOLS_TOKEN.ifEmpty { null },
                pageBaseUrl = BuildConfig.POWERSYNC_DEVTOOLS_PAGE.ifEmpty { DEFAULT_DEVTOOLS_PAGE_BASE_URL },
            )
        } catch (error: IOException) {
            Logger.w("PowerSync DevTools did not start", error)
        }
    }
}
