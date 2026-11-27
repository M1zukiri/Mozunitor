package com.mozunitor.app.core.device

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.serialization.json.Json

/**
 * 设备令牌的落盘位置，与面板口令分文件保存。
 *
 * Keystore 不可用时 [isPersistent] 为 false，所有令牌只留在进程内存，
 * 进程结束后需要重新配对。
 */
class DeviceTokenStore(context: Context, private val json: Json) {

    /**
     * 加密存储延迟到第一次读写时创建：创建过程要访问 Keystore，
     * 不应该落在主线程上。首次调用通常来自 IO 线程的 restore 或配对保存。
     */
    private val prefs: SharedPreferences? by lazy {
        runCatching {
            val masterKey = MasterKey.Builder(context.applicationContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context.applicationContext,
                FILE_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }.getOrElse {
            Log.w(TAG, "Keystore 不可用，设备令牌仅保留在内存")
            null
        }
    }

    private val memory = linkedMapOf<String, String>()

    val isPersistent: Boolean get() = prefs != null

    fun save(credentials: DeviceCredentials) {
        val key = key(credentials.panelId, credentials.deviceId)
        val encoded = json.encodeToString(DeviceCredentials.serializer(), credentials)
        val store = prefs
        if (store != null) {
            store.edit().putString(key, encoded).apply()
        } else {
            memory[key] = encoded
        }
    }

    fun list(): List<DeviceCredentials> = rawValues()
        .mapNotNull { decode(it) }
        .sortedByDescending { it.createdAt }

    fun load(panelId: String, deviceId: String): DeviceCredentials? =
        raw(key(panelId, deviceId))?.let(::decode)

    fun remove(panelId: String, deviceId: String) {
        val key = key(panelId, deviceId)
        prefs?.edit()?.remove(key)?.apply()
        memory.remove(key)
    }

    private fun decode(encoded: String): DeviceCredentials? = runCatching {
        json.decodeFromString(DeviceCredentials.serializer(), encoded)
    }.getOrNull()

    private fun rawValues(): List<String> = prefs?.all
        ?.filterKeys { it.startsWith(PREFIX) }
        ?.values
        ?.filterIsInstance<String>()
        ?: memory.values.toList()

    private fun raw(key: String): String? = prefs?.getString(key, null) ?: memory[key]

    private fun key(panelId: String, deviceId: String) = "$PREFIX$panelId:$deviceId"

    private companion object {
        const val TAG = "DeviceTokenStore"
        const val FILE_NAME = "mozunitor_device_tokens"
        const val PREFIX = "device:"
    }
}
