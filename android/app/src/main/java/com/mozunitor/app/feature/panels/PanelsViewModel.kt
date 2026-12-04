package com.mozunitor.app.feature.panels

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mozunitor.app.core.auth.CredentialStore
import com.mozunitor.app.core.discovery.DiscoveredPanel
import com.mozunitor.app.core.discovery.LanDiscovery
import com.mozunitor.app.core.model.PanelConfig
import com.mozunitor.app.core.model.PanelUrl
import com.mozunitor.app.core.panel.PanelProbe
import com.mozunitor.app.core.panel.PanelRepository
import com.mozunitor.app.core.panel.PanelSessionRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

data class PanelsUiState(
    val dialogOpen: Boolean = false,
    val name: String = "",
    val url: String = "",
    val username: String = "",
    val probing: Boolean = false,
    val error: String? = null,
    val probedSha256: String? = null,
    val probedPretty: String? = null,
    val discovered: List<DiscoveredPanel> = emptyList(),
    val scanning: Boolean = false,
    val scannedOnce: Boolean = false,
    val scanUnavailable: Boolean = false,
    val announceFp: String? = null,
    val announceMismatch: Boolean = false,
) {
    val probed: Boolean get() = probedSha256 != null
}

class PanelsViewModel(
    private val repository: PanelRepository,
    private val sessions: PanelSessionRegistry,
    private val probe: PanelProbe,
    private val credentials: CredentialStore,
    private val discovery: LanDiscovery = LanDiscovery(),
) : ViewModel() {

    val panels: StateFlow<List<PanelConfig>> = repository.panels
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _ui = MutableStateFlow(PanelsUiState())
    val ui: StateFlow<PanelsUiState> = _ui.asStateFlow()

    private val scanLock = Mutex()
    private var scanJob: Job? = null
    private var tickerJob: Job? = null
    private var scanGeneration = 0

    fun openAdd() {
        _ui.value = PanelsUiState(dialogOpen = true)
        discovery.clear()
        startScan()
        startTicker()
    }

    fun closeAdd() {
        scanGeneration++
        scanJob?.cancel()
        scanJob = null
        tickerJob?.cancel()
        tickerJob = null
        discovery.clear()
        _ui.value = PanelsUiState()
    }

    fun rescan() {
        startScan()
    }

    fun selectDiscovered(panel: DiscoveredPanel) = _ui.update {
        it.copy(
            name = panel.name,
            url = panel.url,
            probedSha256 = null,
            probedPretty = null,
            announceFp = panel.tlsFp,
            announceMismatch = false,
            error = null,
        )
    }

    fun setName(value: String) = _ui.update { it.copy(name = value) }

    fun setUrl(value: String) = _ui.update {
        it.copy(
            url = value,
            probedSha256 = null,
            probedPretty = null,
            announceFp = null,
            announceMismatch = false,
            error = null,
        )
    }

    fun setUsername(value: String) = _ui.update { it.copy(username = value) }

    /** 首连只读取指纹，用户确认后才写入配置。 */
    fun probeFingerprint() {
        val rawUrl = _ui.value.url
        viewModelScope.launch {
            _ui.update { it.copy(probing = true, error = null) }
            val result = PanelUrl.parse(rawUrl).fold(
                onSuccess = { probe.probe(it) },
                onFailure = { Result.failure(it) },
            )
            if (rawUrl != _ui.value.url) {
                _ui.update {
                    it.copy(
                        probing = false,
                        probedSha256 = null,
                        probedPretty = null,
                        announceMismatch = false,
                    )
                }
                return@launch
            }
            result.fold(
                onSuccess = { probed ->
                    _ui.update {
                        it.copy(
                            probing = false,
                            probedSha256 = probed.sha256,
                            probedPretty = probed.pretty,
                            announceMismatch = it.announceFp?.let { fp ->
                                !fp.equals(probed.sha256, ignoreCase = true)
                            } == true,
                        )
                    }
                },
                onFailure = { error ->
                    _ui.update { it.copy(probing = false, error = error.message ?: "探测失败") }
                },
            )
        }
    }

    fun confirmAdd() {
        val state = _ui.value
        val sha256 = state.probedSha256 ?: return
        val parsed = PanelUrl.parse(state.url).getOrElse { error ->
            _ui.update { it.copy(error = error.message) }
            return
        }
        viewModelScope.launch {
            repository.add(
                PanelConfig(
                    id = UUID.randomUUID().toString(),
                    name = state.name.trim().ifBlank { parsed.host },
                    baseUrl = parsed.baseUrl,
                    username = state.username.trim(),
                    certSha256 = sha256,
                ),
            )
            closeAdd()
        }
    }

    fun delete(panel: PanelConfig) {
        viewModelScope.launch {
            sessions.invalidate(panel.id)
            credentials.clear(panel.id)
            repository.remove(panel.id)
        }
    }

    fun logout(panel: PanelConfig) {
        val client = sessions.find(panel.id) ?: return
        viewModelScope.launch { client.logout() }
    }

    override fun onCleared() {
        scanGeneration++
        discovery.stop()
        super.onCleared()
    }

    private fun startScan() {
        val state = _ui.value
        if (!state.dialogOpen || state.scanning) return
        val generation = ++scanGeneration
        _ui.update {
            it.copy(
                scanning = true,
                scannedOnce = false,
                scanUnavailable = false,
                discovered = emptyList(),
            )
        }
        scanJob?.cancel()
        scanJob = viewModelScope.launch {
            scanLock.withLock {
                try {
                    if (generation != scanGeneration || !_ui.value.dialogOpen) return@withLock
                    val started = withContext(Dispatchers.IO) { discovery.start() }
                    if (!started) {
                        _ui.update { it.copy(scanning = false, scanUnavailable = true) }
                        return@withLock
                    }
                    val startedAt = SystemClock.elapsedRealtime()
                    while (isActive && _ui.value.dialogOpen &&
                        SystemClock.elapsedRealtime() - startedAt < LanDiscovery.SCAN_WINDOW_MS
                    ) {
                        publishDiscovered()
                        delay(POLL_INTERVAL_MS)
                    }
                    publishDiscovered()
                    if (generation == scanGeneration) {
                        _ui.update { it.copy(scanning = false, scannedOnce = true) }
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) { discovery.stop() }
                }
            }
        }
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = viewModelScope.launch {
            while (isActive && _ui.value.dialogOpen) {
                delay(TICK_MS)
                if (!_ui.value.dialogOpen) break
                publishDiscovered()
            }
        }
    }

    private fun publishDiscovered() {
        val candidates = discovery.snapshot()
        _ui.update { if (it.discovered == candidates) it else it.copy(discovered = candidates) }
    }

    companion object {
        private const val POLL_INTERVAL_MS = 200L
        private const val TICK_MS = 1_000L

        fun factory(
            repository: PanelRepository,
            sessions: PanelSessionRegistry,
            probe: PanelProbe,
            credentials: CredentialStore,
        ) = viewModelFactory {
            initializer { PanelsViewModel(repository, sessions, probe, credentials) }
        }
    }
}
