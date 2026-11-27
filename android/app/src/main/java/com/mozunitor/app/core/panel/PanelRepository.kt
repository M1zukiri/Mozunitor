package com.mozunitor.app.core.panel

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.mozunitor.app.core.model.PanelConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

private val Context.panelDataStore: DataStore<Preferences> by preferencesDataStore(name = "mozunitor_panels")

/**
 * 面板配置持久化：地址、用户名、固定指纹存 DataStore。
 * 会话 Cookie 与 CSRF 不在这里，只在内存里。
 */
class PanelRepository(
    context: Context,
    private val json: Json,
) {
    private val store = context.applicationContext.panelDataStore
    private val serializer = ListSerializer(PanelConfig.serializer())

    val panels: Flow<List<PanelConfig>> = store.data.map { prefs -> decode(prefs[PANELS]) }

    val activePanelId: Flow<String?> = store.data.map { it[ACTIVE] }

    suspend fun add(panel: PanelConfig) {
        store.edit { prefs ->
            val current = decode(prefs[PANELS])
            if (current.any { it.id == panel.id }) error("面板已存在")
            prefs[PANELS] = json.encodeToString(serializer, current + panel)
        }
    }

    suspend fun update(panel: PanelConfig) {
        store.edit { prefs ->
            val current = decode(prefs[PANELS])
            prefs[PANELS] = json.encodeToString(
                serializer,
                current.map { if (it.id == panel.id) panel else it },
            )
        }
    }

    suspend fun remove(id: String) {
        store.edit { prefs ->
            val current = decode(prefs[PANELS])
            prefs[PANELS] = json.encodeToString(serializer, current.filterNot { it.id == id })
            if (prefs[ACTIVE] == id) prefs.remove(ACTIVE)
        }
    }

    /** 手动录入或重新固定指纹，只接受 64 位十六进制。 */
    suspend fun setPin(id: String, certSha256: String): Boolean {
        val normalized = com.mozunitor.app.core.security.TlsFingerprint.normalize(certSha256) ?: return false
        var found = false
        store.edit { prefs ->
            val current = decode(prefs[PANELS])
            found = current.any { it.id == id }
            prefs[PANELS] = json.encodeToString(
                serializer,
                current.map { if (it.id == id) it.copy(certSha256 = normalized) else it },
            )
        }
        return found
    }

    suspend fun setActive(id: String?) {
        store.edit { prefs ->
            if (id == null) prefs.remove(ACTIVE) else prefs[ACTIVE] = id
        }
    }

    private fun decode(raw: String?): List<PanelConfig> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString(serializer, raw) }.getOrDefault(emptyList())
    }

    private companion object {
        val PANELS = stringPreferencesKey("panels_json")
        val ACTIVE = stringPreferencesKey("active_panel_id")
    }
}
