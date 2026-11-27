package com.mozunitor.app.feature.links

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mozunitor.app.AppContainer
import com.mozunitor.app.R
import com.mozunitor.app.feature.overview.PanelLookup
import com.mozunitor.app.feature.overview.lookupPanel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 服务入口：列出面板声明为 kind=link 的服务，按面板主机与转发端口改写后
 * 交给 [LinkPolicy] 决定应用内、外部浏览器或拦截。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LinksScreen(
    container: AppContainer,
    panelId: String,
    onBack: () -> Unit,
    onSessionExpired: () -> Unit,
    onOpenOps: (serviceId: String) -> Unit,
) {
    val panels by container.panels.panels.collectAsStateWithLifecycle(initialValue = null)
    val panel = when (val lookup = lookupPanel(panels, panelId)) {
        PanelLookup.Loading -> {
            LinksLoadingPanel(onBack)
            return
        }

        PanelLookup.Missing -> {
            LinksMissingPanel(onBack)
            return
        }

        is PanelLookup.Found -> lookup.panel
    }

    val context = LocalContext.current
    val settings = remember { LinksSettingsStore(context.applicationContext) }
    val factory = remember(panel.id, panel.baseUrl, panel.certSha256) {
        LinksViewModel.factory(
            panel = panel,
            json = container.json,
            client = container.sessions.clientFor(panel),
            settings = settings,
            credentials = container.credentials,
        )
    }
    val viewModel: LinksViewModel = viewModel(key = panel.id, factory = factory)
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val password by viewModel.password.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    var openUrl by rememberSaveable { mutableStateOf<String?>(null) }
    var openTitle by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(ui.sessionExpired) {
        if (ui.sessionExpired) {
            delay(1500)
            onSessionExpired()
        }
    }

    fun notify(message: String) {
        scope.launch { snackbar.showSnackbar(message) }
    }

    fun open(entry: LinkEntry) {
        when (val decision = viewModel.decide(entry.url)) {
            is LinkDecision.WebView -> {
                openTitle = entry.label
                openUrl = decision.url
            }

            is LinkDecision.External -> runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(decision.url)))
            }.onFailure {
                notify(context.getString(R.string.links_no_browser))
            }

            is LinkDecision.Blocked -> notify(decision.reason)
        }
    }

    if (openUrl != null) {
        LinkWebViewPage(
            title = openTitle,
            url = openUrl.orEmpty(),
            panel = panel,
            password = password,
            onClose = { openUrl = null },
        )
        return
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "${panel.name} · ${stringResource(R.string.links_title)}",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.links_back),
                        )
                    }
                },
                actions = {
                    IconButton(onClick = viewModel::refresh) {
                        Icon(
                            Icons.Default.Refresh,
                            contentDescription = stringResource(R.string.links_refresh),
                        )
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { innerPadding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            ExternalOpenCard(
                allowExternal = ui.allowExternal,
                onChange = viewModel::setAllowExternal,
            )
            if (ui.refreshing) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (ui.loaded) {
                ui.error?.let { message -> LinksErrorBanner(message, viewModel::refresh) }
            }
            when {
                !ui.loaded && ui.loading ->
                    LinksLoading(stringResource(R.string.links_loading))

                !ui.loaded ->
                    LinksLoadFailure(
                        message = ui.error ?: stringResource(R.string.links_load_error),
                        onRetry = viewModel::refresh,
                    )

                ui.isEmpty -> LinksEmpty(onRetry = viewModel::refresh)

                else -> LinksList(
                    sections = ui.sections,
                    allowExternal = ui.allowExternal,
                    decide = viewModel::decide,
                    onOpen = ::open,
                    onOpenOps = onOpenOps,
                )
            }
        }
    }
}

@Composable
private fun ExternalOpenCard(allowExternal: Boolean, onChange: (Boolean) -> Unit) {
    Card(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(
            Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.links_allow_external),
                    style = MaterialTheme.typography.titleSmall,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(R.string.links_allow_external_summary),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (allowExternal) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            Spacer(Modifier.width(12.dp))
            Switch(checked = allowExternal, onCheckedChange = onChange)
        }
    }
}

@Composable
private fun LinksList(
    sections: List<LinkSection>,
    allowExternal: Boolean,
    decide: (String, Boolean) -> LinkDecision,
    onOpen: (LinkEntry) -> Unit,
    onOpenOps: (String) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        sections.forEach { section ->
            item(key = "section:${section.id}") {
                Text(
                    section.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            section.services.forEachIndexed { index, service ->
                item(key = "service:${section.id}:$index:${service.id}") {
                    LinkServiceCard(service, allowExternal, decide, onOpen, onOpenOps)
                }
            }
        }
    }
}

@Composable
private fun LinkServiceCard(
    service: LinkService,
    allowExternal: Boolean,
    decide: (String, Boolean) -> LinkDecision,
    onOpen: (LinkEntry) -> Unit,
    onOpenOps: (String) -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    service.name,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { onOpenOps(service.id) }) {
                    Text(stringResource(R.string.ops_action))
                }
            }
            Spacer(Modifier.height(4.dp))
            if (service.entries.isEmpty()) {
                Text(
                    stringResource(R.string.ops_no_entries),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    service.entries.forEach { entry ->
                        EntryRow(entry, decide(entry.url, allowExternal), onOpen)
                    }
                }
            }
        }
    }
}

@Composable
private fun EntryRow(entry: LinkEntry, decision: LinkDecision, onOpen: (LinkEntry) -> Unit) {
    val badge = when (decision) {
        is LinkDecision.WebView ->
            stringResource(R.string.links_badge_webview) to MaterialTheme.colorScheme.primary

        is LinkDecision.External ->
            stringResource(R.string.links_badge_browser) to MaterialTheme.colorScheme.secondary

        is LinkDecision.Blocked ->
            stringResource(R.string.links_badge_blocked) to MaterialTheme.colorScheme.error
    }
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(entry.label, style = MaterialTheme.typography.bodyLarge)
            Text(
                entry.url,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            badge.first,
            style = MaterialTheme.typography.labelSmall,
            color = badge.second,
        )
        TextButton(onClick = { onOpen(entry) }) {
            Text(stringResource(R.string.links_open))
        }
    }
}

@Composable
private fun LinksErrorBanner(message: String, onRetry: () -> Unit) {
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
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
            )
            TextButton(onClick = onRetry) {
                Text(
                    stringResource(R.string.links_retry),
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
    }
}

@Composable
private fun LinksLoading(message: String) {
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
private fun LinksLoadFailure(message: String, onRetry: () -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            stringResource(R.string.links_load_error),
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
        TextButton(onClick = onRetry) { Text(stringResource(R.string.links_retry)) }
    }
}

@Composable
private fun LinksEmpty(onRetry: () -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            stringResource(R.string.links_empty),
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.links_empty_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(16.dp))
        TextButton(onClick = onRetry) { Text(stringResource(R.string.links_retry)) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LinksLoadingPanel(onBack: () -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.links_title)) },
                navigationIcon = { BackButton(onBack) },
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
                stringResource(R.string.links_panel_loading),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LinksMissingPanel(onBack: () -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.links_title)) },
                navigationIcon = { BackButton(onBack) },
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
                stringResource(R.string.links_panel_missing),
                style = MaterialTheme.typography.titleMedium,
            )
        }
    }
}

@Composable
private fun BackButton(onBack: () -> Unit) {
    IconButton(onClick = onBack) {
        Icon(
            Icons.AutoMirrored.Filled.ArrowBack,
            contentDescription = stringResource(R.string.links_back),
        )
    }
}
