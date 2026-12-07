package com.nuvio.app.core.config

/** Simple persistent key-value storage for ColeHub identity/config, per platform. */
internal expect object ColeHubLocalStorage {
    fun get(key: String): String?
    fun put(key: String, value: String)
}
