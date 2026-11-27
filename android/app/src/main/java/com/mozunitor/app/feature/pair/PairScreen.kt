package com.mozunitor.app.feature.pair

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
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
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mozunitor.app.AppContainer
import com.mozunitor.app.core.device.ChannelPhase
import com.mozunitor.app.core.device.ChannelStatus
import com.mozunitor.app.core.device.DeviceBridge
import com.mozunitor.app.core.device.DeviceCredentials
import com.mozunitor.app.core.device.DeviceTokenStore
import com.mozunitor.app.core.model.PanelConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PairScreen(
    container: AppContainer,
    bridge: DeviceBridge,
    store: DeviceTokenStore,
    onClose: () -> Unit,
) {
    val viewModel: PairViewModel = viewModel(
        factory = PairViewModel.factory(container, bridge, store),
    )
    val panels by viewModel.panels.collectAsStateWithLifecycle()
    val devices by viewModel.devices.collectAsStateWithLifecycle()
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val channel by viewModel.channel.collectAsStateWithLifecycle()
    val active by viewModel.active.collectAsStateWithLifecycle()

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
                    .padding(innerPadding),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    DevicesCard(
                        devices = devices,
                        active = active,
                        onStart = viewModel::startChannel,
                        onStop = viewModel::stopChannel,
                        onForget = viewModel::forget,
                    )
                }
                item {
                    PairCard(
                        ui = ui,
                        panels = panels,
                        persistent = viewModel.persistent,
                        onSelectPanel = viewModel::selectPanel,
                        onDeviceName = viewModel::setDeviceName,
                        onPassword = viewModel::setPassword,
                        onRemember = viewModel::setRememberPassword,
                        onPair = viewModel::pair,
                    )
                }
                item { ChannelCard(channel) }
                item {
                    Text(
                        "设备令牌只保存在本机加密存储，页面最多显示前 4 位。",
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
    devices: List<DeviceCredentials>,
    active: DeviceCredentials?,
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
            if (devices.isEmpty()) {
                Text(
                    "还没有设备。配对成功后令牌会加密保存在本机，并立即开始接收任务。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                devices.forEach { device ->
                    DeviceRow(
                        device = device,
                        running = active?.deviceId == device.deviceId,
                        onStart = { onStart(device) },
                        onStop = onStop,
                        onForget = { onForget(device) },
                    )
                }
            }
        }
    }
}

@Composable
private fun DeviceRow(
    device: DeviceCredentials,
    running: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onForget: () -> Unit,
) {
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
                if (running) "运行中" else "已停止",
                style = MaterialTheme.typography.labelMedium,
                color = if (running) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
        Text(
            "令牌 ${device.tokenPreview} · ${formatTime(device.createdAt)}",
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(onClick = onForget) { Text("忘记") }
            if (running) {
                TextButton(onClick = onStop) { Text("停止") }
            } else {
                TextButton(onClick = onStart) { Text("启动通道") }
            }
        }
    }
}

@Composable
private fun PairCard(
    ui: PairUiState,
    panels: List<PanelConfig>,
    persistent: Boolean,
    onSelectPanel: (String) -> Unit,
    onDeviceName: (String) -> Unit,
    onPassword: (String) -> Unit,
    onRemember: (Boolean) -> Unit,
    onPair: () -> Unit,
) {
    val selected = panels.firstOrNull { it.id == ui.selectedPanelId }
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
                    "先添加面板并以管理员身份登录，再回来配对。",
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
                value = ui.password,
                onValueChange = onPassword,
                label = {
                    Text(if (ui.hasStoredPassword) "管理员口令（留空用已保存的）" else "管理员口令")
                },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            if (ui.hasStoredPassword) {
                Text(
                    "本机已保存该面板的管理员口令。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = ui.rememberPassword, onCheckedChange = onRemember)
                Text("记住口令（加密存储）", style = MaterialTheme.typography.bodySmall)
            }

            if (selected != null && selected.username.isBlank()) {
                Text(
                    "该面板没有用户名，请先在登录页填写用户名。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Button(
                onClick = onPair,
                enabled = !ui.pairing && selected != null && selected.username.isNotBlank() &&
                    (ui.hasStoredPassword || ui.password.isNotEmpty()),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (ui.pairing) "配对中…" else "开始配对")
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
            if (!persistent) {
                Text(
                    "本机 Keystore 不可用，令牌只能保存在内存中，重启后需要重新配对。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            ui.message?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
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
    ChannelPhase.FAILED -> "令牌失效"
    ChannelPhase.STOPPED -> "已停止"
}

private fun formatTime(millis: Long): String =
    SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
