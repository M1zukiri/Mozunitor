package com.mozunitor.app.feature.pair

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mozunitor.app.AppContainer
import com.mozunitor.app.R
import com.mozunitor.app.core.device.ChannelPhase
import com.mozunitor.app.core.device.ChannelStatus
import com.mozunitor.app.core.device.DeviceCredentials
import com.mozunitor.app.core.model.PanelConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal fun pairCodeKeyboardOptions(): KeyboardOptions = KeyboardOptions(
    capitalization = KeyboardCapitalization.Characters,
    keyboardType = KeyboardType.Ascii,
    imeAction = ImeAction.Done,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PairScreen(
    container: AppContainer,
    onClose: () -> Unit,
    onOpenSync: (() -> Unit)? = null,
) {
    val viewModel: PairViewModel = viewModel(
        factory = PairViewModel.factory(container),
    )
    val panels by viewModel.panels.collectAsStateWithLifecycle()
    val devices by viewModel.devices.collectAsStateWithLifecycle()
    val invalidDevices by viewModel.invalidDevices.collectAsStateWithLifecycle()
    val persistent by viewModel.persistent.collectAsStateWithLifecycle()
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val channel by viewModel.channel.collectAsStateWithLifecycle()
    val active by viewModel.active.collectAsStateWithLifecycle()

    var pairedMessage by remember { mutableStateOf<String?>(null) }
    var wasPairing by remember { mutableStateOf(false) }
    LaunchedEffect(ui.pairing) {
        if (ui.pairing) {
            wasPairing = true
        } else if (wasPairing) {
            wasPairing = false
            if (ui.error == null) pairedMessage = ui.message
        }
    }

    Surface(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("设备桥") },
                    navigationIcon = {
                        IconButton(onClick = onClose) {
                            Icon(Icons.Default.Close, contentDescription = "关闭")
                        }
                    },
                )
            },
        ) { innerPadding ->
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding)
                    .imePadding(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    DevicesCard(
                        rows = deviceRows(devices, invalidDevices, active),
                        onStart = viewModel::startChannel,
                        onStop = viewModel::stopChannel,
                        onForget = viewModel::forget,
                    )
                }
                item {
                    PairCard(
                        ui = ui,
                        panels = panels,
                        onSelectPanel = viewModel::selectPanel,
                        onDeviceName = viewModel::setDeviceName,
                        onCode = viewModel::setCode,
                        onPair = viewModel::pair,
                        showOpenSync = onOpenSync != null &&
                            ui.message != null && ui.message == pairedMessage,
                        onOpenSync = onOpenSync,
                    )
                }
                item { ChannelCard(channel) }
                item {
                    Text(
                        if (persistent) {
                            "设备令牌只保存在本机加密存储，页面最多显示前 4 位。"
                        } else {
                            "本机 Keystore 不可用，令牌只保存在内存中，重启后需要重新配对。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun DevicesCard(
    rows: List<DeviceRowState>,
    onStart: (DeviceCredentials) -> Unit,
    onStop: () -> Unit,
    onForget: (DeviceCredentials) -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("已配对设备", style = MaterialTheme.typography.titleMedium)
            if (rows.isEmpty()) {
                Text(
                    "还没有设备。配对成功后令牌会加密保存在本机，并立即开始接收任务。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                rows.forEach { row ->
                    DeviceRow(
                        row = row,
                        onStart = { onStart(row.credentials) },
                        onStop = onStop,
                        onForget = { onForget(row.credentials) },
                    )
                }
            }
        }
    }
}

@Composable
private fun DeviceRow(
    row: DeviceRowState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onForget: () -> Unit,
) {
    val device = row.credentials
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(device.deviceName, style = MaterialTheme.typography.titleSmall)
                Text(
                    device.panelName.ifBlank { device.baseUrl },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                when {
                    row.tokenInvalid -> "令牌失效"
                    row.running -> "运行中"
                    else -> "已停止"
                },
                style = MaterialTheme.typography.labelMedium,
                color = when {
                    row.tokenInvalid -> MaterialTheme.colorScheme.error
                    row.running -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
        Text(
            if (row.tokenInvalid) {
                "本地令牌已移除 · ${formatTime(device.createdAt)}"
            } else {
                "令牌 ${device.tokenPreview} · ${formatTime(device.createdAt)}"
            },
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (row.tokenInvalid) {
            Text(
                "设备令牌已失效，请重新配对",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(onClick = onForget) { Text("忘记") }
            if (row.canStop) {
                TextButton(onClick = onStop) { Text("停止") }
            } else if (row.canStart) {
                TextButton(onClick = onStart) { Text("启动通道") }
            }
        }
    }
}

@Composable
private fun PairCard(
    ui: PairUiState,
    panels: List<PanelConfig>,
    onSelectPanel: (String) -> Unit,
    onDeviceName: (String) -> Unit,
    onCode: (String) -> Unit,
    onPair: () -> Unit,
    showOpenSync: Boolean,
    onOpenSync: (() -> Unit)?,
) {
    val selected = panels.firstOrNull { it.id == ui.selectedPanelId }
    val canPair = !ui.pairing && selected != null && selected.hasPin && ui.code.isNotBlank()
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("配对设备", style = MaterialTheme.typography.titleMedium)
            if (panels.isEmpty()) {
                Text(
                    "先添加面板并固定证书指纹，再回来输入桌面生成的配对码。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                return@Column
            }

            Text(
                "选择面板",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                panels.forEach { panel ->
                    FilterChip(
                        selected = panel.id == ui.selectedPanelId,
                        onClick = { onSelectPanel(panel.id) },
                        label = { Text(panel.name) },
                    )
                }
            }
            if (selected != null) {
                Text(
                    selected.baseUrl,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            OutlinedTextField(
                value = ui.deviceName,
                onValueChange = onDeviceName,
                label = { Text("设备名称") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = ui.code,
                onValueChange = onCode,
                label = { Text("配对码") },
                supportingText = {
                    Text("在桌面面板的设备页生成，5 分钟内有效。")
                },
                singleLine = true,
                keyboardOptions = pairCodeKeyboardOptions(),
                keyboardActions = KeyboardActions(onDone = { if (canPair) onPair() }),
                modifier = Modifier.fillMaxWidth(),
            )

            if (selected != null && !selected.hasPin) {
                Text(
                    "该面板还没有固定证书指纹，请先在面板页完成探测。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Button(
                onClick = onPair,
                enabled = canPair,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (ui.pairing) "配对中…" else "配对")
            }
            if (ui.pairing) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.height(18.dp))
                    Text(
                        "正在与面板配对…",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
            ui.message?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                if (showOpenSync && onOpenSync != null) {
                    TextButton(onClick = onOpenSync) {
                        Text(stringResource(R.string.sync_pair_open))
                    }
                }
            }
            ui.error?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun ChannelCard(status: ChannelStatus) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("通道状态", style = MaterialTheme.typography.titleMedium)
            Text("阶段：${phaseLabel(status.phase)}", style = MaterialTheme.typography.bodyMedium)
            if (status.channel.isNotBlank()) {
                Text(
                    "通道 ${status.channel}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                "轮询 ${status.polls} 次 · 已执行 ${status.ops} 个任务",
                style = MaterialTheme.typography.bodySmall,
            )
            if (status.lastMethod.isNotBlank()) {
                Text("最近操作：${status.lastMethod}", style = MaterialTheme.typography.bodySmall)
            }
            Text(
                "最近轮询耗时 ${status.lastPollMillis} ms",
                style = MaterialTheme.typography.bodySmall,
            )
            if (status.lastReportMillis > 0) {
                Text(
                    "最近回报耗时 ${status.lastReportMillis} ms",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (status.lastError.isNotBlank()) {
                Text(
                    status.lastError.take(200),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

private fun phaseLabel(phase: ChannelPhase): String = when (phase) {
    ChannelPhase.IDLE -> "空闲"
    ChannelPhase.STARTING -> "启动中"
    ChannelPhase.POLLING -> "等待任务"
    ChannelPhase.WORKING -> "执行任务"
    ChannelPhase.RETRYING -> "重试中"
    ChannelPhase.FAILED -> "已阻断"
    ChannelPhase.STOPPED -> "已停止"
}

private fun formatTime(millis: Long): String =
    SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
