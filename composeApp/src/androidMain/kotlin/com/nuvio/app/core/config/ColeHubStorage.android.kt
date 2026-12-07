package com.nuvio.app.core.config

import android.content.Context
import android.content.SharedPreferences

internal actual object ColeHubLocalStorage {
    private var preferences: SharedPreferences? = null

    fun initialize(context: Context) {
        preferences = context.getSharedPreferences("colehub_config", Context.MODE_PRIVATE)
    }

    actual fun get(key: String): String? = preferences?.getString(key, null)

    actual fun put(key: String, value: String) {
        preferences?.edit()?.putString(key, value)?.apply()
    }
}
