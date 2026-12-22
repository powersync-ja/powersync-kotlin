package com.powersync.devtools

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ApplicationInfo
import android.database.Cursor
import android.net.Uri

/**
 * True in debuggable builds only. Release builds are not debuggable by default, so the server
 * never runs there, even when the app includes this library.
 */
internal actual val isDevToolsAvailable: Boolean
    get() = DebuggableCheck.isDebuggable

/**
 * Reads the app's debuggable flag when the app starts. This library's manifest registers the
 * provider, so Android creates it in the app's main process before any app code runs.
 */
internal class DebuggableCheck : ContentProvider() {
    override fun onCreate(): Boolean {
        val flags = context?.applicationInfo?.flags ?: 0
        isDebuggable = flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(
        uri: Uri,
        values: ContentValues?,
    ): Uri? = null

    override fun delete(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    internal companion object {
        // False until the provider runs. Processes without the provider never start the server.
        @Volatile
        var isDebuggable: Boolean = false
    }
}
