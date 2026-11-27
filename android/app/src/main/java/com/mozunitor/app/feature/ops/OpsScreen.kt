package com.mozunitor.app.feature.ops

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mozunitor.app.AppContainer
import com.mozunitor.app.R
import com.mozunitor.app.core.model.SessionState
import com.mozunitor.app.feature.overview.PanelLookup
import com.mozunitor.app.feature.overview.lookupPanel
import kotlinx.coroutines.delay

/**
 * 单个服务的操作页：停止/重启、自定义操作与历史。所有状态来自面板接口，
 * 页面不缓存历史；离开后重新进入会重新拉取。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OpsScreen(
    container: AppContainer,
    panelId: String,
    serviceId: String,
    onBack: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    val panels by container.panels.panels.collectAsStateWithLifecycle(initialValue = null)
    val panel = when (val lookup = lookupPanel(panels, panelId)) {
        PanelLookup.Loading -> {
            OpsLoadingPanel(onBack)
            return
        }

        PanelLookup.Missing -> {
            OpsMissingPanel(onBack)
            return
        }

        is PanelLookup.Found -> lookup.panel
    }

    val client = remember(panel.id, panel.baseUrl, panel.certSha256) {
        container.sessions.clientFor(panel)
    }
    val session by client.session.collectAsStateWithLifecycle()
    val scope = (session as? SessionState.LoggedIn)?.scope.orEmpty()
    val factory = remember(panel.id, panel.certSha256, serviceId, scope) {
        OpsViewModel.factory(
            panel = panel,
            serviceId = serviceId,
            json = container.json,
            client = client,
            scope = scope,
        )
    }
    val viewModel: OpsViewModel =
        viewModel(key = "ops:${panel.id}:$serviceId:$scope", factory = factory)
    val ui by viewModel.ui.collectAsStateWithLifecycle()

    LaunchedEffect(ui.sessionExpired) {
        if (ui.sessionExpired) {
            delay(1500)
            onSessionExpired()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("${panel.name} · ${stringResource(R.string.ops_title)}") },
                navigationIcon = { OpsBackButton(onBack) },
                actions = {
                    IconButton(
                        onClick = viewModel::refresh,
                        enabled = !ui.loading && !ui.refreshing,
                    ) {
                        Icon(
                            Icons.Default.Refresh,
                            contentDescription = stringResource(R.string.ops_refresh),
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            if (ui.refreshing) LinearProgressIndicator(Modifier.fillMaxWidth())
            val service = ui.service
            if (ui.loaded && service != null) {
                ui.error?.let { message -> OpsErrorBanner(message, viewModel::refresh) }
            }
            when {
                !ui.loaded && ui.loading ->
                    OpsLoading(stringResource(R.string.ops_loading))

                !ui.loaded ->
                    OpsLoadFailure(
                        message = ui.error ?: stringResource(R.string.ops_load_error),
                        onRetry = viewModel::refresh,
                    )

                service == null ->
                    OpsServiceMissing(
                        message = ui.error ?: stringResource(R.string.ops_service_missing),
                        onRetry = viewModel::refresh,
                    )

                else -> OpsContent(
                    service = service,
                    ui = ui,
                    scope = scope,
                    onStop = viewModel::requestStop,
                    onRestart = viewModel::requestRestart,
                    onOp = viewModel::requestOp,
                    onRefresh = viewModel::refresh,
                )
            }
        }
    }

    ui.confirm?.let { confirm ->
        val service = ui.service
        if (service != null) {
            OpsConfirmDialog(
                confirm = confirm,
                service = service,
                onConfirm = viewModel::confirm,
                onDismiss = viewModel::cancelConfirm,
            )
        }
    }
    ui.form?.let { form ->
        OpsFormDialog(
            form = form,
            running = ui.running,
            onField = viewModel::updateField,
            onSubmit = viewModel::submitForm,
            onDismiss = viewModel::closeForm,
        )
    }
    ui.pane?.let { pane ->
        OpsPaneDialog(pane = pane, onDismiss = viewModel::closePane)
    }
    ui.result?.let { result ->
        OpsResultDialog(result = result, onDismiss = viewModel::dismissResult)
    }
}

@Composable
private fun OpsContent(
    service: OpsService,
    ui: OpsUiState,
    scope: String,
    onStop: () -> Unit,
    onRestart: () -> Unit,
    onOp: (String) -> Unit,
    onRefresh: () -> Unit,
) {
    val visible = OpsPolicy.visible(service, scope)
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "service") {
            OpsServiceHeader(
                service = service,
                scope = scope,
                running = ui.running,
                locked = ui.locked,
                onStop = onStop,
                onRestart = onRestart,
                onRefresh = onRefresh,
            )
        }
        ui.actionError?.let { message ->
            item(key = "action-error") {
                OpsErrorBanner(message, onRefresh)
            }
        }
        item(key = "history-title") {
            OpsSectionTitle(stringResource(R.string.ops_history_title))
        }
        item(key = "history") {
            OpsHistoryCard(
                sections = ui.history,
                loading = ui.historyLoading,
                error = ui.historyError,
                onRetry = onRefresh,
            )
        }
        item(key = "custom-title") {
            OpsSectionTitle(stringResource(R.string.ops_custom_title))
        }
        if (visible.isEmpty()) {
            item(key = "custom-empty") {
                Text(
                    stringResource(R.string.ops_custom_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            visible.forEach { op ->
                item(key = "op:${op.id}") {
                    OpsDefinitionRow(
                        definition = op,
                        running = ui.running,
                        locked = ui.locked,
                        onOp = onOp,
                    )
                }
            }
        }
    }
}

@Composable
private fun OpsServiceHeader(
    service: OpsService,
    scope: String,
    running: String?,
    locked: Boolean,
    onStop: () -> Unit,
    onRestart: () -> Unit,
    onRefresh: () -> Unit,
) {
    val buttons = OpsPolicy.buttons(service, scope)
    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(service.name, style = MaterialTheme.typography.titleLarge)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        stringResource(
                            R.string.ops_status,
                            service.status.ifBlank { stringResource(R.string.ops_status_unknown) },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OpsLevelTag(scope)
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onStop,
                    enabled = buttons.canStop && running == null && !locked,
                ) {
                    Text(stringResource(R.string.ops_stop))
                }
                Button(
                    onClick = onRestart,
                    enabled = buttons.canRestart && running == null && !locked,
                ) {
                    Text(stringResource(R.string.ops_restart))
                }
                if (running != null) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                    )
                }
            }
            if (!buttons.readOnly) {
                buttons.stopReason?.let { reason ->
                    Text(
                        "${stringResource(R.string.ops_stop)}：$reason",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                buttons.restartReason?.let { reason ->
                    Text(
                        "${stringResource(R.string.ops_restart)}：$reason",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                Text(
                    stringResource(R.string.ops_scope_read_only),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            service.stopWarn?.takeIf { it.isNotBlank() }?.let { warn ->
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                ) {
                    Text(
                        stringResource(R.string.ops_stop_warn, warn),
                        modifier = Modifier.padding(8.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            if (locked) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                ) {
                    Row(
                        Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(R.string.ops_locked_hint),
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        TextButton(onClick = onRefresh) {
                            Text(
                                stringResource(R.string.ops_retry),
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OpsHistoryCard(
    sections: List<OpsSection>,
    loading: Boolean,
    error: String?,
    onRetry: () -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (error != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        error,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    TextButton(onClick = onRetry) {
                        Text(stringResource(R.string.ops_retry))
                    }
                }
            }
            if (sections.isEmpty() && !loading && error == null) {
                Text(
                    stringResource(R.string.ops_history_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            sections.forEach { section -> OpsSectionView(section) }
        }
    }
}

@Composable
private fun OpsDefinitionRow(
    definition: OpsDefinition,
    running: String?,
    locked: Boolean,
    onOp: (String) -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(definition.name, style = MaterialTheme.typography.titleSmall)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OpsLevelTag(definition.level)
                    if (definition.kind == OpsKind.RUN && !definition.endpoint.isNullOrBlank()) {
                        Text(
                            definition.endpoint,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            val viewOnly = definition.kind == OpsKind.VIEW || definition.kind == OpsKind.PANEL
            TextButton(
                onClick = { onOp(definition.id) },
                enabled = running == null && !(definition.writes && locked),
            ) {
                Text(
                    stringResource(
                        if (viewOnly) R.string.ops_op_view else R.string.ops_op_fill,
                    ),
                )
            }
        }
    }
}

@Composable
private fun OpsSectionTitle(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 4.dp),
    )
}

@Composable
private fun OpsSectionView(section: OpsSection) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (section.title.isNotBlank()) {
            Text(
                section.title,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        when (section) {
            is OpsSection.Kv -> section.rows.forEach { row ->
                Row(Modifier.fillMaxWidth()) {
                    Text(
                        row.label,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        row.value,
                        modifier = Modifier.weight(1.2f),
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.End,
                    )
                }
            }

            is OpsSection.Table -> {
                Row(Modifier.fillMaxWidth()) {
                    section.cols.forEachIndexed { index, col ->
                        Text(
                            col,
                            modifier = Modifier.weight(if (index == 0) 1.4f else 1f),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                HorizontalDivider()
                section.rows.forEach { row ->
                    Row(Modifier.fillMaxWidth()) {
                        section.cols.indices.forEach { index ->
                            Text(
                                row.getOrElse(index) { "" },
                                modifier = Modifier.weight(if (index == 0) 1.4f else 1f),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }

            is OpsSection.Notes -> section.items.forEach { note ->
                Text(
                    note.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = when (note.level.lowercase()) {
                        "warn", "warning", "error" -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }

            is OpsSection.Text -> Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = MaterialTheme.shapes.small,
            ) {
                Text(
                    section.text,
                    modifier = Modifier.padding(8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = if (section.mono) FontFamily.Monospace else FontFamily.Default,
                )
            }
        }
    }
}

@Composable
private fun OpsLevelTag(scope: String) {
    val (label, color) = when (scope.trim().lowercase()) {
        "admin" -> stringResource(R.string.ops_level_admin) to MaterialTheme.colorScheme.error
        "write" -> stringResource(R.string.ops_level_write) to MaterialTheme.colorScheme.primary
        "read" -> stringResource(R.string.ops_level_read) to MaterialTheme.colorScheme.onSurfaceVariant
        else -> stringResource(R.string.ops_status_unknown) to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Text(label, style = MaterialTheme.typography.labelSmall, color = color)
}

@Composable
private fun OpsLevelTag(level: OpsLevel) {
    val label = when (level) {
        OpsLevel.READ -> stringResource(R.string.ops_level_read)
        OpsLevel.WRITE -> stringResource(R.string.ops_level_write)
        OpsLevel.ADMIN -> stringResource(R.string.ops_level_admin)
    }
    val color = when (level) {
        OpsLevel.READ -> MaterialTheme.colorScheme.onSurfaceVariant
        OpsLevel.WRITE -> MaterialTheme.colorScheme.primary
        OpsLevel.ADMIN -> MaterialTheme.colorScheme.error
    }
    Text(label, style = MaterialTheme.typography.labelSmall, color = color)
}

@Composable
private fun OpsConfirmDialog(
    confirm: OpsConfirm,
    service: OpsService,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val stop = confirm == OpsConfirm.STOP
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (stop) R.string.ops_stop_confirm_title
                    else R.string.ops_restart_confirm_title,
                ),
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(
                        if (stop) R.string.ops_stop_confirm_text
                        else R.string.ops_restart_confirm_text,
                        service.name,
                    ),
                )
                if (stop) {
                    service.stopWarn?.takeIf { it.isNotBlank() }?.let { warn ->
                        Text(
                            stringResource(R.string.ops_stop_warn, warn),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.ops_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ops_cancel))
            }
        },
    )
}

@Composable
private fun OpsFormDialog(
    form: OpsFormState,
    running: String?,
    onField: (String, String) -> Unit,
    onSubmit: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(form.definition.name) },
        text = {
            Column(
                Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (form.definition.fields.isEmpty()) {
                    Text(
                        stringResource(R.string.ops_op_no_fields),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                form.definition.fields.forEach { field ->
                    OpsFieldInput(
                        field = field,
                        value = form.values[field.name].orEmpty(),
                        onChange = { value -> onField(field.name, value) },
                    )
                }
                if (form.definition.kind == OpsKind.RUN &&
                    form.definition.body?.isNotEmpty() == true
                ) {
                    Text(
                        stringResource(R.string.ops_op_run_fixed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                form.error?.let { error ->
                    val label = error.field.label
                    val message = when (error.issue) {
                        OpsFieldIssue.REQUIRED ->
                            if (error.field.type == OpsFieldType.CHOICE) {
                                stringResource(R.string.ops_op_choice_empty, label)
                            } else {
                                stringResource(R.string.ops_op_required, label)
                            }

                        OpsFieldIssue.NUMBER -> stringResource(R.string.ops_op_number, label)
                    }
                    Text(
                        message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onSubmit, enabled = running == null) {
                Text(stringResource(R.string.ops_op_submit))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ops_cancel))
            }
        },
    )
}

@Composable
private fun OpsFieldInput(field: OpsField, value: String, onChange: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            if (field.type == OpsFieldType.BOOL) field.label else "${field.label} *",
            style = MaterialTheme.typography.titleSmall,
        )
        when (field.type) {
            OpsFieldType.BOOL -> Switch(
                checked = value.toBooleanStrictOrNull() ?: false,
                onCheckedChange = { checked -> onChange(checked.toString()) },
            )

            OpsFieldType.CHOICE -> OpsChoiceField(field, value, onChange)
            OpsFieldType.TEXT -> OutlinedTextField(
                value = value,
                onValueChange = onChange,
                modifier = Modifier.fillMaxWidth(),
                minLines = 3,
                maxLines = 6,
            )

            OpsFieldType.INT, OpsFieldType.FLOAT -> OutlinedTextField(
                value = value,
                onValueChange = onChange,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )

            OpsFieldType.STRING -> OutlinedTextField(
                value = value,
                onValueChange = onChange,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
        }
        if (field.note.isNotBlank()) {
            Text(
                field.note,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun OpsChoiceField(field: OpsField, value: String, onChange: (String) -> Unit) {
    var expanded by remember(field.name) { mutableStateOf(false) }
    Box {
        OutlinedButton(
            onClick = { expanded = true },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                value.ifBlank { stringResource(R.string.ops_choose) },
                modifier = Modifier.weight(1f),
                textAlign = TextAlign.Start,
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            field.choices.forEach { choice ->
                DropdownMenuItem(
                    text = { Text(choice) },
                    onClick = {
                        onChange(choice)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun OpsPaneDialog(pane: OpsPaneState, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(pane.title.ifBlank { stringResource(R.string.ops_custom_title) }) },
        text = {
            Column(
                Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (pane.sections.isEmpty()) {
                    Text(
                        stringResource(R.string.ops_pane_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                pane.sections.forEach { section -> OpsSectionView(section) }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ops_close))
            }
        },
    )
}

@Composable
private fun OpsResultDialog(result: OpsResult, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(result.title.ifBlank { stringResource(R.string.ops_result_title) }) },
        text = {
            Column(
                Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(
                        if (result.ok) R.string.ops_result_ok else R.string.ops_result_failed,
                    ),
                    style = MaterialTheme.typography.titleSmall,
                    color = if (result.ok) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                )
                result.elapsedSeconds?.let { seconds ->
                    Text(
                        stringResource(R.string.ops_result_elapsed, "%.1f".format(seconds)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                result.freedMb?.let { freed ->
                    Text(
                        stringResource(R.string.ops_result_freed, "%.1f".format(freed)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (result.needsElevation) {
                    Text(
                        stringResource(R.string.ops_result_elevation),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                result.steps.forEach { step ->
                    Row(Modifier.fillMaxWidth()) {
                        if (step.label.isNotBlank()) {
                            Text(
                                step.label,
                                modifier = Modifier.width(72.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            step.message,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                result.sections.forEach { section -> OpsSectionView(section) }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ops_result_dismiss))
            }
        },
    )
}

@Composable
private fun OpsErrorBanner(message: String, onRetry: () -> Unit) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                message,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
            )
            TextButton(onClick = onRetry) {
                Text(
                    stringResource(R.string.ops_retry),
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
    }
}

@Composable
private fun OpsLoading(message: String) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator()
        Spacer(Modifier.height(12.dp))
        Text(message, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun OpsLoadFailure(message: String, onRetry: () -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            stringResource(R.string.ops_load_error),
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(16.dp))
        TextButton(onClick = onRetry) { Text(stringResource(R.string.ops_retry)) }
    }
}

@Composable
private fun OpsServiceMissing(message: String, onRetry: () -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            stringResource(R.string.ops_service_missing),
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(16.dp))
        TextButton(onClick = onRetry) { Text(stringResource(R.string.ops_retry)) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OpsLoadingPanel(onBack: () -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.ops_title)) },
                navigationIcon = { OpsBackButton(onBack) },
            )
        },
    ) { innerPadding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CircularProgressIndicator()
            Spacer(Modifier.height(12.dp))
            Text(
                stringResource(R.string.ops_panel_loading),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OpsMissingPanel(onBack: () -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.ops_title)) },
                navigationIcon = { OpsBackButton(onBack) },
            )
        },
    ) { innerPadding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                stringResource(R.string.ops_panel_missing),
                style = MaterialTheme.typography.titleMedium,
            )
        }
    }
}

@Composable
private fun OpsBackButton(onBack: () -> Unit) {
    IconButton(onClick = onBack) {
        Icon(
            Icons.AutoMirrored.Filled.ArrowBack,
            contentDescription = stringResource(R.string.ops_back),
        )
    }
}
