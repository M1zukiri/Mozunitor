package com.mozunitor.app.feature.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mozunitor.app.AppContainer
import com.mozunitor.app.BuildConfig
import com.mozunitor.app.R
import com.mozunitor.app.core.device.RootMode
import com.mozunitor.app.core.model.PanelConfig
import com.mozunitor.app.core.security.TlsFingerprint

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    container: AppContainer,
    onBack: () -> Unit,
    onOpenSync: () -> Unit,
) {
    val viewModel: SettingsViewModel = viewModel(
        factory = SettingsViewModel.factory(
            container.panels,
            container.sessions,
            container.credentials,
            container.shareRoots,
            container.deviceBridge,
        ),
    )
    val panels by viewModel.panels.collectAsStateWithLifecycle()
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val directoryPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri -> if (uri != null) viewModel.selectShareRoot(uri) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("设置") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                SettingsCard(title = stringResource(R.string.sync_title)) {
                    Bullet(stringResource(R.string.sync_entry_hint))
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = onOpenSync) {
                        Text(stringResource(R.string.sync_entry))
                    }
                }
            }

            item {
                SettingsCard(title = "接收目录") {
                    Bullet("当前：${ui.shareRootName}")
                    Bullet("设备桥把接收到的文件写到这个目录；默认使用应用内部存储。")
                    ui.shareRootError?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { directoryPicker.launch(null) }) {
                            Text("选择目录")
                        }
                        OutlinedButton(
                            onClick = viewModel::resetShareRoot,
                            enabled = !ui.shareRootIsDefault,
                        ) {
                            Text("恢复默认")
                        }
                    }
                }
            }

            item {
                SettingsCard(title = "会话与指纹") {
                    Bullet("每个面板使用独立的 OkHttpClient 与 CookieJar。")
                    Bullet("会话 Cookie 只保存在内存，应用退出即失效。")
                    Bullet("证书指纹不可跳过；变化时连接被阻断，需重新确认。")
                    Bullet("主机名与证书不一致时按固定指纹放行，并在面板列表标注。")
                }
            }

            item {
                SettingsCard(title = "凭据存储") {
                    Bullet(
                        if (viewModel.credentialsPersistent) {
                            "口令使用 EncryptedSharedPreferences（Keystore）加密保存。"
                        } else {
                            "Keystore 不可用，口令不会落盘，每次登录需要重新输入。"
                        },
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = viewModel::clearSessions) {
                        Text("清除所有内存会话")
                    }
                    ui.message?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            }

            item {
                Text(
                    "面板指纹",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }

            if (panels.isEmpty()) {
                item {
                    Text(
                        "还没有面板，先在面板页添加。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            items(panels, key = { it.id }) { panel ->
                PinRow(panel = panel, onEdit = { viewModel.openPinDialog(panel.id) })
            }

            item {
                SettingsCard(title = "关于") {
                    Bullet("Mozunitor Android ${BuildConfig.VERSION_NAME}")
                    Bullet("本版本包含登录、面板管理、总览、服务入口、操作与设备同步。")
                }
            }
        }
    }

    if (ui.pendingShareRootUri != null) {
        AlertDialog(
            onDismissRequest = viewModel::cancelShareRootSelection,
            title = { Text("已选择新目录") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "新目录：${ui.pendingShareRootName}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        "该目录里现有文件不会自动出现在原目录；桌面同步任务需要知道怎么处理。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "只拉取的任务：本地文件保留，不会被上传。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.commitShareRoot(RootMode.CARRY) }) {
                    Text("同步过去")
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { viewModel.commitShareRoot(RootMode.FRESH) }) {
                        Text("只使用新目录")
                    }
                    TextButton(onClick = viewModel::cancelShareRootSelection) {
                        Text("取消")
                    }
                }
            },
        )
    }

    if (ui.pinDialogPanelId != null) {
        AlertDialog(
            onDismissRequest = viewModel::closePinDialog,
            title = { Text("手动录入证书指纹") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "粘贴 SHA-256 指纹，可带冒号或 sha256: 前缀。录入后该面板的旧会话立即失效。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = ui.pinInput,
                        onValueChange = viewModel::setPinInput,
                        label = { Text("SHA-256 指纹") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    ui.pinError?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = viewModel::savePin) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = viewModel::closePinDialog) { Text("取消") }
            },
        )
    }
}

@Composable
private fun SettingsCard(title: String, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            content()
        }
    }
}

@Composable
private fun Bullet(text: String) {
    Row(verticalAlignment = Alignment.Top) {
        Text("·", color = MaterialTheme.colorScheme.primary)
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(start = 6.dp, bottom = 4.dp),
        )
    }
}

@Composable
private fun PinRow(panel: PanelConfig, onEdit: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Default.Lock,
                contentDescription = null,
                modifier = Modifier.height(16.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 10.dp),
            ) {
                Text(panel.name, style = MaterialTheme.typography.bodyMedium)
                Text(
                    if (panel.hasPin) TlsFingerprint.pretty(panel.certSha256) else "未固定",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TextButton(onClick = onEdit) { Text("录入指纹") }
        }
    }
}
