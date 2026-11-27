package com.mozunitor.app.feature.overview

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mozunitor.app.AppContainer
import com.mozunitor.app.R
import com.mozunitor.app.core.model.PanelConfig
import com.mozunitor.app.core.model.PanelState
import com.mozunitor.app.core.model.ServiceHealth
import com.mozunitor.app.core.model.ServiceItem
import com.mozunitor.app.core.model.StateSummary
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

internal sealed interface PanelLookup {
    data object Loading : PanelLookup
    data object Missing : PanelLookup
    data class Found(val panel: PanelConfig) : PanelLookup
}

/** 面板配置尚未读出时保持加载态，避免把「还没读到」误判成「已被删除」。 */
internal fun lookupPanel(panels: List<PanelConfig>?, panelId: String): PanelLookup = when {
    panels == null -> PanelLookup.Loading
    else -> panels.firstOrNull { it.id == panelId }
        ?.let(PanelLookup::Found)
        ?: PanelLookup.Missing
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OverviewScreen(
    container: AppContainer,
    panelId: String,
    onBack: () -> Unit,
    onSessionExpired: () -> Unit,
    onOpenLinks: (String) -> Unit,
) {
    val panels by container.panels.panels.collectAsStateWithLifecycle(initialValue = null)
    val panel = when (val lookup = lookupPanel(panels, panelId)) {
        PanelLookup.Loading -> {
            LoadingPanel(onBack = onBack)
            return
        }
        PanelLookup.Missing -> {
            MissingPanel(onBack = onBack)
            return
        }
        is PanelLookup.Found -> lookup.panel
    }

    val factory = remember(panel.id, panel.baseUrl, panel.certSha256) {
        OverviewViewModel.factory(container.json, container.sessions.clientFor(panel))
    }
    val viewModel: OverviewViewModel = viewModel(key = panel.id, factory = factory)
    val ui by viewModel.ui.collectAsStateWithLifecycle()

    LaunchedEffect(ui.sessionExpired) {
        if (ui.sessionExpired) {
            delay(1500)
            onSessionExpired()
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text(panel.name) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    TextButton(onClick = { onOpenLinks(panelId) }) {
                        Text(stringResource(R.string.links_entry))
                    }
                    if (ui.refreshing) {
                        CircularProgressIndicator(
                            modifier = Modifier
                                .padding(end = 16.dp)
                                .size(20.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        IconButton(onClick = viewModel::refresh, enabled = !ui.loading) {
                            Icon(Icons.Default.Refresh, contentDescription = "刷新")
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            val state = ui.state
            when {
                state == null && ui.loading -> CenteredMessage("正在读取面板状态…", showProgress = true)
                state == null -> ErrorPanel(
                    message = ui.error ?: "无法读取面板状态",
                    onRetry = viewModel::refresh,
                )
                else -> OverviewContent(
                    state = state,
                    groups = ui.groups,
                    isEmpty = ui.isEmpty,
                    error = ui.error,
                    onRetry = viewModel::refresh,
                )
            }
        }
    }
}

@Composable
private fun OverviewContent(
    state: PanelState,
    groups: List<OverviewGroup>,
    isEmpty: Boolean,
    error: String?,
    onRetry: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        error?.let { ErrorBanner(message = it, onRetry = onRetry) }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "node") { NodeSummary(state) }
            if (isEmpty) {
                item(key = "empty") { EmptyOverview(onRetry = onRetry) }
            } else {
                groups.forEach { group ->
                    item(key = "group:${group.id}") {
                        Text(
                            group.title,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    items(group.items, key = { "service:${group.id}:${it.id}" }) { item ->
                        ServiceCard(item)
                    }
                }
            }
        }
    }
}

@Composable
private fun NodeSummary(state: PanelState) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(
                state.node?.name?.ifBlank { state.node.id } ?: "未知节点",
                style = MaterialTheme.typography.titleLarge,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                summaryLine(state.summary),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun summaryLine(summary: StateSummary?): String {
    if (summary == null) return "尚未获得服务摘要"
    return buildString {
        append(summary.up).append('/').append(summary.total).append(" 在线")
        if (summary.down > 0) append(" · ").append(summary.down).append(" 异常")
        if (summary.depsBroken > 0) append(" · ").append(summary.depsBroken).append(" 依赖未就绪")
    }
}

@Composable
private fun ServiceCard(item: ServiceItem) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Row(Modifier.padding(16.dp)) {
            Box(
                modifier = Modifier
                    .padding(top = 6.dp)
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(healthColor(item.health)),
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        item.name.ifBlank { item.id },
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    item.latencyMs?.let {
                        Text(
                            "${it.roundToInt()} ms",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    healthLabel(item.health),
                    style = MaterialTheme.typography.labelMedium,
                    color = healthColor(item.health),
                )
                if (item.detail.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        item.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (item.depsBroken.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "依赖未就绪：${item.depsBroken.joinToString("、")}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                item.since?.let {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "自 ${formatSince(it)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun healthColor(health: ServiceHealth): Color = when (health) {
    ServiceHealth.UP -> MaterialTheme.colorScheme.primary
    ServiceHealth.DOWN -> MaterialTheme.colorScheme.error
    ServiceHealth.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
}

private fun healthLabel(health: ServiceHealth): String = when (health) {
    ServiceHealth.UP -> "正常"
    ServiceHealth.DOWN -> "异常"
    ServiceHealth.UNKNOWN -> "未知"
}

private fun formatSince(epochSeconds: Double): String = runCatching {
    Instant.ofEpochSecond(epochSeconds.toLong())
        .atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("MM-dd HH:mm:ss"))
}.getOrDefault("-")

@Composable
private fun ErrorBanner(message: String, onRetry: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onRetry) { Text("重试") }
        }
    }
}

@Composable
private fun ErrorPanel(message: String, onRetry: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            Icons.Default.Warning,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        TextButton(onClick = onRetry) { Text("重试") }
    }
}

@Composable
private fun EmptyOverview(onRetry: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("没有可显示的服务", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        Text(
            "面板返回的服务列表为空，可稍后刷新。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = onRetry) { Text("刷新") }
    }
}

@Composable
private fun CenteredMessage(message: String, showProgress: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (showProgress) {
            CircularProgressIndicator()
            Spacer(Modifier.height(16.dp))
        }
        Text(
            message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LoadingPanel(onBack: () -> Unit) {
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text("总览") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CircularProgressIndicator()
            Spacer(Modifier.height(16.dp))
            Text(
                "正在读取面板…",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MissingPanel(onBack: () -> Unit) {
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text("总览") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "面板不存在或已被删除",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
