package com.powersync.devtools

import kotlin.experimental.ExperimentalNativeApi

@OptIn(ExperimentalNativeApi::class)
internal actual val isDevToolsAvailable: Boolean = Platform.isDebugBinary
