package com.mozunitor.app.core.auth

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * 面板登录口令的落盘位置，只存本 PR 用到的面板口令。
 * 设备令牌（mozd_）由 pr-107 的配对流程实现，不在这里。
 *
 * Keystore 不可用时 [isPersistent] 为 false，所有写入只留在进程内存，
 * UI 必须提示用户每次重新输入。
 */
class CredentialStore(context: Context) {

    private val prefs: SharedPreferences? = runCatching {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }.getOrElse {
        Log.w(TAG, "Keystore 不可用，凭据仅保留在内存")
        null
    }

    private val memory = mutableMapOf<String, String>()

    val isPersistent: Boolean get() = prefs != null

    fun savePassword(panelId: String, password: String) {
        val key = passwordKey(panelId)
        if (prefs != null) {
            prefs.edit().putString(key, password).apply()
        } else {
            memory[key] = password
        }
    }

    fun loadPassword(panelId: String): String? {
        val key = passwordKey(panelId)
        return prefs?.getString(key, null) ?: memory[key]
    }

    fun clear(panelId: String) {
        val key = passwordKey(panelId)
        prefs?.edit()?.remove(key)?.apply()
        memory.remove(key)
    }

    fun clearAll() {
        prefs?.edit()?.clear()?.apply()
        memory.clear()
    }

    private fun passwordKey(panelId: String) = "password:$panelId"

    private companion object {
        const val TAG = "CredentialStore"
        const val FILE_NAME = "mozunitor_credentials"
    }
}
