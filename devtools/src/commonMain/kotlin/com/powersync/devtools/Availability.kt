package com.powersync.devtools

/**
 * Whether the server can run here: only in debug builds on Android and Apple platforms.
 */
internal expect val isDevToolsAvailable: Boolean
