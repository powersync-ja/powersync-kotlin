package com.powersync.devtools

/**
 * Whether the server can run here. It cannot in release builds of Apple apps, or on an Apple Watch.
 */
internal expect val isDevToolsAvailable: Boolean
