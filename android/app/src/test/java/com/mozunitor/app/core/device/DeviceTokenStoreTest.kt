package com.mozunitor.app.core.device

import android.content.SharedPreferences
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceTokenStoreTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun credentials(): DeviceCredentials = DeviceCredentials(
        panelId = "p1",
        panelName = "测试面板",
        baseUrl = "https://panel.example:8443",
        certSha256 = "0".repeat(64),
        deviceId = "dev_test000001",
        deviceName = "测试机",
        token = "mozd_0123456789abcdef",
        createdAt = 1L,
    )

    @Test
    fun `Keystore 读取失败时降级为内存存储`() {
        val store = DeviceTokenStore(json = json, prefsOverride = ThrowingPrefs())
        val credentials = credentials()

        store.save(credentials)

        assertFalse(store.isPersistent)
        assertEquals(1, store.list().size)
        assertEquals(credentials.deviceId, store.load("p1", "dev_test000001")?.deviceId)
        store.remove("p1", "dev_test000001")
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `没有 Keystore 时令牌只存在内存`() {
        val store = DeviceTokenStore(json = json)
        val credentials = credentials()

        store.save(credentials)

        assertFalse(store.isPersistent)
        assertEquals(credentials.token, store.load("p1", "dev_test000001")?.token)
    }

    @Test
    fun `可用的 SharedPreferences 走持久化路径`() {
        val prefs = MemoryPrefs()
        val first = DeviceTokenStore(json = json, prefsOverride = prefs)
        val credentials = credentials()

        first.save(credentials)

        assertTrue(first.isPersistent)
        val second = DeviceTokenStore(json = json, prefsOverride = prefs)
        val restored = second.load("p1", "dev_test000001")
        assertEquals(credentials.deviceId, restored?.deviceId)
        assertEquals(credentials.token, restored?.token)
    }

    @Test
    fun `save 与 remove 后 version 递增`() {
        val store = DeviceTokenStore(json = json, prefsOverride = MemoryPrefs())
        val start = store.version.value

        store.save(credentials())

        val saved = store.version.value
        assertEquals(start + 1, saved)

        store.remove("p1", "dev_test000001")

        assertEquals(saved + 1, store.version.value)
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `没有 Keystore 时 save 与 remove 也递增 version`() {
        val store = DeviceTokenStore(json = json)
        val start = store.version.value

        store.save(credentials())

        val saved = store.version.value
        assertEquals(start + 1, saved)

        store.remove("p1", "dev_test000001")

        assertEquals(saved + 1, store.version.value)
    }

    @Test
    fun `Keystore 失效降级时 version 递增`() {
        val store = DeviceTokenStore(json = json, prefsOverride = ThrowingPrefs())
        val start = store.version.value

        store.save(credentials())

        assertFalse(store.isPersistent)
        assertTrue(store.version.value > start)
    }

    /** 模拟 Keystore 失效：任何读写都抛异常。 */
    private class ThrowingPrefs : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = throw IllegalStateException("keystore 已失效")

        override fun getString(key: String?, defValue: String?): String? =
            throw IllegalStateException("keystore 已失效")

        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            throw IllegalStateException("keystore 已失效")

        override fun getInt(key: String?, defValue: Int): Int =
            throw IllegalStateException("keystore 已失效")

        override fun getLong(key: String?, defValue: Long): Long =
            throw IllegalStateException("keystore 已失效")

        override fun getFloat(key: String?, defValue: Float): Float =
            throw IllegalStateException("keystore 已失效")

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            throw IllegalStateException("keystore 已失效")

        override fun contains(key: String?): Boolean =
            throw IllegalStateException("keystore 已失效")

        override fun edit(): SharedPreferences.Editor =
            throw IllegalStateException("keystore 已失效")

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = throw IllegalStateException("keystore 已失效")

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = throw IllegalStateException("keystore 已失效")
    }

    private class MemoryPrefs : SharedPreferences {
        private val values = linkedMapOf<String, String>()

        override fun getAll(): MutableMap<String, *> = values.toMutableMap()

        override fun getString(key: String?, defValue: String?): String? = values[key] ?: defValue

        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            defValues

        override fun getInt(key: String?, defValue: Int): Int = defValue

        override fun getLong(key: String?, defValue: Long): Long = defValue

        override fun getFloat(key: String?, defValue: Float): Float = defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean = defValue

        override fun contains(key: String?): Boolean = values.containsKey(key)

        override fun edit(): SharedPreferences.Editor = Editor()

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        private inner class Editor : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, String>()
            private val removed = mutableSetOf<String>()

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null && value != null) pending[key] = value
            }

            override fun putStringSet(
                key: String?,
                values: MutableSet<String>?,
            ): SharedPreferences.Editor = this

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = this

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = this

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = this

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = this

            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) {
                    pending.remove(key)
                    removed += key
                }
            }

            override fun clear(): SharedPreferences.Editor = apply { values.clear() }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                removed.forEach { values.remove(it) }
                removed.clear()
                values.putAll(pending)
            }
        }
    }
}
