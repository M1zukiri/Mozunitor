package com.mozunitor.app.feature.sync

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mozunitor.app.AppContainer
import com.mozunitor.app.R
import com.mozunitor.app.core.device.SyncConflict
import com.mozunitor.app.core.device.SyncTask
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.delay
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SyncScreen(
    container: AppContainer,
    onBack: () -> Unit,
    onOpenPairing: () -> Unit,
    refreshKey: Int = 0,
) {
    val factory = remember(container) { SyncViewModel.factory(container) }
    val viewModel: SyncViewModel = viewModel(factory = factory)
    val ui by viewModel.ui.collectAsStateWithLifecycle()

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(Unit) { viewModel.onVisible() }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.onVisible()
                Lifecycle.Event.ON_STOP -> viewModel.onHidden()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            viewModel.onHidden()
        }
    }
    LaunchedEffect(refreshKey) { if (refreshKey > 0) viewModel.retry() }
    LaunchedEffect(ui.tokenExpired) {
        if (ui.tokenExpired) {
            delay(2000)
            onOpenPairing()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.sync_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.sync_back),
                        )
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            DeviceBar(ui = ui, onSelect = viewModel::selectDevice)
            TabRow(selectedTabIndex = ui.tab.ordinal) {
                Tab(
                    selected = ui.tab == SyncTab.TASKS,
                    onClick = { viewModel.selectTab(SyncTab.TASKS) },
                    text = { Text(stringResource(R.string.sync_tab_tasks)) },
                )
                Tab(
                    selected = ui.tab == SyncTab.CONFLICTS,
                    onClick = { viewModel.selectTab(SyncTab.CONFLICTS) },
                    text = { Text(stringResource(R.string.sync_tab_conflicts)) },
                )
            }
            if (ui.offline) {
                OfflineBanner(onRetry = viewModel::retry)
            }
            ui.error?.let { message ->
                ErrorBanner(
                    message = message.text(),
                    onRetry = if (ui.tokenExpired) null else viewModel::retry,
                )
            }
            val notice = ui.notice
            if (notice != null && ui.error == null && !ui.offline) {
                Text(
                    text = notice.text(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            PullToRefreshBox(
                isRefreshing = ui.refreshing,
                onRefresh = viewModel::refresh,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (ui.devices.isEmpty()) {
                        item {
                            EmptyState(
                                title = stringResource(R.string.sync_empty_unpaired_title),
                                body = stringResource(R.string.sync_empty_unpaired_body),
                                actionLabel = stringResource(R.string.sync_empty_pair),
                                onAction = onOpenPairing,
                                modifier = Modifier.fillParentMaxSize(),
                            )
                        }
                    } else if (ui.tab == SyncTab.TASKS) {
                        if (ui.loading && !ui.loaded) {
                            item {
                                Box(
                                    Modifier
                                        .fillParentMaxSize()
                                        .padding(24.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        CircularProgressIndicator()
                                        Spacer(Modifier.height(8.dp))
                                        Text(
                                            text = stringResource(R.string.sync_loading),
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                            }
                        } else if (ui.loaded && ui.tasks.isEmpty()) {
                            item {
                                EmptyState(
                                    title = stringResource(R.string.sync_empty_tasks_title),
                                    body = stringResource(R.string.sync_empty_tasks_body),
                                    modifier = Modifier.fillParentMaxSize(),
                                )
                            }
                        } else {
                            items(ui.tasks, key = { it.id }) { task ->
                                TaskCard(
                                    task = task,
                                    busy = ui.busy,
                                    pending = ui.pendingTaskId == task.id,
                                    onAction = { action -> viewModel.operate(action, task) },
                                )
                            }
                        }
                    } else {
                        if (ui.conflictsLoading && !ui.conflictsLoaded) {
                            item {
                                Box(
                                    Modifier
                                        .fillParentMaxSize()
                                        .padding(24.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        CircularProgressIndicator()
                                        Spacer(Modifier.height(8.dp))
                                        Text(
                                            text = stringResource(R.string.sync_loading),
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                            }
                        } else if (ui.conflictsLoaded && ui.conflicts.isEmpty()) {
                            item {
                                EmptyState(
                                    title = stringResource(R.string.sync_empty_conflicts_title),
                                    body = stringResource(R.string.sync_empty_conflicts_body),
                                    modifier = Modifier.fillParentMaxSize(),
                                )
                            }
                        } else {
                            if (ui.truncated) {
                                item {
                                    Text(
                                        text = stringResource(R.string.sync_conflicts_truncated),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            items(ui.conflicts, key = { "${it.taskId}|${it.path}|${it.at}" }) { conflict ->
                                ConflictCard(conflict)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceBar(ui: SyncUiState, onSelect: (String) -> Unit) {
    if (ui.devices.isEmpty()) return
    val selected = ui.selected ?: return
    if (ui.devices.size == 1) {
        Text(
            text = stringResource(
                R.string.sync_device_label,
                selected.deviceName.ifBlank { selected.panelName },
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
        )
        return
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ui.devices.forEach { device ->
            FilterChip(
                selected = if (ui.selectedKey.isBlank()) {
                    device == ui.devices.first()
                } else {
                    ui.selectedKey == deviceKey(device)
                },
                onClick = { onSelect(deviceKey(device)) },
                label = { Text(device.deviceName.ifBlank { device.panelName }) },
            )
        }
    }
}

@Composable
private fun TaskCard(
    task: SyncTask,
    busy: Boolean,
    pending: Boolean,
    onAction: (SyncAction) -> Unit,
) {
    val state = task.displayState()
    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = task.name,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                StateBadge(state)
            }
            modeLabelRes(task.mode)?.let { modeRes ->
                Text(
                    text = stringResource(R.string.sync_direction, stringResource(modeRes)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = stringResource(R.string.sync_local_path, task.localPath),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(
                    R.string.sync_remote_path,
                    task.remotePath.ifBlank { stringResource(R.string.sync_remote_root) },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val progress = task.progress
            if (progress != null && progress.running && progress.total > 0) {
                val percent = progressPercent(progress)
                LinearProgressIndicator(
                    progress = { percent / 100f },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(
                        R.string.sync_progress,
                        percent,
                        progress.done,
                        progress.total,
                        formatBytes(progress.bytes),
                        formatSpeed(progress.speedBps.toLong()),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (task.waitingReason.isNotBlank()) {
                Text(
                    text = stringResource(R.string.sync_waiting_reason, task.waitingReason),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                actionsFor(task).forEach { action ->
                    FilledTonalButton(
                        onClick = { onAction(action) },
                        enabled = !busy,
                    ) {
                        Text(stringResource(action.labelRes()))
                    }
                }
                if (pending) {
                    Text(
                        text = stringResource(R.string.sync_pending),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun StateBadge(state: SyncTaskState) {
    val (container, content) = when (state) {
        SyncTaskState.ERROR ->
            MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        SyncTaskState.WAITING, SyncTaskState.RETRYING ->
            MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        SyncTaskState.PAUSED, SyncTaskState.DISABLED, SyncTaskState.UNKNOWN ->
            MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
        else ->
            MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
    }
    Surface(
        shape = RoundedCornerShape(50),
        color = container,
    ) {
        Text(
            text = stringResource(state.labelRes()),
            style = MaterialTheme.typography.labelSmall,
            color = content,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun ConflictCard(conflict: SyncConflict) {
    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(conflict.path, style = MaterialTheme.typography.titleSmall)
            Text(
                text = stringResource(R.string.sync_conflict_local, conflict.local),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.sync_conflict_remote, conflict.remote),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(
                    R.string.sync_conflict_time,
                    formatConflictTime(conflict.at),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun EmptyState(
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        modifier = modifier.padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = body,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.height(16.dp))
            Button(onClick = onAction) { Text(actionLabel) }
        }
    }
}

@Composable
private fun OfflineBanner(onRetry: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(
            Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.sync_offline_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = stringResource(R.string.sync_offline_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onRetry) {
                Text(stringResource(R.string.sync_retry))
            }
        }
    }
}

@Composable
private fun ErrorBanner(message: String, onRetry: (() -> Unit)?) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(
            Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f),
            )
            if (onRetry != null) {
                TextButton(onClick = onRetry) {
                    Text(
                        text = stringResource(R.string.sync_retry),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
        }
    }
}

@Composable
private fun SyncMessage.text(): String = when (this) {
    is SyncMessage.Res -> stringResource(id)
    is SyncMessage.ResArg -> String.format(
        Locale.getDefault(),
        stringResource(id),
        *args.toTypedArray(),
    )

    is SyncMessage.Text -> value
}
