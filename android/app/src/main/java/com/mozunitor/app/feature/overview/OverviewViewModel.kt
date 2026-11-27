package com.mozunitor.app.feature.overview

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mozunitor.app.core.model.ApiError
import com.mozunitor.app.core.model.PanelState
import com.mozunitor.app.core.model.ServiceItem
import com.mozunitor.app.core.model.describe
import com.mozunitor.app.core.network.PanelHttpClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

data class OverviewUiState(
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val state: PanelState? = null,
    val error: String? = null,
    val sessionExpired: Boolean = false,
) {
    /** 服务端分组顺序即渲染顺序；空分组不占标题。 */
    val groups: List<OverviewGroup>
        get() = state?.groups
            ?.filter { it.items.isNotEmpty() }
            ?.map { group -> OverviewGroup(group.id, group.title.ifBlank { group.id }, group.items) }
            .orEmpty()

    val isEmpty: Boolean get() = state != null && groups.isEmpty()
}

data class OverviewGroup(
    val id: String,
    val title: String,
    val items: List<ServiceItem>,
)

class OverviewViewModel(
    private val json: Json,
    private val fetchState: suspend () -> Result<String>,
) : ViewModel() {

    private val _ui = MutableStateFlow(OverviewUiState())
    val ui: StateFlow<OverviewUiState> = _ui.asStateFlow()

    init {
        load()
    }

    fun refresh() = load()

    private fun load() {
        val current = _ui.value
        if (current.loading || current.refreshing) return
        val hasContent = current.state != null
        _ui.value = current.copy(loading = !hasContent, refreshing = hasContent, error = null)
        viewModelScope.launch {
            fetchState().fold(
                onSuccess = { body -> applyBody(body) },
                onFailure = { throwable -> applyFailure(throwable) },
            )
        }
    }

    private fun applyBody(body: String) {
        val parsed = runCatching { json.decodeFromString(PanelState.serializer(), body) }
        parsed.fold(
            onSuccess = { state ->
                _ui.update {
                    it.copy(loading = false, refreshing = false, state = state, error = null)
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
        fun factory(json: Json, client: PanelHttpClient) = viewModelFactory {
            initializer {
                OverviewViewModel(json) { client.getJson("/api/state") }
            }
        }
    }
}
