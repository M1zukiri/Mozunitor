package com.mozunitor.app.core.device

import android.content.Context
import android.content.SharedPreferences
import java.util.UUID

/** 配对请求携带的长期设备标识；只用于复用设备记录，不是凭据。 */
fun interface DeviceKeySource {
    fun key(): String
}

class DeviceKeyStore(
    private val context: Context? = null,
    private val prefsOverride: SharedPreferences? = null,
) : DeviceKeySource {

    private val prefs: SharedPreferences? by lazy {
        prefsOverride ?: context?.applicationContext
            ?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    @Synchronized
    override fun key(): String {
        val store = prefs
        if (store != null) {
            runCatching { store.getString(KEY, null) }.getOrNull()
                ?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        val generated = UUID.randomUUID().toString().replace("-", "")
        if (store != null) {
            runCatching { store.edit().putString(KEY, generated).commit() }
        }
        return generated
    }

    private companion object {
        const val PREFS_NAME = "mozunitor_device_key"
        const val KEY = "device_key"
    }
}
