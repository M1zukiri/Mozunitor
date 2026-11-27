package com.mozunitor.app.feature.links

import android.content.Context

/** 「允许外部打开」按面板独立保存，默认关闭。 */
class LinksSettingsStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun allowExternal(panelId: String): Boolean = prefs.getBoolean(key(panelId), false)

    fun setAllowExternal(panelId: String, allow: Boolean) {
        prefs.edit().putBoolean(key(panelId), allow).apply()
    }

    private fun key(panelId: String) = "allow_external:$panelId"

    private companion object {
        const val FILE = "mozunitor_links"
    }
}
