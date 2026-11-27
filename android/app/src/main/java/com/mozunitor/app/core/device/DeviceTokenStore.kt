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
class DeviceTokenStore(
    private val context: Context? = null,
    private val json: Json,
    private val prefsOverride: SharedPreferences? = null,
) {

    /**
     * 加密存储延迟到第一次读写时创建：创建过程要访问 Keystore，
     * 不应该落在主线程上。首次调用通常来自 IO 线程的 restore 或配对保存。
     */
    private val prefs: SharedPreferences? by lazy {
        prefsOverride ?: createPrefs()
    }

    @Volatile
    private var degraded = false

    private val memory = linkedMapOf<String, String>()

    val isPersistent: Boolean get() = !degraded && prefs != null

    fun save(credentials: DeviceCredentials) {
        val key = key(credentials.panelId, credentials.deviceId)
        val encoded = json.encodeToString(DeviceCredentials.serializer(), credentials)
        val store = prefs
        if (store != null && !degraded) {
            val written = runCatching { store.edit().putString(key, encoded).apply() }.isSuccess
            if (written) return
            markDegraded("Keystore 写入失败，设备令牌改用内存存储")
        }
        memory[key] = encoded
    }

    fun list(): List<DeviceCredentials> = rawValues()
        .mapNotNull { decode(it) }
        .sortedByDescending { it.createdAt }

    fun load(panelId: String, deviceId: String): DeviceCredentials? =
        raw(key(panelId, deviceId))?.let(::decode)

    fun remove(panelId: String, deviceId: String) {
        val key = key(panelId, deviceId)
        val store = prefs
        if (store != null && !degraded) {
            val removed = runCatching { store.edit().remove(key).apply() }.isSuccess
            if (!removed) markDegraded("Keystore 写入失败，设备令牌改用内存存储")
        }
        memory.remove(key)
    }

    private fun createPrefs(): SharedPreferences? {
        val appContext = context?.applicationContext ?: return null
        return runCatching {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                appContext,
                FILE_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }.getOrElse {
            markDegraded("Keystore 不可用，设备令牌仅保留在内存")
            null
        }
    }

    private fun decode(encoded: String): DeviceCredentials? = runCatching {
        json.decodeFromString(DeviceCredentials.serializer(), encoded)
    }.getOrNull()

    private fun rawValues(): List<String> {
        val store = prefs
        if (store != null && !degraded) {
            val all = runCatching { store.all }.getOrElse {
                markDegraded("Keystore 读取失败，设备令牌改用内存存储")
                null
            }
            if (all != null) {
                return all.filterKeys { it.startsWith(PREFIX) }
                    .values
                    .filterIsInstance<String>()
            }
        }
        return memory.values.toList()
    }

    private fun raw(key: String): String? {
        val store = prefs
        if (store != null && !degraded) {
            val value = runCatching { store.getString(key, null) }.getOrElse {
                markDegraded("Keystore 读取失败，设备令牌改用内存存储")
                null
            }
            if (value != null) return value
        }
        return memory[key]
    }

    private fun markDegraded(message: String) {
        degraded = true
        runCatching { Log.w(TAG, message) }
    }

    private fun key(panelId: String, deviceId: String) = "$PREFIX$panelId:$deviceId"

    private companion object {
        const val TAG = "DeviceTokenStore"
        const val FILE_NAME = "mozunitor_device_tokens"
        const val PREFIX = "device:"
    }
}
