package com.mozunitor.app.feature.panels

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mozunitor.app.AppContainer
import com.mozunitor.app.core.discovery.DiscoveredPanel
import com.mozunitor.app.core.model.PanelConfig
import com.mozunitor.app.core.model.SessionState
import com.mozunitor.app.core.security.TlsFingerprint
import kotlinx.coroutines.flow.MutableStateFlow

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PanelsScreen(
    container: AppContainer,
    onOpenSettings: () -> Unit,
    onLogin: (panelId: String) -> Unit,
    onOpenOverview: (panelId: String) -> Unit,
) {
    val viewModel: PanelsViewModel = viewModel(
        factory = PanelsViewModel.factory(
            container.panels,
            container.sessions,
            container.probe,
            container.credentials,
        ),
    )
    val panels by viewModel.panels.collectAsStateWithLifecycle()
    val ui by viewModel.ui.collectAsStateWithLifecycle()

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text("面板") },
                actions = {
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "设置")
                    }
                },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = viewModel::openAdd,
                icon = { Icon(Icons.Default.Add, contentDescription = null) },
                text = { Text("添加面板") },
            )
        },
    ) { innerPadding ->
        if (panels.isEmpty()) {
            EmptyPanels(modifier = Modifier.padding(innerPadding))
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(panels, key = { it.id }) { panel ->
                    PanelCard(
                        panel = panel,
                        container = container,
                        onLogin = { onLogin(panel.id) },
                        onOpenOverview = { onOpenOverview(panel.id) },
                        onLogout = { viewModel.logout(panel) },
                        onDelete = { viewModel.delete(panel) },
                    )
                }
            }
        }
    }

    if (ui.dialogOpen) {
        AddPanelDialog(
            state = ui,
            onNameChange = viewModel::setName,
            onUrlChange = viewModel::setUrl,
            onUsernameChange = viewModel::setUsername,
            onSelectDiscovered = viewModel::selectDiscovered,
            onRescan = viewModel::rescan,
            onProbe = viewModel::probeFingerprint,
            onConfirm = viewModel::confirmAdd,
            onDismiss = viewModel::closeAdd,
        )
    }
}

@Composable
private fun EmptyPanels(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("还没有面板", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        Text(
            "添加面板时会先读取服务器证书指纹，确认后才保存。会话 Cookie 只在内存中。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun PanelCard(
    panel: PanelConfig,
    container: AppContainer,
    onLogin: () -> Unit,
    onOpenOverview: () -> Unit,
    onLogout: () -> Unit,
    onDelete: () -> Unit,
) {
    val client = container.sessions.find(panel.id)
    val sessionFlow = remember(client) {
        client?.session ?: MutableStateFlow<SessionState>(SessionState.LoggedOut)
    }
    val session by sessionFlow.collectAsStateWithLifecycle()

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(panel.name, style = MaterialTheme.typography.titleMedium)
                SessionBadge(session)
            }
            Spacer(Modifier.height(4.dp))
            Text(
                panel.baseUrl,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.Lock,
                    contentDescription = null,
                    modifier = Modifier.height(14.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    if (panel.hasPin) TlsFingerprint.pretty(panel.certSha256) else "未固定证书指纹",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(start = 6.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val mismatch = client?.hostnameMismatch
            if (mismatch != null) {
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Default.Warning,
                        contentDescription = null,
                        modifier = Modifier.height(14.dp),
                        tint = MaterialTheme.colorScheme.secondary,
                    )
                    Text(
                        "主机名不匹配，已按固定指纹放行",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onDelete) {
                    Icon(Icons.Default.Delete, contentDescription = "删除面板")
                }
                panelActions(session, panel.hasPin).forEach { action ->
                    when (action) {
                        PanelAction.OPEN_OVERVIEW -> {
                            TextButton(onClick = onOpenOverview) { Text("打开总览") }
                        }
                        PanelAction.LOGOUT -> {
                            TextButton(onClick = onLogout) { Text("登出") }
                        }
                        PanelAction.LOGIN -> {
                            TextButton(onClick = onLogin, enabled = panel.hasPin) { Text("登录") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionBadge(session: SessionState) {
    val (label, color) = when (session) {
        is SessionState.LoggedIn -> "已登录 · ${session.scope}" to MaterialTheme.colorScheme.primary
        SessionState.LoggingIn -> "登录中" to MaterialTheme.colorScheme.secondary
        SessionState.LoggedOut -> "未登录" to MaterialTheme.colorScheme.onSurfaceVariant
        is SessionState.Error -> "错误" to MaterialTheme.colorScheme.error
    }
    Text(label, style = MaterialTheme.typography.labelMedium, color = color)
}

@Composable
private fun AddPanelDialog(
    state: PanelsUiState,
    onNameChange: (String) -> Unit,
    onUrlChange: (String) -> Unit,
    onUsernameChange: (String) -> Unit,
    onSelectDiscovered: (DiscoveredPanel) -> Unit,
    onRescan: () -> Unit,
    onProbe: () -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (state.probed) "确认证书指纹" else "添加面板") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (!state.probed) {
                    if (!state.scanUnavailable) {
                        DiscoverySection(
                            state = state,
                            onRescan = onRescan,
                            onSelect = onSelectDiscovered,
                        )
                    }
                    OutlinedTextField(
                        value = state.name,
                        onValueChange = onNameChange,
                        label = { Text("名称（可选）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = state.url,
                        onValueChange = onUrlChange,
                        label = { Text("面板地址") },
                        placeholder = { Text("https://host:port/") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = state.username,
                        onValueChange = onUsernameChange,
                        label = { Text("用户名") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    Text(
                        "确认以下指纹与面板「安全」页显示的 TLS 指纹一致。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        state.probedPretty.orEmpty(),
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace,
                    )
                    if (state.announceMismatch) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Default.Warning,
                                contentDescription = null,
                                modifier = Modifier.height(14.dp),
                                tint = MaterialTheme.colorScheme.secondary,
                            )
                            Text(
                                "广播与证书指纹不一致，以证书为准",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.padding(start = 6.dp),
                            )
                        }
                    }
                }
                if (state.probing) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.height(18.dp))
                        Text("正在读取证书…", modifier = Modifier.padding(start = 8.dp))
                    }
                }
                state.error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = if (state.probed) onConfirm else onProbe,
                enabled = !state.probing && state.url.isNotBlank(),
            ) {
                Text(if (state.probed) "确认添加" else "探测指纹")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun DiscoverySection(
    state: PanelsUiState,
    onRescan: () -> Unit,
    onSelect: (DiscoveredPanel) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = onRescan, enabled = !state.scanning) {
            Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.height(18.dp))
            Text("扫描局域网", modifier = Modifier.padding(start = 4.dp))
        }
        if (state.scanning) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.height(14.dp), strokeWidth = 2.dp)
                Text(
                    "扫描中…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 6.dp),
                )
            }
        }
    }
    state.discovered.forEach { panel ->
        DiscoveredRow(panel = panel, onClick = { onSelect(panel) })
    }
    if (!state.scanning && state.scannedOnce && state.discovered.isEmpty()) {
        Text(
            "未发现可添加的面板，可在下方手动输入地址。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Text(
        "或手动输入地址",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun DiscoveredRow(panel: DiscoveredPanel, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        panel.name,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        panel.version,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${panel.host}:${panel.port}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        panel.tlsFp.take(8).uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
        }
    }
}

internal enum class PanelAction { OPEN_OVERVIEW, LOGOUT, LOGIN }

/** 已登录卡片同时给出「打开总览」与「登出」；未登录且已固定指纹时才给出登录。 */
internal fun panelActions(session: SessionState, hasPin: Boolean): List<PanelAction> = when {
    session is SessionState.LoggedIn -> listOf(PanelAction.OPEN_OVERVIEW, PanelAction.LOGOUT)
    hasPin -> listOf(PanelAction.LOGIN)
    else -> emptyList()
}
