package com.powersync.devtools

import com.powersync.PowerSyncDatabase

/**
 * The release-build stand-in for PowerSync DevTools: the same API as the `devtools` library,
 * without a server. [start] always returns null.
 *
 * On Android, add `devtools` with `debugImplementation` and this library with
 * `releaseImplementation`, so the same code compiles in both builds.
 */
public class PowerSyncDevTools private constructor(
    /**
     * The DevTools page, including the token.
     */
    public val url: String,
    /**
     * The MCP endpoint. Send the token as `Authorization: Bearer <token>`.
     */
    public val mcpUrl: String,
    /**
     * The secret that every request must send.
     */
    public val token: String,
) {
    /**
     * Stops the server.
     */
    public suspend fun stop() {}

    public companion object {
        /**
         * The hosted DevTools page for protocol version 1.
         */
        public const val DEFAULT_PAGE_BASE_URL: String = "https://powersync-ja.github.io/powersync-js/devtools/v1/"

        /**
         * Returns null: release builds have no DevTools server.
         */
        @Suppress("UNUSED_PARAMETER")
        public suspend fun start(
            database: PowerSyncDatabase,
            port: Int = 0,
            token: String? = null,
            pageBaseUrl: String = DEFAULT_PAGE_BASE_URL,
        ): PowerSyncDevTools? = null
    }
}
