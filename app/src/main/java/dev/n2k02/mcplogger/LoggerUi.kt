package dev.n2k02.mcplogger

import android.content.Context
import android.content.Intent
import android.content.ClipData
import android.content.ClipDescription
import android.os.Build
import android.content.ClipboardManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.n2k02.mcplogger.adb.AdbCoordinator
import dev.n2k02.mcplogger.adb.AdbRecoverySettings
import androidx.lifecycle.repeatOnLifecycle
import dev.n2k02.mcplogger.adb.AdbRecoveryLifecycle
import dev.n2k02.mcplogger.core.BridgeClient
import dev.n2k02.mcplogger.core.McpConnectionSetup
import dev.n2k02.mcplogger.core.StableMcpRelay
import dev.n2k02.mcplogger.core.LogMonitorService
import dev.n2k02.mcplogger.core.McpBootSettings
import dev.n2k02.mcplogger.core.MonitorState
import dev.n2k02.updater.N2K02UpdatePage
import dev.n2k02.updater.N2K02UpdateBadge
import dev.n2k02.updater.N2K02UpdateBadgedIcon
import kotlinx.coroutines.launch
import dev.n2k02.theme.N2K02DashboardPanel
import dev.n2k02.theme.N2K02SettingsGroup
import dev.n2k02.theme.N2K02SettingsRow
import dev.n2k02.theme.N2K02SettingsDivider

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LoggerApp(onQuit: () -> Unit) {
    var page by rememberSaveable { mutableStateOf(Page.HOME) }
    var subpageParent by rememberSaveable { mutableStateOf(Page.SETTINGS) }
    fun navigateTo(destination: Page) {
        val next = LoggerNavigation(page, subpageParent).open(destination)
        page = next.page
        subpageParent = next.parent
    }
    fun navigateBack() {
        val next = LoggerNavigation(page, subpageParent).back()
        page = next.page
        subpageParent = next.parent
    }
    // mRadio-style system/predictive Back: subpage -> parent, Settings -> Home.
    // Home does not intercept Back, so Android keeps its normal exit behavior.
    BackHandler(enabled = page != Page.HOME) { navigateBack() }

    val context = LocalContext.current
    val backend by dev.n2k02.mcplogger.adb.ConnectionBackend.selected.collectAsState()
    LaunchedEffect(backend) { if (backend == null) navigateTo(Page.SHIZUKU) }
    val status by LiveUpdater.controller.status.collectAsState()
    val tunnel by MonitorState.tunnel.collectAsState()
    val foregroundServiceActive by MonitorState.foregroundServiceActive.collectAsState()
    val tunnelStatusTone = if (foregroundServiceActive) tunnelTone(tunnel) else Tone.BAD
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    scrolledContainerColor = MaterialTheme.colorScheme.background,
                ),
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            when (page) {
                                Page.HOME -> Icons.Rounded.Home
                                Page.SETTINGS -> Icons.Rounded.Settings
                                Page.SHIZUKU -> Icons.Rounded.SettingsInputAntenna
                                Page.BRIDGE -> Icons.Rounded.Cloud
                                Page.MCP_AUDITS -> Icons.Rounded.ManageSearch
                                Page.LOGS -> Icons.Rounded.Terminal
                                Page.LOCAL_ISSUES -> Icons.Rounded.ReportProblem
                                Page.DEPLOYMENTS -> Icons.Rounded.Download
                                Page.UPDATES -> Icons.Rounded.SystemUpdate
                            }, null, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(page.title, style = MaterialTheme.typography.titleMedium)
                    }
                },
                navigationIcon = if (page !in listOf(Page.HOME, Page.MCP_AUDITS, Page.LOGS, Page.SETTINGS)) {
                    { IconButton(onClick = { navigateBack() }) {
                        Icon(Icons.Rounded.ArrowBack, "Back")
                    } }
                } else { {} },
                actions = {
                    IconButton(onClick = { navigateTo(Page.BRIDGE) }) {
                        Icon(Icons.Rounded.Cloud,
                            contentDescription = if (foregroundServiceActive) "MCP tunnel status: $tunnel" else "MCP foreground service stopped",
                            tint = tunnelStatusTone.colors().dot,
                            modifier = Modifier.size(22.dp))
                    }
                    Icon(painter = painterResource(R.drawable.ic_app_mark),
                        contentDescription = "MCP Logger", tint = Color.Unspecified,
                        modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("MCP Logger", style = MaterialTheme.typography.labelSmall)
                    Spacer(Modifier.width(12.dp))
                }
            )
        },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer, tonalElevation = 0.dp) {
                NavigationBarItem(selected = LoggerNavigation(page, subpageParent).homeSelected,
                    onClick = { navigateTo(Page.HOME) },
                    icon = { Icon(Icons.Rounded.Home, null) }, label = { Text("Home") })
                NavigationBarItem(selected = LoggerNavigation(page, subpageParent).auditsSelected,
                    onClick = { navigateTo(Page.MCP_AUDITS) },
                    icon = { Icon(Icons.Rounded.ManageSearch, null) },
                    label = { Text("Audits") })
                NavigationBarItem(selected = LoggerNavigation(page, subpageParent).logsSelected,
                    onClick = { navigateTo(Page.LOGS) },
                    icon = { Icon(Icons.Rounded.Terminal, null) },
                    label = { Text("Logs") })
                NavigationBarItem(selected = LoggerNavigation(page, subpageParent).settingsSelected,
                    onClick = { navigateTo(Page.SETTINGS) },
                    icon = { N2K02UpdateBadgedIcon(status) {
                        Icon(Icons.Rounded.Settings, null) } }, label = { Text("Settings") })
                NavigationBarItem(selected = false, onClick = onQuit,
                    icon = { Icon(Icons.Rounded.PowerSettingsNew, null) }, label = { Text("Quit") })
            }
        }
    ) { padding ->
        when (page) {
            Page.HOME -> HomePage(Modifier.padding(padding),
                onAdb = { navigateTo(Page.SHIZUKU) }, onMcp = { navigateTo(Page.BRIDGE) },
                onIssues = { navigateTo(Page.LOCAL_ISSUES) })
            Page.SETTINGS -> Column(
                Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                N2K02SettingsGroup("Connection & access") {
                    SettingsRow("Connection", "Choose ADB or Shizuku and manage access",
                        Icons.Rounded.SettingsInputAntenna) { navigateTo(Page.SHIZUKU) }
                    N2K02SettingsDivider()
                    SettingsRow("MCP connection", "Local MCP server and secure public tunnel",
                        Icons.Rounded.Cloud) { navigateTo(Page.BRIDGE) }
                    N2K02SettingsDivider()
                    SettingsRow("AI UI testing", "Authorize or stop automatic app testing in Android", Icons.Rounded.Settings) {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }
                }
                N2K02SettingsGroup("Diagnostics") {
                    SettingsRow("Local issues", "Saved evidence, AI review and deletion status",
                        Icons.Rounded.ReportProblem) { navigateTo(Page.LOCAL_ISSUES) }
                }
                N2K02SettingsGroup("App") {
                    SettingsRow("APK installations", "MCP installation permission and history", Icons.Rounded.Download) { navigateTo(Page.DEPLOYMENTS) }
                    N2K02SettingsDivider()
                    N2K02SettingsRow(title = "About & updates",
                        subtitle = "Stable and experimental APK updates", icon = Icons.Rounded.SystemUpdate,
                        onClick = { navigateTo(Page.UPDATES) }, trailing = { N2K02UpdateBadge(status) })
                }
            }
            Page.SHIZUKU -> Column(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
                ConnectionSettingsPage()
            }
            Page.BRIDGE -> BridgePage(Modifier.padding(padding))
            Page.MCP_AUDITS -> McpAuditsScreen(Modifier.padding(padding))
            Page.LOGS -> LogsPage(Modifier.padding(padding)) { navigateTo(Page.LOCAL_ISSUES) }
            Page.LOCAL_ISSUES -> LocalIssuesScreen(Modifier.padding(padding))
            Page.DEPLOYMENTS -> DeploymentSettingsPage(Modifier.padding(padding))
            Page.UPDATES -> {
                val experiment by LiveUpdater.experimentalEnabled.collectAsState()
                N2K02UpdatePage(
                    controller = LiveUpdater.controller,
                    installGuard = LiveUpdater.installGuard,
                    experimentalEnabled = experiment,
                    onExperimentalEnabledChange = LiveUpdater::setExperimentalEnabled,
                    modifier = Modifier.padding(padding))
            }
        }
    }
}
@Composable
private fun SettingsRow(title: String, subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
    N2K02SettingsRow(title = title, subtitle = subtitle, icon = icon, onClick = onClick)
}

@Composable
private fun HomePage(modifier: Modifier,
    onAdb: () -> Unit, onMcp: () -> Unit, onIssues: () -> Unit) {
    HomeDashboard(modifier, onAdb, onMcp, onIssues)
}

@Composable
private fun BridgePage(modifier: Modifier) {
    val context = LocalContext.current
    val local by MonitorState.localMcp.collectAsState()
    val tunnel by MonitorState.tunnel.collectAsState()
    val publicUrl by MonitorState.publicMcpUrl.collectAsState()
    var startMcpOnBoot by remember { mutableStateOf(McpBootSettings.startOnBoot(context)) }
    val clientToken = BridgeClient.clientTokenState(context).collectAsState().value.orEmpty()
    val aiConnections by StableMcpRelay.connectors.collectAsState()
    val legacyClients by dev.n2k02.mcplogger.core.LocalMcpOAuth.connected.collectAsState()
    var permanentUrl by remember { mutableStateOf(StableMcpRelay.savedUrl(context)) }
    var editingPermanentUrl by remember { mutableStateOf(StableMcpRelay.publicMcpUrl(context) == null) }
    var showSetup by remember { mutableStateOf(false) }
    // Do not save secrets in a Compose state bundle.
    var permanentKey by remember { mutableStateOf(StableMcpRelay.savedKey(context)) }
    var hint by remember { mutableStateOf("") }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(publicUrl, clientToken, aiConnections.cloudOAuth, lifecycleOwner) {
        if (!aiConnections.cloudOAuth) {
            // Only while this page is on screen.
            lifecycleOwner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                while (true) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        dev.n2k02.mcplogger.core.LocalMcpOAuth.refreshState(context)
                    }
                    kotlinx.coroutines.delay(30_000)
                }
            }
        }
    }
    val stableUrl = StableMcpRelay.publicMcpUrl(context)
    val serverRunning = local == "Local server running"
    val online = tunnel == "Public MCP connected"
    val tone = if (stableUrl == null) Tone.IDLE else tunnelTone(tunnel)
    val publicStatus = when {
        stableUrl == null -> "Setup needed"
        online -> "Online"
        tone == Tone.BUSY -> "Connecting"
        else -> "Offline"
    }
    val identity = dev.n2k02.mcplogger.core.McpDeviceIdentity.details(context)
    val legacyProviders = McpConnectionCardPolicy.legacyProviders(legacyClients.map { it.domain })

    fun copy(label: String, value: String, sensitive: Boolean = false) {
        if (value.isBlank()) return
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText(label, value)
        if (sensitive && Build.VERSION.SDK_INT >= 33) {
            clip.description.extras = (clip.description.extras ?: android.os.PersistableBundle()).apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        clipboard.setPrimaryClip(clip)
        hint = if (sensitive) "$label copied. Clear the clipboard after use." else "$label copied."
    }
    fun sendAction(action: String) {
        runCatching {
            androidx.core.content.ContextCompat.startForegroundService(context,
                Intent(context, LogMonitorService::class.java).setAction(action))
        }.onFailure { hint = "Cannot start MCP service: " + it.javaClass.simpleName }
    }
    fun openClient(url: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
            .onFailure { hint = "Unable to open connector settings." }
    }

    Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        N2K02DashboardPanel(modifier = Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                CardHeader(Icons.Rounded.Cloud, "MCP server", tone, publicStatus)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(identity.optString("device_name"), style = MaterialTheme.typography.titleMedium)
                        Text("Android " + identity.optString("android_version") + " · " +
                            if (serverRunning) "Local server running" else local,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    StatusBadge(if (serverRunning) "Running" else "Stopped", localMcpTone(local))
                }
                OutlinedTextField(value = stableUrl.orEmpty(), onValueChange = {}, readOnly = true,
                    label = { Text("MCP URL") }, modifier = Modifier.fillMaxWidth(), singleLine = false,
                    maxLines = 3, trailingIcon = {
                        IconButton(onClick = { copy("Permanent MCP URL", stableUrl.orEmpty()) },
                            enabled = !stableUrl.isNullOrBlank()) {
                            Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy permanent MCP URL")
                        }
                    })
                if (!online && stableUrl != null) Text(tunnel, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(modifier = Modifier.weight(1f), onClick = {
                        if (serverRunning) {
                            runCatching {
                                context.startService(Intent(context, LogMonitorService::class.java)
                                    .setAction(LogMonitorService.LOCAL_STOP))
                                hint = "Stopping server…"
                            }.onFailure { hint = "Cannot stop MCP service: " + it.javaClass.simpleName }
                        } else sendAction(LogMonitorService.LOCAL_START)
                    }) {
                        Icon(if (serverRunning) Icons.Rounded.Stop else Icons.Rounded.PlayArrow, null)
                        Spacer(Modifier.width(4.dp))
                        Text(if (serverRunning) "Stop" else "Start")
                    }
                    OutlinedButton(modifier = Modifier.weight(1f),
                        onClick = { sendAction(LogMonitorService.TUNNEL_RESTART) }, enabled = serverRunning) {
                        Icon(Icons.Rounded.Refresh, null)
                        Spacer(Modifier.width(4.dp))
                        Text("Reconnect")
                    }
                }
            }
        }
        N2K02DashboardPanel(modifier = Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CardHeader(Icons.Rounded.Link, "AI connections", Tone.IDLE, null)
                for ((provider, label, url) in listOf(
                    Triple("chatgpt", "ChatGPT", "https://chatgpt.com/plugins"),
                    Triple("claude", "Claude", "https://claude.ai/new#customize/connectors/yours"))) {
                    val state = McpConnectionCardPolicy.providerState(provider, online,
                        aiConnections.cloudOAuth, aiConnections.connected, legacyProviders)
                    Row(Modifier.fillMaxWidth().clickable { openClient(url) }.heightIn(min = 48.dp).padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.SmartToy, contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        StatusBadge(state.label, state.tone)
                        Icon(Icons.Rounded.ChevronRight, contentDescription = "Open " + label)
                    }
                    if (provider == "chatgpt") HorizontalDivider()
                }
                Text(if (aiConnections.cloudOAuth) "Server sign-in · badges show recent activity."
                    else if (!online) "Sign-in status unavailable while offline."
                    else "Phone sign-in · badges show valid local authorizations.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { showSetup = !showSetup }) {
                    Text(if (showSetup) "Hide connection help" else "Connection help")
                    Icon(if (showSetup) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                }
                if (showSetup) {
                    Text("Copy the MCP URL and add it to your AI client's custom connector using OAuth and automatic registration (DCR). Verify the client and callback domain before approving.",
                        style = MaterialTheme.typography.bodySmall)
                    Text(if (aiConnections.cloudOAuth)
                        "Sign in with the original phone's existing MCP client access key, configured as the Logger owner key on the server. Other phones retain their own local keys."
                        else "Approve using the MCP client access key below. This key can also be reused for server sign-in.",
                        style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(value = clientToken,
                        onValueChange = {}, readOnly = true, label = { Text("MCP client access key") },
                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                        visualTransformation = PasswordVisualTransformation(), trailingIcon = {
                            IconButton(onClick = { copy("MCP client access key", clientToken, sensitive = true) },
                                enabled = clientToken.isNotBlank()) {
                                Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy MCP client access key")
                            }
                        })
                    Text("Manage or disconnect the connector in ChatGPT or Claude. Logs stay on the phone until an authorized request.",
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        N2K02DashboardPanel(modifier = Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CardHeader(Icons.Rounded.Settings, "Server settings", Tone.IDLE, null)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Start MCP on boot", modifier = Modifier.weight(1f))
                    Switch(checked = startMcpOnBoot, onCheckedChange = {
                        startMcpOnBoot = it
                        McpBootSettings.setStartOnBoot(context, it)
                    })
                }
                HorizontalDivider()
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Device ID", style = MaterialTheme.typography.bodyMedium)
                        Text(identity.optString("device_id"), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = { copy("Device ID", identity.optString("device_id")) }) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy device ID")
                    }
                }
                Text("Device enrollment and shared diagnostics are automatic.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                HorizontalDivider()
                TextButton(onClick = {
                    permanentUrl = StableMcpRelay.savedUrl(context)
                    permanentKey = StableMcpRelay.savedKey(context)
                    editingPermanentUrl = !editingPermanentUrl
                }) { Text(if (editingPermanentUrl) "Hide endpoint setup" else "Change permanent endpoint") }
                if (editingPermanentUrl) {
                    OutlinedTextField(value = permanentUrl, onValueChange = { permanentUrl = it },
                        label = { Text("Permanent HTTPS MCP URL") }, modifier = Modifier.fillMaxWidth(),
                        singleLine = false, maxLines = 3)
                    OutlinedTextField(value = permanentKey, onValueChange = { permanentKey = it },
                        label = { Text("Worker registration secret") }, modifier = Modifier.fillMaxWidth(),
                        singleLine = true, visualTransformation = PasswordVisualTransformation())
                    FilledTonalButton(onClick = {
                        if (permanentUrl.isNotBlank() && permanentKey.isNotBlank() &&
                            StableMcpRelay.save(context, permanentUrl, permanentKey)) {
                            editingPermanentUrl = false
                            permanentKey = ""
                            hint = "Endpoint saved. Connecting…"
                            sendAction(LogMonitorService.TUNNEL_RESTART)
                        } else hint = "Enter a valid Worker MCP URL and its matching registration secret."
                    }) { Text("Save and connect") }
                }
                if (hint.isNotEmpty()) Text(hint, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun LogsPage(modifier: Modifier, onIssues: () -> Unit) {
    LogcatScreen(modifier, onIssues)
}
