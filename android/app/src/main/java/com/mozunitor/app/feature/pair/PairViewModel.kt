package com.mozunitor.app.feature.pair

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mozunitor.app.AppContainer
import com.mozunitor.app.core.device.ChannelStatus
import com.mozunitor.app.core.device.DeviceBridge
import com.mozunitor.app.core.device.DeviceCredentials
import com.mozunitor.app.core.device.DeviceTokenStore
import com.mozunitor.app.core.device.PairingClient
import com.mozunitor.app.core.device.PairingResult
import com.mozunitor.app.core.device.PairingStep
import com.mozunitor.app.core.model.ApiError
import com.mozunitor.app.core.model.PanelConfig
import com.mozunitor.app.core.model.describe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class PairUiState(
    val selectedPanelId: String = "",
    val deviceName: String = "Android 设备",
    val password: String = "",
    val rememberPassword: Boolean = true,
    val hasStoredPassword: Boolean = false,
    val pairing: Boolean = false,
    val message: String? = null,
    val error: String? = null,
)

class PairViewModel(
    private val container: AppContainer,
    private val bridge: DeviceBridge,
    private val store: DeviceTokenStore,
) : ViewModel() {

    val panels: StateFlow<List<PanelConfig>> = container.panels.panels
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _devices = MutableStateFlow(store.list())
    val devices: StateFlow<List<DeviceCredentials>> = _devices.asStateFlow()

    private val _ui = MutableStateFlow(PairUiState())
    val ui: StateFlow<PairUiState> = _ui.asStateFlow()

    val channel: StateFlow<ChannelStatus> = bridge.status
    val active: StateFlow<DeviceCredentials?> = bridge.active
    val persistent: Boolean get() = store.isPersistent

    init {
        viewModelScope.launch {
            panels.collect { list ->
                val current = _ui.value.selectedPanelId
                if (list.none { it.id == current }) {
                    val next = list.firstOrNull()?.id.orEmpty()
                    _ui.update {
                        it.copy(
                            selectedPanelId = next,
                            hasStoredPassword = next.isNotEmpty() && storedPassword(next) != null,
                            password = "",
                            error = null,
                        )
                    }
                }
            }
        }
    }

    fun selectPanel(panelId: String) {
        _ui.update {
            it.copy(
                selectedPanelId = panelId,
                hasStoredPassword = storedPassword(panelId) != null,
                password = "",
                error = null,
                message = null,
            )
        }
    }

    fun setDeviceName(value: String) = _ui.update { it.copy(deviceName = value) }

    fun setPassword(value: String) = _ui.update { it.copy(password = value) }

    fun setRememberPassword(value: Boolean) = _ui.update { it.copy(rememberPassword = value) }

    fun pair() {
        val state = _ui.value
        if (state.pairing) return
        val panel = panels.value.firstOrNull { it.id == state.selectedPanelId }
        if (panel == null) {
            _ui.update { it.copy(error = "请先选择面板") }
            return
        }
        if (panel.username.isBlank()) {
            _ui.update { it.copy(error = "该面板没有用户名，请先在登录页填写") }
            return
        }
        val typed = state.password
        val password = typed.ifEmpty { storedPassword(panel.id).orEmpty() }
        if (password.isEmpty()) {
            _ui.update { it.copy(error = "请输入登录口令") }
            return
        }

        _ui.update { it.copy(pairing = true, error = null, message = null) }
        viewModelScope.launch {
            val result = PairingClient(panel, container.json, password).pair(state.deviceName)
            when (result) {
                is PairingResult.Success -> {
                    if (state.rememberPassword && typed.isNotEmpty()) {
                        withContext(Dispatchers.IO) {
                            container.credentials.savePassword(panel.id, typed)
                        }
                    }
                    withContext(Dispatchers.IO) { store.save(result.credentials) }
                    _devices.value = store.list()
                    bridge.start(result.credentials)
                    _ui.update {
                        it.copy(
                            pairing = false,
                            password = "",
                            hasStoredPassword = storedPassword(panel.id) != null,
                            message = "配对成功，设备令牌已加密保存",
                        )
                    }
                }

                is PairingResult.Failure -> {
                    _ui.update {
                        it.copy(pairing = false, error = describe(result.step, result.error))
                    }
                }
            }
        }
    }

    fun startChannel(credentials: DeviceCredentials) {
        bridge.start(credentials)
        _ui.update { it.copy(error = null, message = "通道已启动：${credentials.deviceName}") }
    }

    fun stopChannel() {
        bridge.stop()
        _ui.update { it.copy(error = null, message = "通道已停止") }
    }

    fun forget(credentials: DeviceCredentials) {
        viewModelScope.launch {
            if (bridge.active.value?.deviceId == credentials.deviceId) bridge.stop()
            withContext(Dispatchers.IO) {
                store.remove(credentials.panelId, credentials.deviceId)
            }
            _devices.value = store.list()
            _ui.update {
                it.copy(error = null, message = "已移除设备：${credentials.deviceName}")
            }
        }
    }

    private fun storedPassword(panelId: String): String? =
        container.credentials.loadPassword(panelId)

    private fun describe(step: PairingStep, error: ApiError): String {
        val prefix = when (step) {
            PairingStep.LOGIN -> "登录失败"
            PairingStep.START -> "发起配对失败"
            PairingStep.COMPLETE -> "确认配对失败"
        }
        val detail = when (error) {
            is ApiError.Forbidden -> error.detail ?: "权限不足"
            is ApiError.Server -> error.detail ?: "服务端返回 ${error.code}"
            is ApiError.Network -> error.detail ?: "网络不可用"
            else -> error.describe()
        }
        return "$prefix：$detail"
    }

    companion object {
        fun factory(
            container: AppContainer,
            bridge: DeviceBridge,
            store: DeviceTokenStore,
        ) = viewModelFactory {
            initializer { PairViewModel(container, bridge, store) }
        }
    }
}
