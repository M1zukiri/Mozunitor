package com.mozunitor.app.feature.links

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mozunitor.app.core.auth.CredentialStore
import com.mozunitor.app.core.model.ApiError
import com.mozunitor.app.core.model.PanelConfig
import com.mozunitor.app.core.model.PanelUrl
import com.mozunitor.app.core.model.describe
import com.mozunitor.app.core.network.PanelHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

data class LinksUiState(
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val loaded: Boolean = false,
    val sections: List<LinkSection> = emptyList(),
    val error: String? = null,
    val sessionExpired: Boolean = false,
    val allowExternal: Boolean = false,
) {
    val isEmpty: Boolean get() = loaded && sections.isEmpty()
}

class LinksViewModel(
    val panel: PanelConfig,
    private val json: Json,
    private val fetchState: suspend () -> Result<String>,
    private val settings: LinksSettingsStore,
    private val passwordLoader: () -> String?,
) : ViewModel() {

    private val panelUrl: PanelUrl? = panel.url().getOrNull()

    private val _ui = MutableStateFlow(LinksUiState(allowExternal = settings.allowExternal(panel.id)))
    val ui: StateFlow<LinksUiState> = _ui.asStateFlow()

    private val _password = MutableStateFlow<String?>(null)
    val password: StateFlow<String?> = _password.asStateFlow()

    init {
        viewModelScope.launch {
            _password.value = withContext(Dispatchers.IO) {
                runCatching { passwordLoader() }.getOrNull()
            }
        }
        load()
    }

    fun refresh() = load()

    fun setAllowExternal(value: Boolean) {
        settings.setAllowExternal(panel.id, value)
        _ui.update { it.copy(allowExternal = value) }
    }

    fun decide(url: String, allowExternal: Boolean = _ui.value.allowExternal): LinkDecision {
        val panelUrl = panelUrl
            ?: return LinkDecision.Blocked(url, "面板地址无效，无法判定打开方式")
        return LinkPolicy.decide(url, panelUrl, allowExternal)
    }

    private fun load() {
        val current = _ui.value
        if (current.loading || current.refreshing) return
        val hasContent = current.loaded
        _ui.value = current.copy(loading = !hasContent, refreshing = hasContent, error = null)
        viewModelScope.launch {
            fetchState().fold(
                onSuccess = { body -> applyBody(body) },
                onFailure = { throwable -> applyFailure(throwable) },
            )
        }
    }

    private fun applyBody(body: String) {
        val parsed = runCatching { json.decodeFromString(LinksState.serializer(), body) }
        parsed.fold(
            onSuccess = { state ->
                val sections = panelUrl?.let { LinkEntries.sections(state, it) }.orEmpty()
                _ui.update {
                    it.copy(
                        loading = false,
                        refreshing = false,
                        loaded = true,
                        sections = sections,
                        error = null,
                    )
                }
            },
            onFailure = {
                _ui.update {
                    it.copy(loading = false, refreshing = false, error = "面板状态格式无法解析")
                }
            },
        )
    }

    private fun applyFailure(throwable: Throwable) {
        val error = (throwable as? PanelHttpClient.HttpFailure)?.error
            ?: ApiError.Network(throwable.message)
        if (error == ApiError.Unauthorized) {
            _ui.update {
                it.copy(
                    loading = false,
                    refreshing = false,
                    sessionExpired = true,
                    error = "登录已失效，请重新登录",
                )
            }
            return
        }
        _ui.update {
            it.copy(loading = false, refreshing = false, error = error.describe())
        }
    }

    companion object {
        fun factory(
            panel: PanelConfig,
            json: Json,
            client: PanelHttpClient,
            settings: LinksSettingsStore,
            credentials: CredentialStore,
        ) = viewModelFactory {
            initializer {
                LinksViewModel(
                    panel = panel,
                    json = json,
                    fetchState = { client.getJson("/api/state") },
                    settings = settings,
                    passwordLoader = { credentials.loadPassword(panel.id) },
                )
            }
        }
    }
}
