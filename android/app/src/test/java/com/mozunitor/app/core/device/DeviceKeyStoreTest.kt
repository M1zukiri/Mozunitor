package com.mozunitor.app.core.device

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceKeyStoreTest {

    private val prefs = MemoryPrefs()

    @Test
    fun `同一实例重复读取返回同一 key`() {
        val store = DeviceKeyStore(prefsOverride = prefs)
        val first = store.key()
        assertEquals(first, store.key())
        assertTrue(KEY_FORMAT.matches(first))
    }

    @Test
    fun `首次读取把 key 写入 prefs`() {
        val store = DeviceKeyStore(prefsOverride = prefs)
        val key = store.key()
        assertEquals(key, prefs.getString(FILE_KEY, null))
    }

    @Test
    fun `进程内多个实例共享同一 key`() {
        val first = DeviceKeyStore(prefsOverride = prefs)
        val second = DeviceKeyStore(prefsOverride = prefs)
        assertEquals(first.key(), second.key())
    }

    @Test
    fun `已有 key 时不重新生成`() {
        prefs.edit().putString(FILE_KEY, EXISTING).commit()
        val store = DeviceKeyStore(prefsOverride = prefs)
        assertEquals(EXISTING, store.key())
    }

    @Test
    fun `读取抛异常时每次返回新 key`() {
        prefs.throwOnRead = true
        val store = DeviceKeyStore(prefsOverride = prefs)
        assertNotEquals(store.key(), store.key())
    }

    private class MemoryPrefs : SharedPreferences {
        private val values = linkedMapOf<String, String>()
        var throwOnRead = false

        override fun getAll(): MutableMap<String, *> = values.toMutableMap()

        override fun getString(key: String?, defValue: String?): String? {
            if (throwOnRead) throw IllegalStateException("prefs 读取失败")
            return values[key] ?: defValue
        }

        override fun getStringSet(
            key: String?,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? = defValues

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

            override fun clear(): SharedPreferences.Editor = apply {
                pending.clear()
                removed += values.keys
            }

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

    private companion object {
        const val FILE_KEY = "device_key"
        const val EXISTING = "0123456789abcdef0123456789abcdef"
        val KEY_FORMAT = Regex("[0-9a-f]{32}")
    }
}
