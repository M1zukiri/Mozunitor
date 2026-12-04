package com.mozunitor.app.feature.login

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mozunitor.app.core.auth.CredentialStore
import com.mozunitor.app.core.model.ApiError
import com.mozunitor.app.core.model.PanelConfig
import com.mozunitor.app.core.model.describe
import com.mozunitor.app.core.network.PanelHttpClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class LoginUiState(
    val username: String = "",
    val password: String = "",
    val rememberPassword: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null,
    val hostnameMismatch: String? = null,
    val success: Boolean = false,
)

class LoginViewModel(
    private val panel: PanelConfig,
    private val client: PanelHttpClient,
    private val credentials: CredentialStore,
) : ViewModel() {

    private val _ui = MutableStateFlow(
        LoginUiState(
            username = panel.username,
            password = credentials.loadPassword(panel.id).orEmpty(),
            rememberPassword = credentials.loadPassword(panel.id) != null,
        ),
    )
    val ui: StateFlow<LoginUiState> = _ui.asStateFlow()

    val panelName: String get() = panel.name

    /** Keystore 是否可用，决定「记住口令」的实际含义。 */
    val credentialsPersistent: Boolean get() = credentials.isPersistent

    fun setUsername(value: String) = _ui.update { it.copy(username = value, error = null) }

    fun setPassword(value: String) = _ui.update { it.copy(password = value, error = null) }

    fun setRememberPassword(value: Boolean) = _ui.update { it.copy(rememberPassword = value) }

    fun login() {
        val state = _ui.value
        if (state.loading) return
        val inputError = loginInputError(state.username)
        if (inputError != null) {
            _ui.update { it.copy(error = inputError) }
            return
        }
        viewModelScope.launch {
            _ui.update { it.copy(loading = true, error = null) }
            val loginError = client.login(state.username.trim(), state.password)
            if (loginError != null) {
                _ui.update { it.copy(loading = false, error = loginError.describe()) }
                return@launch
            }

            when (val pinError = client.verifyServerPin()) {
                null -> finishLogin(state.rememberPassword)
                ApiError.PinMismatch -> _ui.update {
                    it.copy(
                        loading = false,
                        error = "服务端上报的证书指纹与固定值不一致，连接已阻断。请重新探测指纹后再登录。",
                    )
                }
                ApiError.Unauthorized -> _ui.update {
                    it.copy(loading = false, error = "登录状态无效，请重试")
                }
                // 只读账号的 403 已在 verifyServerPin 里按首连指纹放行并返回 null。
                else -> {
                    client.clearSession()
                    _ui.update {
                        it.copy(
                            loading = false,
                            error = "无法核对服务端证书指纹：${pinError.describe()}。请重试。",
                        )
                    }
                }
            }
        }
    }

    private fun finishLogin(rememberPassword: Boolean) {
        if (rememberPassword && _ui.value.password.isNotEmpty()) {
            credentials.savePassword(panel.id, _ui.value.password)
        } else {
            credentials.clear(panel.id)
        }
        _ui.update {
            it.copy(loading = false, success = true, hostnameMismatch = client.hostnameMismatch)
        }
    }

    companion object {
        fun factory(
            panel: PanelConfig,
            client: PanelHttpClient,
            credentials: CredentialStore,
        ) = viewModelFactory {
            initializer { LoginViewModel(panel, client, credentials) }
        }
    }
}

internal fun loginInputError(username: String): String? =
    if (username.isBlank()) "请输入用户名" else null
