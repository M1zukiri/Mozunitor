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
import java.security.MessageDigest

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

/** 换接收目录时，桌面同步任务对旧目录本地文件的处理方式。 */
enum class RootMode(val wire: String) {
    CARRY("carry"),
    FRESH("fresh");

    companion object {
        fun fromWire(value: String?): RootMode? = when (value?.trim()?.lowercase()) {
            CARRY.wire -> CARRY
            FRESH.wire -> FRESH
            else -> null
        }
    }
}

/** 已校验、尚未落盘的新目录。 */
data class PreparedShareRoot(val uri: Uri, val displayName: String)

/** 应用内部存储的固定根指纹。 */
internal const val INTERNAL_ROOT_ID = "internal"

/** SAF 根指纹：treeUri 的 SHA-256 前 16 位小写十六进制。 */
internal fun rootIdFor(treeUri: String?): String {
    if (treeUri.isNullOrBlank()) return INTERNAL_ROOT_ID
    return MessageDigest.getInstance("SHA-256")
        .digest(treeUri.toByteArray(Charsets.UTF_8))
        .hex()
        .take(16)
}

/** 接收后端携带的根身份，随 manifest_sig 应答返回给桌面。 */
internal interface RootIdentity {
    val rootId: String
    val rootMode: RootMode?
}

internal class IdentifiedShareBackend(
    delegate: ShareBackend,
    override val rootId: String,
    override val rootMode: RootMode?,
) : ShareBackend by delegate, RootIdentity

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

    /** 校验并暂存新目录；落盘由 [commit] 完成，期间当前根不变。 */
    suspend fun prepare(uri: Uri): PreparedShareRoot {
        resolver.takePersistableUriPermission(uri, FLAGS)
        if (!usable(uri)) {
            val current = store.data.first()[TREE_URI]
            if (current != uri.toString()) release(uri.toString())
            throw IllegalArgumentException("目录不可读写")
        }
        return PreparedShareRoot(uri, displayName(uri))
    }

    /** 落盘新根与切根方式，此后 [backend] 才切换到新目录。 */
    suspend fun commit(uri: Uri, mode: RootMode): ShareRootState {
        resolver.takePersistableUriPermission(uri, FLAGS)
        if (!usable(uri)) throw IllegalArgumentException("目录不可读写")

        val previous = store.data.first()[TREE_URI]
        if (previous != null && previous != uri.toString()) release(previous)

        val name = displayName(uri)
        store.edit { prefs ->
            prefs[TREE_URI] = uri.toString()
            prefs[DISPLAY_NAME] = name
            prefs[ROOT_ID] = rootIdFor(uri.toString())
            prefs[ROOT_MODE] = mode.wire
        }
        return ShareRootState(displayName = name, treeUri = uri.toString())
    }

    /** 取消未落盘的选择，释放为它拿到的持久化权限。 */
    suspend fun cancel(uri: Uri) {
        val current = store.data.first()[TREE_URI]
        if (current != uri.toString()) release(uri.toString())
    }

    /** 释放 prepare 拿到但尚未 commit 的持久化权限。 */
    fun releasePermission(uri: Uri) {
        release(uri.toString())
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
        if (uriString == null || state.unavailable) {
            return IdentifiedShareBackend(FileShareBackend(defaultRoot()),
                                          INTERNAL_ROOT_ID, null)
        }
        val prefs = store.data.first()
        return IdentifiedShareBackend(
            SafShareBackend(appContext, Uri.parse(uriString)),
            prefs[ROOT_ID] ?: rootIdFor(uriString),
            RootMode.fromWire(prefs[ROOT_MODE]),
        )
    }

    private suspend fun clearSelection() {
        store.edit { prefs ->
            prefs.remove(TREE_URI)
            prefs.remove(DISPLAY_NAME)
            prefs.remove(ROOT_ID)
            prefs.remove(ROOT_MODE)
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
        val ROOT_ID = stringPreferencesKey("root_id")
        val ROOT_MODE = stringPreferencesKey("root_mode")
    }
}
