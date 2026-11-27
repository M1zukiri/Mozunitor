package com.mozunitor.app.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mozunitor.app.core.auth.CredentialStore
import com.mozunitor.app.core.model.PanelConfig
import com.mozunitor.app.core.panel.PanelRepository
import com.mozunitor.app.core.panel.PanelSessionRegistry
import com.mozunitor.app.core.security.TlsFingerprint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SettingsUiState(
    val pinDialogPanelId: String? = null,
    val pinInput: String = "",
    val pinError: String? = null,
    val message: String? = null,
)

class SettingsViewModel(
    private val repository: PanelRepository,
    private val sessions: PanelSessionRegistry,
    private val credentials: CredentialStore,
) : ViewModel() {

    val panels: StateFlow<List<PanelConfig>> = repository.panels
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val credentialsPersistent: Boolean = credentials.isPersistent

    private val _ui = MutableStateFlow(SettingsUiState())
    val ui: StateFlow<SettingsUiState> = _ui.asStateFlow()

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
        ) = viewModelFactory {
            initializer { SettingsViewModel(repository, sessions, credentials) }
        }
    }
}
