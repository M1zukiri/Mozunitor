package com.mozunitor.app.feature.ops

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mozunitor.app.core.model.ApiError
import com.mozunitor.app.core.model.PanelConfig
import com.mozunitor.app.core.model.describe
import com.mozunitor.app.core.network.PanelHttpClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

enum class OpsConfirm {
    STOP,
    RESTART,
}

data class OpsFormState(
    val definition: OpsDefinition,
    val values: Map<String, String>,
    val error: OpsFormError? = null,
)

data class OpsPaneState(
    val title: String,
    val sections: List<OpsSection>,
)

data class OpsUiState(
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val loaded: Boolean = false,
    val service: OpsService? = null,
    val history: List<OpsSection> = emptyList(),
    val historyLoading: Boolean = false,
    val historyError: String? = null,
    val error: String? = null,
    val actionError: String? = null,
    val sessionExpired: Boolean = false,
    val locked: Boolean = false,
    val running: String? = null,
    val confirm: OpsConfirm? = null,
    val form: OpsFormState? = null,
    val pane: OpsPaneState? = null,
    val result: OpsResult? = null,
)

/**
 * 服务操作页：读 `/api/state` 与 `/api/history`，停止/重启走 `/api/stop`、`/api/restart`，
 * 自定义操作走 `/api/op`。所有请求复用 [PanelHttpClient]，401 统一回登录页。
 */
class OpsViewModel(
    val panel: PanelConfig,
    val serviceId: String,
    private val json: Json,
    private val scope: String,
    private val fetch: suspend (String) -> Result<String>,
    private val submit: suspend (String, String) -> Result<String>,
) : ViewModel() {

    private val _ui = MutableStateFlow(OpsUiState())
    val ui: StateFlow<OpsUiState> = _ui.asStateFlow()

    /** 操作完成时若已有刷新在跑，记一次，等当前请求结束后补跑。 */
    private var pendingReload = false

    init {
        load()
    }

    fun refresh() {
        _ui.update { it.copy(locked = false, actionError = null) }
        load()
    }

    fun requestStop() {
        val service = _ui.value.service ?: return
        if (_ui.value.running != null || _ui.value.locked) return
        val buttons = OpsPolicy.buttons(service, scope)
        if (!buttons.canStop) {
            _ui.update { it.copy(actionError = buttons.stopReason) }
            return
        }
        _ui.update { it.copy(confirm = OpsConfirm.STOP, actionError = null, result = null) }
    }

    fun requestRestart() {
        val service = _ui.value.service ?: return
        if (_ui.value.running != null || _ui.value.locked) return
        val buttons = OpsPolicy.buttons(service, scope)
        if (!buttons.canRestart) {
            _ui.update { it.copy(actionError = buttons.restartReason) }
            return
        }
        _ui.update { it.copy(confirm = OpsConfirm.RESTART, actionError = null, result = null) }
    }

    fun cancelConfirm() {
        _ui.update { it.copy(confirm = null) }
    }

    fun confirm() {
        val confirm = _ui.value.confirm ?: return
        if (_ui.value.running != null || _ui.value.locked) return
        _ui.update { it.copy(confirm = null) }
        when (confirm) {
            OpsConfirm.STOP -> perform("stop", OpPayload.STOP_PATH, OpPayload.stopBody(serviceId), "停止")
            OpsConfirm.RESTART ->
                perform("restart", OpPayload.RESTART_PATH, OpPayload.stopBody(serviceId), "重启")
        }
    }

    fun requestOp(opId: String) {
        val service = _ui.value.service ?: return
        val op = service.ops.firstOrNull { it.id == opId } ?: return
        if (!OpsPolicy.canRun(scope, op.level)) {
            _ui.update { it.copy(actionError = "权限不足") }
            return
        }
        if (_ui.value.running != null) return
        if (op.writes && _ui.value.locked) {
            _ui.update { it.copy(actionError = ApiError.RestartLocked().describe()) }
            return
        }
        when (op.kind) {
            OpsKind.VIEW, OpsKind.PANEL -> openPane(op)
            OpsKind.ACTION, OpsKind.SCRIPT, OpsKind.RUN -> _ui.update {
                it.copy(
                    form = OpsFormState(op, OpsFormDefaults.values(op)),
                    actionError = null,
                    result = null,
                )
            }

            OpsKind.LINK -> Unit
        }
    }

    fun updateField(name: String, value: String) {
        val form = _ui.value.form ?: return
        _ui.update {
            it.copy(form = form.copy(values = form.values + (name to value), error = null))
        }
    }

    fun closeForm() {
        _ui.update { it.copy(form = null) }
    }

    fun submitForm() {
        val form = _ui.value.form ?: return
        if (_ui.value.running != null) return
        if (form.definition.writes && _ui.value.locked) {
            _ui.update { it.copy(actionError = ApiError.RestartLocked().describe()) }
            return
        }
        val issue = OpsFormValidator.validate(form.definition, form.values)
        if (issue != null) {
            _ui.update { it.copy(form = form.copy(error = issue)) }
            return
        }
        _ui.update { it.copy(form = null) }
        perform(
            key = "op:${form.definition.id}",
            path = OpPayload.opPath(serviceId, form.definition.id),
            body = OpPayload.formBody(form.definition, form.values),
            title = form.definition.name,
        )
    }

    fun closePane() {
        _ui.update { it.copy(pane = null) }
    }

    fun dismissResult() {
        _ui.update { it.copy(result = null) }
    }

    private fun load() {
        val current = _ui.value
        if (current.loading || current.refreshing) {
            pendingReload = true
            return
        }
        pendingReload = false
        val hasContent = current.loaded
        _ui.value = current.copy(
            loading = !hasContent,
            refreshing = hasContent,
            error = null,
            historyError = null,
            locked = false,
        )
        viewModelScope.launch {
            fetch("/api/state").fold(
                onSuccess = { applyState(it) },
                onFailure = { applyLoadFailure(it) },
            )
            if (pendingReload) {
                pendingReload = false
                load()
            }
        }
    }

    private fun applyState(body: String) {
        val state = runCatching { json.decodeFromString(OpsState.serializer(), body) }.getOrNull()
        if (state == null) {
            _ui.update {
                it.copy(loading = false, refreshing = false, error = "面板状态格式无法解析")
            }
            return
        }
        val service = OpsMapper.service(state, serviceId)
        if (service == null) {
            _ui.update {
                it.copy(
                    loading = false,
                    refreshing = false,
                    loaded = true,
                    service = null,
                    error = "服务不存在或已被删除",
                )
            }
            return
        }
        _ui.update {
            it.copy(
                loading = false,
                refreshing = false,
                loaded = true,
                service = service,
                error = null,
            )
        }
        loadHistory()
    }

    private fun loadHistory() {
        _ui.update { it.copy(historyLoading = true, historyError = null) }
        viewModelScope.launch {
            fetch(OpPayload.historyPath(serviceId)).fold(
                onSuccess = { body ->
                    val sections = OpsSections.parse(body, json)
                    if (sections == null) {
                        _ui.update {
                            it.copy(
                                historyLoading = false,
                                historyError = "操作历史格式无法解析",
                            )
                        }
                    } else {
                        _ui.update {
                            it.copy(historyLoading = false, history = sections, historyError = null)
                        }
                    }
                },
                onFailure = { applyHistoryFailure(it) },
            )
        }
    }

    private fun openPane(op: OpsDefinition) {
        _ui.update { it.copy(running = "op:${op.id}", actionError = null) }
        viewModelScope.launch {
            fetch(OpPayload.opPath(serviceId, op.id)).fold(
                onSuccess = { body ->
                    val sections = OpsSections.parse(body, json)
                    if (sections == null) {
                        _ui.update {
                            it.copy(running = null, actionError = "操作响应格式无法解析")
                        }
                    } else {
                        _ui.update {
                            it.copy(running = null, pane = OpsPaneState(op.name, sections))
                        }
                    }
                },
                onFailure = { applyActionFailure(it) },
            )
        }
    }

    private fun perform(key: String, path: String, body: String, title: String) {
        _ui.update { it.copy(running = key, actionError = null) }
        viewModelScope.launch {
            submit(path, body).fold(
                onSuccess = { text ->
                    val result = OpsResultParser.parse(text, json, title)
                    _ui.update {
                        it.copy(
                            running = null,
                            result = result,
                            actionError = if (result == null) "操作已提交，但响应格式无法解析" else null,
                        )
                    }
                    load()
                },
                onFailure = { applyActionFailure(it) },
            )
        }
    }

    private fun applyLoadFailure(throwable: Throwable) {
        val error = apiError(throwable)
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

    private fun applyHistoryFailure(throwable: Throwable) {
        val error = apiError(throwable)
        if (error == ApiError.Unauthorized) {
            _ui.update {
                it.copy(
                    historyLoading = false,
                    sessionExpired = true,
                    error = "登录已失效，请重新登录",
                )
            }
            return
        }
        _ui.update {
            it.copy(historyLoading = false, historyError = error.describe())
        }
    }

    private fun applyActionFailure(throwable: Throwable) {
        val error = apiError(throwable)
        when (error) {
            ApiError.Unauthorized -> _ui.update {
                it.copy(
                    running = null,
                    sessionExpired = true,
                    actionError = "登录已失效，请重新登录",
                )
            }

            is ApiError.RestartLocked -> _ui.update {
                it.copy(running = null, locked = true, actionError = error.describe())
            }

            else -> _ui.update {
                it.copy(running = null, actionError = error.describe())
            }
        }
    }

    private fun apiError(throwable: Throwable): ApiError =
        (throwable as? PanelHttpClient.HttpFailure)?.error
            ?: ApiError.Network(throwable.message)

    companion object {
        fun factory(
            panel: PanelConfig,
            serviceId: String,
            json: Json,
            client: PanelHttpClient,
            scope: String,
        ) = viewModelFactory {
            initializer {
                OpsViewModel(
                    panel = panel,
                    serviceId = serviceId,
                    json = json,
                    scope = scope,
                    fetch = { path -> client.getJson(path) },
                    submit = { path, body -> client.postJson(path, body) },
                )
            }
        }
    }
}
