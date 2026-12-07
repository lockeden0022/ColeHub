package com.nuvio.app.core.config

import platform.Foundation.NSUserDefaults

internal actual object ColeHubLocalStorage {
    actual fun get(key: String): String? =
        NSUserDefaults.standardUserDefaults.stringForKey("colehub_$key")

    actual fun put(key: String, value: String) {
        NSUserDefaults.standardUserDefaults.setObject(value, forKey = "colehub_$key")
    }
}
