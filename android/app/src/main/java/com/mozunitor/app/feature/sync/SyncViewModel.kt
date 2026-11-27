package com.mozunitor.app.feature.sync

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mozunitor.app.AppContainer
import com.mozunitor.app.R
import com.mozunitor.app.core.device.DeviceApiError
import com.mozunitor.app.core.device.DeviceCredentials
import com.mozunitor.app.core.device.DeviceResult
import com.mozunitor.app.core.device.DeviceSyncApi
import com.mozunitor.app.core.device.SyncApi
import com.mozunitor.app.core.device.SyncConflict
import com.mozunitor.app.core.device.SyncTask
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

fun deviceKey(credentials: DeviceCredentials): String =
    "${credentials.panelId}/${credentials.deviceId}"

data class SyncUiState(
    val devices: List<DeviceCredentials> = emptyList(),
    val selectedKey: String = "",
    val tab: SyncTab = SyncTab.TASKS,
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val loaded: Boolean = false,
    val offline: Boolean = false,
    val deviceName: String = "",
    val tasks: List<SyncTask> = emptyList(),
    val conflicts: List<SyncConflict> = emptyList(),
    val conflictsLoaded: Boolean = false,
    val conflictsLoading: Boolean = false,
    val conflictsError: SyncMessage? = null,
    val truncated: Boolean = false,
    val pendingTaskId: String = "",
    val tokenExpired: Boolean = false,
    val error: SyncMessage? = null,
    val notice: SyncMessage? = null,
) {
    val selected: DeviceCredentials?
        get() = devices.firstOrNull { deviceKey(it) == selectedKey } ?: devices.firstOrNull()

    val busy: Boolean
        get() = pendingTaskId.isNotBlank() || loading || refreshing
}

class SyncViewModel(
    private val loadCredentials: () -> List<DeviceCredentials>,
    private val apiFor: (DeviceCredentials) -> SyncApi,
    private val onTokenInvalid: (DeviceCredentials) -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val pollIntervalMs: Long = POLL_INTERVAL_MS,
) : ViewModel() {

    private val _ui = MutableStateFlow(SyncUiState())
    val ui: StateFlow<SyncUiState> = _ui.asStateFlow()

    private var pollJob: Job? = null
    private var visible = false
    private var tasksInFlight = false
    private var conflictsInFlight = false

    /** 每次切换设备或清掉令牌自增；晚到的旧请求按此丢弃。 */
    @Volatile
    private var generation = 0

    private data class ApiKey(
        val panelId: String,
        val deviceId: String,
        val fingerprint: String,
        val token: String,
    )

    /** 同一设备的 OkHttpClient 复用；令牌或指纹变化时换新，旧连接在替换时收尾。 */
    private val apiCache = HashMap<ApiKey, SyncApi>()

    fun onVisible() {
        if (visible) {
            refresh()
            return
        }
        visible = true
        _ui.update { it.copy(tokenExpired = false) }
        viewModelScope.launch {
            reloadDevices()
            loadCurrent(silent = false)
            if (visible && !_ui.value.tokenExpired) startPolling()
        }
    }

    fun onHidden() {
        visible = false
        pollJob?.cancel()
        pollJob = null
    }

    /** 配对页返回后重新读取令牌并立即刷新。 */
    fun retry() {
        _ui.update { it.copy(tokenExpired = false, error = null, notice = null) }
        viewModelScope.launch {
            reloadDevices()
            loadCurrent(silent = false)
            if (visible && !_ui.value.tokenExpired) startPolling()
        }
    }

    fun refresh() {
        if (_ui.value.tokenExpired) return
        viewModelScope.launch { loadCurrent(silent = false) }
    }

    fun selectTab(tab: SyncTab) {
        if (_ui.value.tab == tab) return
        _ui.update { it.copy(tab = tab, error = null, notice = null) }
        viewModelScope.launch {
            when (tab) {
                SyncTab.TASKS -> if (!_ui.value.loaded) loadTasks(silent = false)
                SyncTab.CONFLICTS -> if (!_ui.value.conflictsLoaded) {
                    loadConflicts(silent = false)
                }
            }
        }
    }

    fun selectDevice(key: String) {
        if (_ui.value.selectedKey == key) return
        generation++
        tasksInFlight = false
        conflictsInFlight = false
        _ui.update {
            it.copy(
                selectedKey = key,
                tasks = emptyList(),
                loaded = false,
                conflicts = emptyList(),
                conflictsLoaded = false,
                conflictsError = null,
                error = null,
                notice = null,
                offline = false,
            )
        }
        viewModelScope.launch { loadCurrent(silent = false) }
    }

    fun operate(action: SyncAction, task: SyncTask) {
        val state = _ui.value
        if (state.busy || state.tokenExpired) return
        val credentials = state.selected ?: return
        _ui.update { it.copy(pendingTaskId = task.id, error = null, notice = null) }
        viewModelScope.launch {
            when (val result = apiForCredentials(credentials).operate(action.op(), task.id)) {
                is DeviceResult.Ok -> _ui.update {
                    it.copy(
                        tasks = result.value,
                        loaded = true,
                        pendingTaskId = "",
                        offline = false,
                        error = null,
                        notice = SyncMessage.Res(successNotice(action)),
                    )
                }

                is DeviceResult.Failed -> {
                    if (result.error == DeviceApiError.Unauthorized) {
                        handleTokenInvalid(credentials)
                        return@launch
                    }
                    _ui.update {
                        it.copy(
                            pendingTaskId = "",
                            offline = isOffline(result.error),
                            error = messageFor(result.error),
                        )
                    }
                }
            }
        }
    }

    private suspend fun reloadDevices() {
        val devices = withContext(io) { runCatching(loadCredentials).getOrDefault(emptyList()) }
        var switched = false
        _ui.update { state ->
            val key = state.selectedKey
                .takeIf { current -> devices.any { deviceKey(it) == current } }
                ?: devices.firstOrNull()?.let(::deviceKey).orEmpty()
            val changed = key != state.selectedKey
            switched = changed
            state.copy(
                devices = devices,
                selectedKey = key,
                loaded = if (changed) false else state.loaded,
                tasks = if (changed) emptyList() else state.tasks,
                conflicts = if (changed) emptyList() else state.conflicts,
                conflictsLoaded = if (changed) false else state.conflictsLoaded,
                loading = false,
                refreshing = false,
            )
        }
        if (switched) {
            generation++
            tasksInFlight = false
            conflictsInFlight = false
        }
    }

    private fun startPolling() {
        if (pollJob?.isActive == true) return
        pollJob = viewModelScope.launch {
            while (isActive) {
                delay(pollIntervalMs)
                if (!visible) return@launch
                when (_ui.value.tab) {
                    SyncTab.TASKS -> loadTasks(silent = true)
                    SyncTab.CONFLICTS -> loadConflicts(silent = true)
                }
            }
        }
    }

    private suspend fun loadCurrent(silent: Boolean) {
        when (_ui.value.tab) {
            SyncTab.TASKS -> loadTasks(silent)
            SyncTab.CONFLICTS -> loadConflicts(silent)
        }
    }

    private suspend fun loadTasks(silent: Boolean) {
        if (tasksInFlight || _ui.value.tokenExpired) return
        val credentials = currentCredentials()
        if (credentials == null) {
            _ui.update { it.copy(loading = false, refreshing = false) }
            return
        }
        tasksInFlight = true
        val gen = generation
        if (!silent) {
            _ui.update { it.copy(loading = !it.loaded, refreshing = it.loaded) }
        }
        val result = try {
            apiForCredentials(credentials).sync()
        } catch (e: CancellationException) {
            _ui.update { it.copy(loading = false, refreshing = false) }
            throw e
        } finally {
            tasksInFlight = false
        }
        if (gen != generation) return
        when (result) {
            is DeviceResult.Ok -> _ui.update {
                it.copy(
                    selectedKey = deviceKey(credentials),
                    deviceName = result.value.device.name.ifBlank { credentials.deviceName },
                    tasks = result.value.tasks,
                    loaded = true,
                    loading = false,
                    refreshing = false,
                    offline = false,
                    error = null,
                    notice = if (silent) it.notice else null,
                )
            }

            is DeviceResult.Failed -> {
                if (result.error == DeviceApiError.Unauthorized) {
                    handleTokenInvalid(credentials)
                    return
                }
                _ui.update {
                    it.copy(
                        loading = false,
                        refreshing = false,
                        offline = isOffline(result.error),
                        error = if (silent && it.loaded) null else messageFor(result.error),
                    )
                }
            }
        }
    }

    private suspend fun loadConflicts(silent: Boolean) {
        if (conflictsInFlight || _ui.value.tokenExpired) return
        val credentials = currentCredentials()
        if (credentials == null) {
            _ui.update { it.copy(conflictsLoading = false, refreshing = false) }
            return
        }
        conflictsInFlight = true
        val gen = generation
        if (!silent) {
            _ui.update { it.copy(conflictsLoading = !it.conflictsLoaded, refreshing = it.conflictsLoaded) }
        }
        val result = try {
            apiForCredentials(credentials).conflicts()
        } catch (e: CancellationException) {
            _ui.update { it.copy(conflictsLoading = false, refreshing = false) }
            throw e
        } finally {
            conflictsInFlight = false
        }
        if (gen != generation) return
        when (result) {
            is DeviceResult.Ok -> _ui.update {
                it.copy(
                    conflicts = sortedConflicts(result.value.conflicts),
                    truncated = result.value.truncated,
                    conflictsLoaded = true,
                    conflictsLoading = false,
                    refreshing = false,
                    conflictsError = null,
                )
            }

            is DeviceResult.Failed -> {
                if (result.error == DeviceApiError.Unauthorized) {
                    handleTokenInvalid(credentials)
                    return
                }
                // 冲突端点每设备 2 秒限流：静默轮询撞 429 时保留旧数据，不弹错误。
                val message = if (silent && result.error is DeviceApiError.RateLimited) {
                    null
                } else {
                    messageFor(result.error)
                }
                _ui.update {
                    it.copy(
                        conflictsLoading = false,
                        refreshing = false,
                        conflictsError = message,
                    )
                }
            }
        }
    }

    private suspend fun apiForCredentials(credentials: DeviceCredentials): SyncApi {
        val key = ApiKey(
            panelId = credentials.panelId,
            deviceId = credentials.deviceId,
            fingerprint = credentials.certSha256,
            token = credentials.token,
        )
        synchronized(apiCache) { apiCache[key] }?.let { return it }

        var created: SyncApi? = null
        try {
            withContext(io) { created = apiFor(credentials) }
        } catch (e: CancellationException) {
            created?.let { api -> withContext(NonCancellable + io) { runCatching { api.close() } } }
            throw e
        }
        val newApi = created ?: throw IllegalStateException("apiFor 未返回客户端")

        val closing = mutableListOf<SyncApi>()
        val result = synchronized(apiCache) {
            val existing = apiCache[key]
            if (existing != null) {
                closing += newApi
                existing
            } else {
                apiCache.keys
                    .filter { it.panelId == key.panelId && it.deviceId == key.deviceId }
                    .forEach { stale -> apiCache.remove(stale)?.let { closing += it } }
                apiCache[key] = newApi
                newApi
            }
        }
        if (closing.isNotEmpty()) {
            withContext(NonCancellable + io) { closing.forEach { runCatching { it.close() } } }
        }
        return result
    }

    private suspend fun releaseDevice(panelId: String, deviceId: String) {
        val closing = synchronized(apiCache) {
            apiCache.keys
                .filter { it.panelId == panelId && it.deviceId == deviceId }
                .mapNotNull { apiCache.remove(it) }
        }
        if (closing.isEmpty()) return
        withContext(NonCancellable + io) { closing.forEach { runCatching { it.close() } } }
    }

    override fun onCleared() {
        val closing = synchronized(apiCache) {
            val values = apiCache.values.toList()
            apiCache.clear()
            values
        }
        if (closing.isEmpty()) return
        CoroutineScope(io).launch { closing.forEach { runCatching { it.close() } } }
    }

    private fun currentCredentials(): DeviceCredentials? {
        val state = _ui.value
        return state.devices.firstOrNull { deviceKey(it) == state.selectedKey }
            ?: state.devices.firstOrNull()
    }

    private suspend fun handleTokenInvalid(credentials: DeviceCredentials) {
        if (_ui.value.tokenExpired) return
        onTokenInvalid(credentials)
        generation++
        tasksInFlight = false
        conflictsInFlight = false
        releaseDevice(credentials.panelId, credentials.deviceId)
        visible = false
        pollJob?.cancel()
        pollJob = null
        _ui.update { state ->
            val remaining = state.devices.filterNot {
                it.panelId == credentials.panelId && it.deviceId == credentials.deviceId
            }
            state.copy(
                devices = remaining,
                selectedKey = remaining.firstOrNull()?.let(::deviceKey).orEmpty(),
                tasks = emptyList(),
                conflicts = emptyList(),
                loaded = false,
                conflictsLoaded = false,
                loading = false,
                refreshing = false,
                conflictsLoading = false,
                pendingTaskId = "",
                tokenExpired = true,
                offline = false,
                error = SyncMessage.Res(R.string.sync_token_invalid),
                notice = null,
            )
        }
    }

    private fun isOffline(error: DeviceApiError): Boolean =
        error is DeviceApiError.Network || error is DeviceApiError.PinMismatch

    private fun successNotice(action: SyncAction): Int = when (action) {
        SyncAction.PAUSE -> R.string.sync_pause_requested
        SyncAction.RESUME -> R.string.sync_resume_requested
        SyncAction.RUN -> R.string.sync_run_requested
    }

    companion object {
        const val POLL_INTERVAL_MS = 5_000L

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                SyncViewModel(
                    loadCredentials = { container.deviceTokens.list() },
                    apiFor = { credentials -> DeviceSyncApi.create(credentials, container.json) },
                    onTokenInvalid = { credentials ->
                        container.deviceTokens.remove(credentials.panelId, credentials.deviceId)
                    },
                )
            }
        }
    }
}
