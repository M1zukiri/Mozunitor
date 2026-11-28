package com.mozunitor.app.core.device

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.flow.first
import java.io.File

private val Context.shareRootDataStore by preferencesDataStore(name = "mozunitor_share_root")

/**
 * 接收目录的当前选择。
 *
 * [invalid] 表示持久化授权确实不在了，选择已被清除；[unavailable] 表示授权还在，
 * 但这次 provider 查询失败（未挂载、刚重启等），只回落本次使用，选择保留待下次重试。
 */
data class ShareRootState(
    val displayName: String = DEFAULT_DISPLAY_NAME,
    val treeUri: String? = null,
    val invalid: Boolean = false,
    val unavailable: Boolean = false,
) {
    val isDefault: Boolean get() = treeUri == null

    companion object {
        const val DEFAULT_DISPLAY_NAME = "应用内部存储"
    }
}

/** 持久化选择在本轮的处置方式。 */
internal enum class ShareRootCheck { DEFAULT, USE_SAF, KEEP_FALLBACK, CLEAR }

/**
 * 只按「持久化授权是否存在」判定失效：目录暂时不可用不算失效，不能删用户的选择。
 */
internal fun checkShareRoot(
    storedUri: String?,
    parsed: Boolean,
    hasPersistedPermission: Boolean,
    documentUsable: Boolean,
): ShareRootCheck = when {
    storedUri == null -> ShareRootCheck.DEFAULT
    !parsed -> ShareRootCheck.CLEAR
    !hasPersistedPermission -> ShareRootCheck.CLEAR
    documentUsable -> ShareRootCheck.USE_SAF
    else -> ShareRootCheck.KEEP_FALLBACK
}

/**
 * 接收目录的持久化：DataStore 存 SAF 树 URI 与展示名，权限走
 * `takePersistableUriPermission`。每次桥启动时重新校验，授权确实失效就清掉选择并回落默认根。
 */
class ShareRootStore(context: Context) {

    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver
    private val store = appContext.shareRootDataStore

    fun defaultRoot(): File = File(appContext.filesDir, DeviceBridge.SHARE_DIR)

    suspend fun state(): ShareRootState {
        val prefs = store.data.first()
        val uriString = prefs[TREE_URI]
        val uri = uriString?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val permitted = uri != null && hasPersistedPermission(uri)
        val documentUsable = if (uri != null && permitted) usable(uri) else false
        val name = prefs[DISPLAY_NAME] ?: ShareRootState.DEFAULT_DISPLAY_NAME
        return when (checkShareRoot(uriString, uri != null, permitted, documentUsable)) {
            ShareRootCheck.DEFAULT -> ShareRootState()
            ShareRootCheck.CLEAR -> {
                clearSelection()
                if (uriString != null) release(uriString)
                ShareRootState(invalid = true)
            }
            ShareRootCheck.KEEP_FALLBACK ->
                ShareRootState(displayName = name, treeUri = uriString, unavailable = true)
            ShareRootCheck.USE_SAF -> ShareRootState(displayName = name, treeUri = uriString)
        }
    }

    suspend fun select(uri: Uri): ShareRootState {
        resolver.takePersistableUriPermission(uri, FLAGS)

        val previous = store.data.first()[TREE_URI]
        if (previous != null && previous != uri.toString()) release(previous)

        val name = displayName(uri)
        store.edit { prefs ->
            prefs[TREE_URI] = uri.toString()
            prefs[DISPLAY_NAME] = name
        }
        return ShareRootState(displayName = name, treeUri = uri.toString())
    }

    suspend fun reset() {
        val previous = store.data.first()[TREE_URI]
        clearSelection()
        if (previous != null) release(previous)
    }

    /** 无选择、授权失效或本次 provider 不可用时返回应用私有目录。 */
    suspend fun backend(): ShareBackend {
        val state = state()
        val uriString = state.treeUri
        if (uriString == null || state.unavailable) return FileShareBackend(defaultRoot())
        return SafShareBackend(appContext, Uri.parse(uriString))
    }

    private suspend fun clearSelection() {
        store.edit { prefs ->
            prefs.remove(TREE_URI)
            prefs.remove(DISPLAY_NAME)
        }
    }

    private fun release(uriString: String) {
        runCatching { resolver.releasePersistableUriPermission(Uri.parse(uriString), FLAGS) }
    }

    private fun hasPersistedPermission(uri: Uri): Boolean =
        resolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission && it.isWritePermission
        }

    private fun usable(uri: Uri): Boolean = runCatching {
        val document = DocumentFile.fromTreeUri(appContext, uri) ?: return@runCatching false
        document.isDirectory && document.canRead() && document.canWrite()
    }.getOrDefault(false)

    private fun displayName(uri: Uri): String = runCatching {
        DocumentFile.fromTreeUri(appContext, uri)?.name
    }.getOrNull()?.takeIf { it.isNotBlank() }
        ?: uri.lastPathSegment?.takeIf { it.isNotBlank() }
        ?: "已选目录"

    private companion object {
        val FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val TREE_URI = stringPreferencesKey("tree_uri")
        val DISPLAY_NAME = stringPreferencesKey("display_name")
    }
}
