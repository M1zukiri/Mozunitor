package com.mozunitor.app.feature.pair

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mozunitor.app.AppContainer
import com.mozunitor.app.core.device.ChannelPhase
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
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class PairUiState(
    val selectedPanelId: String = "",
    val deviceName: String = "Android 设备",
    val code: String = "",
    val pairing: Boolean = false,
    val message: String? = null,
    val error: String? = null,
)

class PairViewModel(
    private val container: AppContainer,
) : ViewModel() {

    private val bridge: DeviceBridge = container.deviceBridge
    private val store: DeviceTokenStore = container.deviceTokens

    val panels: StateFlow<List<PanelConfig>> = container.panels.panels
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _devices = MutableStateFlow<List<DeviceCredentials>>(emptyList())
    val devices: StateFlow<List<DeviceCredentials>> = _devices.asStateFlow()

    private val _invalidDevices = MutableStateFlow<List<DeviceCredentials>>(emptyList())
    val invalidDevices: StateFlow<List<DeviceCredentials>> = _invalidDevices.asStateFlow()

    private val _persistent = MutableStateFlow(true)
    val persistent: StateFlow<Boolean> = _persistent.asStateFlow()

    private val _ui = MutableStateFlow(PairUiState())
    val ui: StateFlow<PairUiState> = _ui.asStateFlow()

    val channel: StateFlow<ChannelStatus> = bridge.status
    val active: StateFlow<DeviceCredentials?> = bridge.active

    init {
        viewModelScope.launch {
            panels.collect { list ->
                val current = _ui.value.selectedPanelId
                if (list.none { it.id == current }) {
                    _ui.update { it.copy(selectedPanelId = list.firstOrNull()?.id.orEmpty(), error = null) }
                }
            }
        }
        viewModelScope.launch {
            val loaded = reload()
            _devices.value = loaded
            if (bridge.active.value == null && loaded.isNotEmpty()) {
                bridge.start(loaded.first())
            }
        }
        viewModelScope.launch {
            // 首次发射是订阅时的当前值；若它在注册前已自增，则与快照不同，仍会重读
            var handledVersion = store.version.value
            store.version.collect { version ->
                if (version == handledVersion) return@collect
                handledVersion = version
                val previous = _devices.value
                val loaded = reload()
                _devices.value = loaded
                if (shouldStopChannel(bridge.active.value, loaded)) bridge.stop()
                val invalid = invalidatedDevices(previous, loaded, bridge.status.value)
                _invalidDevices.update { current ->
                    val stale = current.filterNot { old -> loaded.any { sameDevice(it, old) } }
                    (stale + invalid).distinctBy { it.panelId to it.deviceId }
                }
            }
        }
    }

    private suspend fun reload(): List<DeviceCredentials> = withContext(Dispatchers.IO) {
        _persistent.value = store.isPersistent
        store.list()
    }

    fun selectPanel(panelId: String) {
        _ui.update { it.copy(selectedPanelId = panelId, error = null, message = null) }
    }

    fun setDeviceName(value: String) = _ui.update { it.copy(deviceName = value) }

    fun setCode(value: String) = _ui.update { it.copy(code = value) }

    fun pair() {
        val state = _ui.value
        if (state.pairing) return
        val panel = panels.value.firstOrNull { it.id == state.selectedPanelId }
        if (panel == null) {
            _ui.update { it.copy(error = "请先选择面板") }
            return
        }
        if (!panel.hasPin) {
            _ui.update { it.copy(error = "该面板还没有固定证书指纹，请先在面板页完成探测") }
            return
        }
        if (state.code.isBlank()) {
            _ui.update { it.copy(error = "请输入桌面面板生成的配对码") }
            return
        }

        _ui.update { it.copy(pairing = true, error = null, message = null) }
        viewModelScope.launch {
            val result = PairingClient(panel, container.json).pair(state.code, state.deviceName)
            when (result) {
                is PairingResult.Success -> {
                    withContext(Dispatchers.IO) { store.save(result.credentials) }
                    _devices.value = withContext(Dispatchers.IO) { store.list() }
                    _persistent.value = withContext(Dispatchers.IO) { store.isPersistent }
                    bridge.start(result.credentials)
                    _ui.update {
                        it.copy(
                            pairing = false,
                            code = "",
                            message = if (_persistent.value) {
                                "配对成功，设备令牌已加密保存"
                            } else {
                                "配对成功；本机 Keystore 不可用，令牌只保存在内存中，重启后需要重新配对"
                            },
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
            _invalidDevices.update { list -> list.filterNot { sameDevice(it, credentials) } }
            withContext(Dispatchers.IO) {
                store.remove(credentials.panelId, credentials.deviceId)
            }
            _devices.value = withContext(Dispatchers.IO) { store.list() }
            _ui.update {
                it.copy(error = null, message = "已移除设备：${credentials.deviceName}")
            }
        }
    }

    private fun describe(step: PairingStep, error: ApiError): String {
        val prefix = when (step) {
            PairingStep.COMPLETE -> "配对失败"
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
        fun factory(container: AppContainer) = viewModelFactory {
            initializer { PairViewModel(container) }
        }
    }
}

/**
 * 活动通道所用的令牌是否已经不在列表里。
 *
 * 同步页收到 401 会删掉令牌；返回 true 时调用方必须停掉通道，
 * 不再拿被吊销的令牌继续轮询。
 */
internal fun shouldStopChannel(
    active: DeviceCredentials?,
    devices: List<DeviceCredentials>,
): Boolean = active != null && devices.none {
    it.panelId == active.panelId && it.deviceId == active.deviceId
}

internal fun sameDevice(a: DeviceCredentials, b: DeviceCredentials): Boolean =
    a.panelId == b.panelId && a.deviceId == b.deviceId

/**
 * 通道因令牌被拒终止时，[previous] 中已不在 [loaded] 里的设备就是刚被删掉令牌的设备。
 */
internal fun invalidatedDevices(
    previous: List<DeviceCredentials>,
    loaded: List<DeviceCredentials>,
    status: ChannelStatus,
): List<DeviceCredentials> {
    if (status.phase != ChannelPhase.FAILED || !status.tokenRejected) return emptyList()
    return previous.filter { old -> loaded.none { sameDevice(it, old) } }
}

internal data class DeviceRowState(
    val credentials: DeviceCredentials,
    val running: Boolean,
    val tokenInvalid: Boolean,
) {
    val canStart: Boolean get() = !running && !tokenInvalid
    val canStop: Boolean get() = running
}

internal fun deviceRows(
    devices: List<DeviceCredentials>,
    invalidDevices: List<DeviceCredentials>,
    active: DeviceCredentials?,
): List<DeviceRowState> {
    val rows = devices.map { device ->
        DeviceRowState(
            credentials = device,
            running = active?.deviceId == device.deviceId,
            tokenInvalid = false,
        )
    }
    val invalid = invalidDevices
        .filter { item -> devices.none { sameDevice(it, item) } }
        .map { DeviceRowState(credentials = it, running = false, tokenInvalid = true) }
    return rows + invalid
}
