package com.powersync.demos

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import co.touchlab.kermit.Logger
import com.powersync.PowerSyncDatabase
import com.powersync.androidexample.BuildConfig
import com.powersync.devtools.PowerSyncDevTools
import java.io.IOException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext

/**
 * Serves PowerSync DevTools while the composable is shown. This file is in the debug source set,
 * so release builds contain neither it nor the DevTools library. To open DevTools from your
 * computer, run `adb forward tcp:4723 tcp:4723` and open the link that the app logs.
 */
@Composable
fun PowerSyncDevToolsEffect(db: PowerSyncDatabase) {
    LaunchedEffect(db) {
        // `start` throws if the port is in use, for example while the previous activity stops its server.
        val devTools =
            try {
                PowerSyncDevTools.start(
                    db,
                    port = 4723,
                    token = BuildConfig.POWERSYNC_DEVTOOLS_TOKEN.ifEmpty { null },
                    pageBaseUrl = BuildConfig.POWERSYNC_DEVTOOLS_PAGE.ifEmpty { PowerSyncDevTools.DEFAULT_PAGE_BASE_URL },
                )
            } catch (error: IOException) {
                Logger.w("PowerSync DevTools did not start", error)
                null
            }
        try {
            awaitCancellation()
        } finally {
            withContext(NonCancellable) { devTools?.stop() }
        }
    }
}
