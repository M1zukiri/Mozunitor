package com.mozunitor.app.feature.settings

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mozunitor.app.core.auth.CredentialStore
import com.mozunitor.app.core.device.DeviceBridge
import com.mozunitor.app.core.device.RootMode
import com.mozunitor.app.core.device.ShareRootState
import com.mozunitor.app.core.device.ShareRootStore
import com.mozunitor.app.core.model.PanelConfig
import com.mozunitor.app.core.panel.PanelRepository
import com.mozunitor.app.core.panel.PanelSessionRegistry
import com.mozunitor.app.core.security.TlsFingerprint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SettingsUiState(
    val pinDialogPanelId: String? = null,
    val pinInput: String = "",
    val pinError: String? = null,
    val message: String? = null,
    val shareRootName: String = ShareRootState.DEFAULT_DISPLAY_NAME,
    val shareRootIsDefault: Boolean = true,
    val shareRootError: String? = null,
    val pendingShareRootUri: Uri? = null,
    val pendingShareRootName: String = "",
)

class SettingsViewModel(
    private val repository: PanelRepository,
    private val sessions: PanelSessionRegistry,
    private val credentials: CredentialStore,
    private val shareRoots: ShareRootStore,
    private val deviceBridge: DeviceBridge,
) : ViewModel() {

    val panels: StateFlow<List<PanelConfig>> = repository.panels
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val credentialsPersistent: Boolean = credentials.isPersistent

    private val _ui = MutableStateFlow(SettingsUiState())
    val ui: StateFlow<SettingsUiState> = _ui.asStateFlow()

    private var currentShareRootUri: String? = null
    private var committing = false

    init {
        viewModelScope.launch {
            val state = withContext(Dispatchers.IO) { shareRoots.state() }
            currentShareRootUri = state.treeUri
            _ui.update {
                it.copy(
                    shareRootName = state.displayName,
                    shareRootIsDefault = state.isDefault,
                    shareRootError = when {
                        state.invalid -> "目录权限已失效，已回落默认接收目录"
                        state.unavailable -> "所选目录暂时不可用，本次回落到应用内部存储"
                        else -> null
                    },
                )
            }
            if (state.invalid || state.unavailable) deviceBridge.restart()
        }
    }

    fun openPinDialog(panelId: String) = _ui.update {
        it.copy(pinDialogPanelId = panelId, pinInput = "", pinError = null)
    }

    fun closePinDialog() = _ui.update { it.copy(pinDialogPanelId = null, pinInput = "", pinError = null) }

    fun setPinInput(value: String) = _ui.update { it.copy(pinInput = value, pinError = null) }

    /** 手动录入指纹：只接受 64 位十六进制，不做其它猜测。 */
    fun savePin() {
        val state = _ui.value
        val panelId = state.pinDialogPanelId ?: return
        val normalized = TlsFingerprint.normalize(state.pinInput)
        if (normalized == null) {
            _ui.update { it.copy(pinError = "指纹必须是 64 位十六进制（可带冒号）") }
            return
        }
        viewModelScope.launch {
            val found = repository.setPin(panelId, normalized)
            sessions.invalidate(panelId)
            _ui.update {
                if (found) {
                    it.copy(pinDialogPanelId = null, pinInput = "", pinError = null, message = "指纹已更新")
                } else {
                    it.copy(pinError = "面板不存在")
                }
            }
        }
    }

    /** 只校验新目录，等用户选择切根方式后才落盘。 */
    fun selectShareRoot(uri: Uri) {
        viewModelScope.launch {
            val previous = _ui.value.pendingShareRootUri
            try {
                val prepared = withContext(Dispatchers.IO) { shareRoots.prepare(uri) }
                if (previous != null && previous != prepared.uri) {
                    withContext(Dispatchers.IO) { runCatching { shareRoots.releasePermission(previous) } }
                }
                _ui.update {
                    it.copy(
                        pendingShareRootUri = prepared.uri,
                        pendingShareRootName = prepared.displayName,
                        shareRootError = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SecurityException) {
                _ui.update {
                    it.copy(
                        pendingShareRootUri = null,
                        pendingShareRootName = "",
                        shareRootError = "无法获得目录读写权限，请重新选择",
                    )
                }
            } catch (e: Exception) {
                _ui.update {
                    it.copy(
                        pendingShareRootUri = null,
                        pendingShareRootName = "",
                        shareRootError = "选择目录失败：${e.message ?: "未知错误"}",
                    )
                }
            }
        }
    }

    fun commitShareRoot(mode: RootMode) {
        val uri = _ui.value.pendingShareRootUri ?: return
        committing = true
        viewModelScope.launch {
            try {
                val state = withContext(Dispatchers.IO) { shareRoots.commit(uri, mode) }
                currentShareRootUri = state.treeUri
                _ui.update {
                    it.copy(
                        shareRootName = state.displayName,
                        shareRootIsDefault = state.isDefault,
                        shareRootError = null,
                        pendingShareRootUri = null,
                        pendingShareRootName = "",
                        message = when (mode) {
                            RootMode.CARRY -> "已切换；下一轮同步会把本地文件传到新目录"
                            RootMode.FRESH -> "已切换；本地文件保留，不再同步到新目录"
                        },
                    )
                }
                try {
                    deviceBridge.restart()
                } catch (e: Exception) {
                    _ui.update {
                        it.copy(shareRootError = "已切换，但通道重启失败；下次启动生效")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SecurityException) {
                runCatching { withContext(Dispatchers.IO) { shareRoots.cancel(uri) } }
                _ui.update {
                    it.copy(
                        pendingShareRootUri = null,
                        pendingShareRootName = "",
                        shareRootError = "无法获得目录读写权限，请重新选择",
                    )
                }
            } catch (e: Exception) {
                runCatching { withContext(Dispatchers.IO) { shareRoots.cancel(uri) } }
                _ui.update {
                    it.copy(
                        pendingShareRootUri = null,
                        pendingShareRootName = "",
                        shareRootError = "选择目录失败：${e.message ?: "未知错误"}",
                    )
                }
            } finally {
                committing = false
            }
        }
    }

    fun cancelShareRootSelection() {
        val uri = _ui.value.pendingShareRootUri ?: return
        _ui.update { it.copy(pendingShareRootUri = null, pendingShareRootName = "") }
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                runCatching { shareRoots.cancel(uri) }
            }
        }
    }

    override fun onCleared() {
        val pending = _ui.value.pendingShareRootUri ?: return
        if (!committing && pending.toString() != currentShareRootUri) {
            shareRoots.releasePermission(pending)
        }
    }

    fun resetShareRoot() {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { shareRoots.reset() }
                currentShareRootUri = null
                _ui.update {
                    it.copy(
                        shareRootName = ShareRootState.DEFAULT_DISPLAY_NAME,
                        shareRootIsDefault = true,
                        shareRootError = null,
                        pendingShareRootUri = null,
                        pendingShareRootName = "",
                        message = "已恢复默认接收目录；若通道在运行会重启它",
                    )
                }
                deviceBridge.restart()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.update { it.copy(shareRootError = "恢复默认目录失败：${e.message ?: "未知错误"}") }
            }
        }
    }

    fun clearSessions() {
        sessions.clearAll()
        _ui.update { it.copy(message = "已清除所有内存会话") }
    }

    fun dismissMessage() = _ui.update { it.copy(message = null) }

    companion object {
        fun factory(
            repository: PanelRepository,
            sessions: PanelSessionRegistry,
            credentials: CredentialStore,
            shareRoots: ShareRootStore,
            deviceBridge: DeviceBridge,
        ) = viewModelFactory {
            initializer { SettingsViewModel(repository, sessions, credentials, shareRoots, deviceBridge) }
        }
    }
}
