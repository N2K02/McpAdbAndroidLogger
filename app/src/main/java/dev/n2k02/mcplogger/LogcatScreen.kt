package dev.n2k02.mcplogger

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.ImageView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import dev.n2k02.mcplogger.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class LogcatTab(val title: String) {
    LOGS("Logs"), FILTERS("Filters"), STORAGE("Storage")
}

private data class InstalledApp(val packageName: String, val label: String)

/** Real installed-app labels; launcher visibility is declared in the manifest. */
private fun resolveApps(context: Context, names: List<String>): List<InstalledApp> =
    names.map { pkg ->
        val title = runCatching {
            val info = context.packageManager.getApplicationInfo(pkg, 0)
            context.packageManager.getApplicationLabel(info).toString()
        }.getOrNull().orEmpty().ifBlank { pkg }
        InstalledApp(pkg, title)
    }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })

@Composable
private fun AppIcon(packageName: String, modifier: Modifier = Modifier) {
    if (packageName.isBlank()) {
        Icon(Icons.Rounded.Apps, contentDescription = null, modifier = modifier.size(32.dp))
        return
    }
    val context = LocalContext.current
    val drawable = remember(packageName) {
        runCatching { context.packageManager.getApplicationIcon(packageName) }
            .getOrElse { context.packageManager.defaultActivityIcon }
    }
    AndroidView(
        factory = { ImageView(it).apply { scaleType = ImageView.ScaleType.FIT_CENTER } },
        update = { it.setImageDrawable(drawable) },
        modifier = modifier.size(34.dp),
    )
}

@Composable
private fun AppPickerDialog(apps: List<InstalledApp>, selected: String,
                            onPick: (String) -> Unit, onDismiss: () -> Unit) {
    var query by remember { mutableStateOf("") }
    val visible = remember(apps, query) {
        apps.filter {
            it.label.contains(query.trim(), ignoreCase = true) ||
                it.packageName.contains(query.trim(), ignoreCase = true)
        }
    }
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text("Filter Android apps") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(query, { query = it }, singleLine = true,
                    label = { Text("Find app by name or package") },
                    leadingIcon = { Icon(Icons.Rounded.Search, null) },
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth())
                LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 430.dp)) {
                    item {
                        ListItem(
                            headlineContent = { Text("All applications") },
                            leadingContent = { AppIcon("") },
                            trailingContent = {
                                if (selected.isBlank()) Icon(Icons.Rounded.Check, null)
                            },
                            modifier = Modifier.clickable { onPick("") })
                    }
                    items(visible, key = { it.packageName }) { app ->
                        ListItem(
                            headlineContent = { Text(app.label, maxLines = 1) },
                            supportingContent = { Text(app.packageName,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodySmall) },
                            leadingContent = { AppIcon(app.packageName) },
                            trailingContent = {
                                if (app.packageName == selected) Icon(Icons.Rounded.Check, null)
                            },
                            modifier = Modifier.clickable { onPick(app.packageName) })
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        })
}

/** Android Logcat snapshot viewer; no automatic collection while idle. */
@Composable
internal fun LogcatScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val logs by MonitorState.logs.collectAsState()
    val packages by MonitorState.packages.collectAsState()
    val uids by MonitorState.packageUids.collectAsState()
    val filter by MonitorState.logFilter.collectAsState()
    val active by MonitorState.active.collectAsState()
    val adbVerified by dev.n2k02.mcplogger.adb.AdbCoordinator.verified.collectAsState()
    val deviceLogcatClearing by MonitorState.clearingDeviceLogcat.collectAsState()
    val deviceLogcatStatus by MonitorState.logcatMaintenanceStatus.collectAsState()
    val stats by MonitorState.captureStats.collectAsState()
    val recentRequest by MonitorState.recentLogRequest.collectAsState()
    val apps by produceState(initialValue = emptyList<InstalledApp>(), key1 = packages) {
        value = withContext(Dispatchers.IO) { resolveApps(context, packages) }
    }
    val filtered = remember(logs, filter, uids, stats.scanCycles) {
        LogViewPolicy.select(logs, filter, uids, System.currentTimeMillis())
    }
    val currentApp = apps.firstOrNull { it.packageName == filter.packageName }
    val activeFilterCount = LogViewPolicy.activeFilterCount(filter)
    var showPicker by remember { mutableStateOf(false) }
    // Share Home's settled-page navigation behavior: both swipes and taps are
    // remembered, and Back visits the preceding tab before exiting Logs.
    var tabHistory by rememberSaveable {
        mutableStateOf(listOf(LogcatTab.LOGS.ordinal))
    }
    val pagerState = rememberPagerState(
        initialPage = tabHistory.last(), pageCount = { LogcatTab.entries.size }
    )
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }
            .distinctUntilChanged()
            .collect { page ->
                tabHistory = HomeTabHistory.visit(tabHistory, page, LogcatTab.entries.size)
            }
    }
    BackHandler(enabled = HomeTabHistory.canGoBack(tabHistory)) {
        val prior = HomeTabHistory.back(tabHistory)
        tabHistory = prior
        scope.launch { pagerState.scrollToPage(prior.last()) }
    }
    fun selectLogcatTab(destination: LogcatTab) {
        scope.launch { pagerState.animateScrollToPage(destination.ordinal) }
    }
    var clearConfirmation by remember { mutableStateOf(false) }
    var deviceClearConfirmation by remember { mutableStateOf(false) }
    var timeExpanded by remember { mutableStateOf(false) }
    var levelExpanded by remember { mutableStateOf(false) }
    var actionMenu by remember { mutableStateOf(false) }
    val recentFirst = remember(filtered) { filtered.asReversed() }
    var exportSnapshot by remember { mutableStateOf<List<LogEvent>>(emptyList()) }
    var feedback by remember { mutableStateOf("") }
    var profileDialog by remember { mutableStateOf(false) }
    var profileName by remember { mutableStateOf("audio") }
    var profileTags by remember { mutableStateOf("SEQ-Audio:V, AndroidRuntime:E, AudioFlinger:W") }

    fun update(next: LogViewFilter) {
        MonitorState.logFilter.value = next
        MonitorState.selectedPackage.value = next.packageName
    }
    fun copy(title: String, entries: List<LogEvent>) {
        if (entries.isEmpty()) return
        // Avoid Android clipboard Binder size limits; full result is available via Export.
        val selected = entries.takeLast(200)
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText(title, LogExportFormatter.export(selected))
        if (Build.VERSION.SDK_INT >= 33) {
            clip.description.extras = (clip.description.extras ?: android.os.PersistableBundle()).apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        clipboard.setPrimaryClip(clip)
        feedback = "Copied " + selected.size + " redacted logs" +
            if (entries.size > selected.size) " (latest 200; Export saves all)" else ""
    }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) {
            val snapshot = exportSnapshot
            scope.launch {
                val saved = withContext(Dispatchers.IO) {
                    runCatching {
                        val stream = context.contentResolver.openOutputStream(uri)
                            ?: error("Storage destination unavailable")
                        stream.bufferedWriter(Charsets.UTF_8).use { writer ->
                            writer.write(LogExportFormatter.export(snapshot))
                        }
                        snapshot.size
                    }.getOrDefault(-1)
                }
                feedback = if (saved >= 0)
                    "Saved " + saved + " redacted logs to selected storage"
                else "Could not save logs; select another destination"
            }
        }
    }

    val jsonLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            val rows = exportSnapshot.toList()
            scope.launch {
                feedback = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri)?.use {
                            it.write(DiagnosticLogExport.json(rows).toByteArray(Charsets.UTF_8))
                        } ?: error("Storage unavailable")
                        "Saved redacted JSON"
                    }.getOrElse { "Could not save JSON" }
                }
            }
        }
    }
    val zipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) {
            val rows = exportSnapshot.toList()
            scope.launch {
                feedback = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri)?.use {
                            it.write(DiagnosticLogExport.zip(rows))
                        } ?: error("Storage unavailable")
                        "Saved redacted ZIP"
                    }.getOrElse { "Could not save ZIP" }
                }
            }
        }
    }
    if (profileDialog) {
        AlertDialog(onDismissRequest = { profileDialog = false },
            title = { Text("Diagnostic profile") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(profileName, { profileName = it.trim().lowercase() },
                        label = { Text("Name (or built-in profile)") }, singleLine = true)
                    OutlinedTextField(profileTags, { profileTags = it },
                        label = { Text("Comma-separated TAG:LEVEL") }, minLines = 2)
                    Text("Saved profiles stay private to this device. Remote MCP may read profiles but cannot edit them.",
                        style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val tags = profileTags.split(',').map { it.trim() }
                        .filter { it.isNotEmpty() }
                    feedback = runCatching {
                        DiagnosticProfileStore.save(context, profileName, tags)
                        "Saved diagnostic profile " + profileName
                    }.getOrElse { "Invalid or reserved profile; use a unique name and valid tags" }
                    if (feedback.startsWith("Saved")) profileDialog = false
                }) { Text("Save") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        feedback = runCatching {
                            DiagnosticProfileStore.remove(context, profileName)
                            "Removed profile " + profileName
                        }.getOrElse { "No saved custom profile to remove" }
                        profileDialog = false
                    }) { Text("Delete") }
                    TextButton(onClick = { profileDialog = false }) { Text("Close") }
                }
            })
    }

    if (showPicker) AppPickerDialog(apps, filter.packageName,
        onPick = { update(filter.copy(packageName = it)); showPicker = false },
        onDismiss = { showPicker = false })
    if (clearConfirmation) {
        AlertDialog(onDismissRequest = { clearConfirmation = false },
            title = { Text("Clear captured Logcat?") },
            text = { Text("Discard the current in-memory logs. New entries appear only after another search. This does not erase Android's system log buffer.") },
            confirmButton = {
                TextButton(onClick = {
                    LogMonitorService.clear()
                    clearConfirmation = false
                    feedback = "Captured logs cleared"
                }) { Text("Clear logs") }
            },
            dismissButton = {
                TextButton(onClick = { clearConfirmation = false }) { Text("Cancel") }
            })
    }

    if (deviceClearConfirmation) {
        AlertDialog(
            onDismissRequest = { deviceClearConfirmation = false },
            title = { Text("Clear all Android Logcat buffers?") },
            text = { Text("Runs logcat -b all -c through verified ADB shell UID 2000. " +
                "This deletes logs from ALL apps in Android's system Logcat buffers, " +
                "including crash, events and radio where permitted. It cannot be undone. " +
                "MCP audit history is not deleted. New logs will appear as apps keep running.") },
            confirmButton = {
                TextButton(onClick = {
                    deviceClearConfirmation = false
                    feedback = "Clearing Android Logcat..."
                    context.startService(Intent(context, LogMonitorService::class.java)
                        .setAction(LogMonitorService.CLEAR_DEVICE_LOGCAT))
                }) { Text("Clear device Logcat") }
            },
            dismissButton = {
                TextButton(onClick = { deviceClearConfirmation = false }) { Text("Cancel") }
            })
    }

    Column(modifier.fillMaxSize()) {
        // Portrait-first: filter/storage controls never occupy the Logcat viewport.
        TabRow(selectedTabIndex = pagerState.currentPage) {
            LogcatTab.entries.forEach { destination ->
                Tab(selected = pagerState.currentPage == destination.ordinal,
                    onClick = { selectLogcatTab(destination) },
                    text = {
                        Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(when (destination) {
                                LogcatTab.LOGS -> Icons.Rounded.Terminal
                                LogcatTab.FILTERS -> Icons.Rounded.FilterAlt
                                LogcatTab.STORAGE -> Icons.Rounded.Storage
                            }, null, modifier = Modifier.size(16.dp))
                            Text(destination.title, maxLines = 1,
                                style = MaterialTheme.typography.labelLarge)
                            if (destination == LogcatTab.FILTERS && activeFilterCount > 0) {
                                Badge { Text(activeFilterCount.toString()) }
                            }
                        }
                    })
            }
        }
        HorizontalPager(state = pagerState, modifier = Modifier.weight(1f)) { page ->
            when (LogcatTab.entries[page]) {
            LogcatTab.LOGS -> {
                // A single full-size layout root is required for each pager page.
                Column(Modifier.fillMaxSize()) {
                    Row(Modifier.fillMaxWidth().padding(
                            start = 8.dp, end = 8.dp, top = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(filtered.size.toString() + " shown · " + logs.size + " buffered",
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f))
                        Text(if (active) "● Reading" else "● Idle",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (active) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant)
                        Button(onClick = {
                            ContextCompat.startForegroundService(context,
                                Intent(context, LogMonitorService::class.java)
                                    .setAction(LogMonitorService.START))
                        }, enabled = !active && !deviceLogcatClearing && adbVerified,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
                            Icon(Icons.Rounded.Search, contentDescription = null,
                                modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Search")
                        }
                        Box {
                            IconButton(onClick = { actionMenu = true }) {
                                Icon(Icons.Rounded.MoreVert, contentDescription = "Log actions")
                            }
                            DropdownMenu(expanded = actionMenu, onDismissRequest = { actionMenu = false }) {
                                DropdownMenuItem(text = { Text("Copy visible logs") },
                                    enabled = filtered.isNotEmpty(), onClick = {
                                        actionMenu = false
                                        copy("Filtered Android Logcat", filtered)
                                    })
                                DropdownMenuItem(text = { Text("Export visible logs") },
                                    enabled = filtered.isNotEmpty(), onClick = {
                                        actionMenu = false
                                        exportSnapshot = filtered.toList()
                                        exportLauncher.launch("Android-Logcat-" +
                                            System.currentTimeMillis().toString() + ".txt")
                                    })
                                DropdownMenuItem(text = { Text("Export visible JSON") },
                                    enabled = filtered.isNotEmpty(), onClick = {
                                        actionMenu = false
                                        exportSnapshot = filtered.toList()
                                        jsonLauncher.launch("Android-Logcat-" +
                                            System.currentTimeMillis() + ".json")
                                    })
                                DropdownMenuItem(text = { Text("Export visible ZIP (TXT + JSON)") },
                                    enabled = filtered.isNotEmpty(), onClick = {
                                        actionMenu = false
                                        exportSnapshot = filtered.toList()
                                        zipLauncher.launch("Android-Logcat-" +
                                            System.currentTimeMillis() + ".zip")
                                    })
                                HorizontalDivider()
                                DropdownMenuItem(text = { Text("Save / delete diagnostic profile") },
                                    onClick = { actionMenu = false; profileDialog = true })
                                DropdownMenuItem(text = { Text("Reset filters") }, onClick = {
                                    actionMenu = false
                                    update(LogViewPolicy.reset())
                                })
                                DropdownMenuItem(text = { Text("Clear captured logs") },
                                    enabled = logs.isNotEmpty(), onClick = {
                                        actionMenu = false
                                        clearConfirmation = true
                                    })
                                HorizontalDivider()
                                DropdownMenuItem(text = { Text("Open Filters") }, onClick = {
                                    actionMenu = false
                                    selectLogcatTab(LogcatTab.FILTERS)
                                })
                                DropdownMenuItem(text = { Text("Storage & retention") }, onClick = {
                                    actionMenu = false
                                    selectLogcatTab(LogcatTab.STORAGE)
                                })
                            }
                        }
                    }
                    if (recentRequest != null) {
                        val previous = recentRequest!!
                        val time = SimpleDateFormat("HH:mm:ss", Locale.ROOT)
                            .format(Date(previous.atMillis))
                        Text("Last manual refresh: " + time +
                            " · " + filtered.size + " shown",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp))
                    }
                    Surface(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp),
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Row(Modifier.height(46.dp).padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Rounded.Search, null, modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            BasicTextField(value = filter.search,
                                onValueChange = { update(filter.copy(search = it)) },
                                modifier = Modifier.weight(1f),
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodyMedium.copy(
                                    color = MaterialTheme.colorScheme.onSurface),
                                decorationBox = { inner ->
                                    Box {
                                        if (filter.search.isBlank())
                                            Text("Search logs, tags or PID",
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        inner()
                                    }
                                })
                            if (filter.search.isNotBlank()) {
                                IconButton(onClick = { update(filter.copy(search = "")) },
                                    modifier = Modifier.size(36.dp)) {
                                    Icon(Icons.Rounded.Close, contentDescription = "Clear search",
                                        modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                    if (feedback.isNotBlank())
                        Text(feedback, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 12.dp))
                    SmartLogSummary(logs) { query -> update(LogViewPolicy.reset().copy(search = query)) }
                    HorizontalDivider()
                    if (filtered.isEmpty()) {
                Box(Modifier.fillMaxWidth().weight(1f).padding(24.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.FilterAltOff, null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(40.dp))
                        Text(if (logs.isEmpty()) "No captured Logcat entries yet"
                            else "No entries match these filters",
                            style = MaterialTheme.typography.titleSmall)
                        Text(if (logs.isEmpty()) "Tap Search once shell access is verified. Logs read through MCP stay out of this list."
                            else "Change the search or open Filters to refine results.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            } else {
                LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(bottom = 20.dp)) {
                    items(recentFirst, key = { it.id }) { event ->
                        LogcatEntryCard(event) { copy("Logcat entry", listOf(event)) }
                    }
                }
            }
                }
            }
            LogcatTab.FILTERS -> {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                    .padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Filter captured logs", modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium)
                        if (activeFilterCount > 0) {
                            Surface(shape = RoundedCornerShape(50),
                                color = MaterialTheme.colorScheme.secondaryContainer) {
                                Text(activeFilterCount.toString() + " active",
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                    style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    OutlinedCard(onClick = { showPicker = true }, modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp)) {
                        Row(Modifier.fillMaxWidth().padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            AppIcon(filter.packageName)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(currentApp?.label ?: if (filter.packageName.isBlank())
                                    "All applications" else filter.packageName,
                                    maxLines = 1, style = MaterialTheme.typography.bodyMedium)
                                Text("Filter by installed app", style = MaterialTheme.typography.labelSmall)
                            }
                            Icon(Icons.Rounded.ArrowDropDown, contentDescription = "Choose application")
                        }
                    }
                    Text("Log levels", style = MaterialTheme.typography.labelMedium)
                    Box {
                        OutlinedButton(onClick = { levelExpanded = true },
                            modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
                            Text("Level: " + LogViewPolicy.levelSummary(filter))
                            Icon(Icons.Rounded.ArrowDropDown, null)
                        }
                        LevelMultiSelectMenu(levelExpanded, filter, ::update) {
                            levelExpanded = false
                        }
                    }
                    Surface(shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text("Crashes / ANRs", modifier = Modifier.weight(1f))
                            Switch(checked = filter.crashesOnly,
                                onCheckedChange = { update(filter.copy(crashesOnly = it)) })
                        }
                    }
                    Text("Time window", style = MaterialTheme.typography.labelMedium)
                    Box {
                        OutlinedButton(onClick = { timeExpanded = true },
                            modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
                            Text(when (filter.windowMinutes) {
                                5 -> "Last 5 minutes"; 15 -> "Last 15 minutes"
                                60 -> "Last hour"; else -> "Any time today"
                            })
                            Icon(Icons.Rounded.ArrowDropDown, null)
                        }
                        DropdownMenu(expanded = timeExpanded,
                            onDismissRequest = { timeExpanded = false }) {
                            listOf(0 to "Any time today", 5 to "Last 5 minutes",
                                15 to "Last 15 minutes", 60 to "Last hour")
                                .forEach { (minutes, title) ->
                                    DropdownMenuItem(text = { Text(title) }, onClick = {
                                        update(filter.copy(windowMinutes = minutes))
                                        timeExpanded = false
                                    })
                                }
                        }
                    }
                    OutlinedTextField(value = filter.tag,
                        onValueChange = { update(filter.copy(tag = it.take(120))) },
                        label = { Text("Tag contains") },
                        leadingIcon = { Icon(Icons.Rounded.Label, contentDescription = null) },
                        shape = RoundedCornerShape(18.dp),
                        singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = filter.pid,
                        onValueChange = { update(filter.copy(pid = it.filter(Char::isDigit))) },
                        label = { Text("Process ID") },
                        leadingIcon = { Icon(Icons.Rounded.Numbers, contentDescription = null) },
                        shape = RoundedCornerShape(18.dp),
                        singleLine = true, modifier = Modifier.fillMaxWidth())
                    Button(onClick = { update(LogViewPolicy.reset()) },
                        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
                        Icon(Icons.Rounded.RestartAlt, null)
                        Spacer(Modifier.width(8.dp))
                        Text("Reset filters")
                    }
                    OutlinedButton(onClick = { selectLogcatTab(LogcatTab.LOGS) },
                        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) { Text("View logs") }
                }
            }
            LogcatTab.STORAGE -> {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                    .padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    IncidentArchiveCard(context)
                    Text("Today’s private Logcat cache", style = MaterialTheme.typography.titleMedium)
                    ElevatedCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
                        Column(Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp)) {
                            Text("Daily reset enabled", style = MaterialTheme.typography.titleSmall)
                            Text("Today only · " + logs.size + " / 2,000 buffered entries")
                            Text("Auto reset at local midnight (00:00)")
                            Text("Read cycles today: " + stats.scanCycles)
                            Text("Older cached logs are pruned while the service runs. " +
                                "No broad background Logcat collection or automatic device-wide clearing.",
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    OutlinedButton(onClick = {
                        copy("Filtered Android Logcat", filtered)
                    }, enabled = filtered.isNotEmpty(), modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp)) {
                        Icon(Icons.Rounded.ContentCopy, null)
                        Spacer(Modifier.width(6.dp))
                        Text("Copy visible logs")
                    }
                    Button(onClick = {
                        exportSnapshot = filtered.toList()
                        exportLauncher.launch("Android-Logcat-" +
                            System.currentTimeMillis().toString() + ".txt")
                    }, enabled = filtered.isNotEmpty(), modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp)) {
                        Icon(Icons.Rounded.SaveAlt, null)
                        Spacer(Modifier.width(6.dp))
                        Text("Export visible logs")
                    }
                    OutlinedButton(onClick = { clearConfirmation = true },
                        enabled = logs.isNotEmpty(), modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp)) {
                        Icon(Icons.Rounded.DeleteOutline, null)
                        Spacer(Modifier.width(6.dp))
                        Text("Clear captured logs")
                    }
                    HorizontalDivider()
                    OutlinedButton(onClick = { deviceClearConfirmation = true },
                        enabled = adbVerified && !deviceLogcatClearing,
                        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
                        Icon(Icons.Rounded.DeleteSweep, null)
                        Spacer(Modifier.width(6.dp))
                        Text("Clear device Logcat (all buffers)")
                    }
                    Text("Device Logcat clearing requires confirmation. It deletes Android " +
                        "system buffers, not MCP audit history. Daily reset never does this.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (deviceLogcatStatus.isNotBlank()) Text(deviceLogcatStatus)
                    if (feedback.isNotBlank()) Text(feedback)
                }
            }
            }
        }
    }
}

/** Multi-select priorities; tapping a level keeps the menu open. */
@Composable
private fun LevelMultiSelectMenu(expanded: Boolean, filter: LogViewFilter,
    onChange: (LogViewFilter) -> Unit, onDismiss: () -> Unit) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuItem(text = { Text("All levels") },
            leadingIcon = {
                Checkbox(checked = filter.selectedLevels.isEmpty(), onCheckedChange = null)
            },
            onClick = { onChange(filter.copy(selectedLevels = emptySet())) })
        HorizontalDivider()
        LogViewPolicy.levelOptions.forEach { (code, label) ->
            DropdownMenuItem(text = { Text(label) },
                leadingIcon = {
                    Checkbox(checked = code in filter.selectedLevels, onCheckedChange = null)
                },
                onClick = { onChange(LogViewPolicy.toggleLevel(filter, code)) })
        }
        HorizontalDivider()
        DropdownMenuItem(text = { Text("Done") }, onClick = onDismiss)
    }
}

@Composable
private fun LogcatEntryCard(event: LogEvent, onCopy: () -> Unit) {
    var expanded by remember(event.id) { mutableStateOf(false) }
    val severity = remember(event.level) { LogSeverity.title(event.level) }
    val tone = when (event.level) {
        "F" -> Color(0xFFFF6478)
        "E" -> Color(0xFFFF8B73)
        "W" -> Color(0xFFF6C45B)
        "I" -> Color(0xFF6FD8A4)
        "D" -> Color(0xFF80BEFF)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val timestamp = remember(event.epochMillis) {
        SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date(event.epochMillis))
    }
    val detailedTime = remember(event.epochMillis) {
        SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT).format(Date(event.epochMillis))
    }
    val safeTag = remember(event.tag) { SensitiveLogRedactor.redact(event.tag).take(120) }
    val safeMessage = remember(event.message) { SensitiveLogRedactor.redact(event.message) }
    val safeRaw = remember(event.raw) { SensitiveLogRedactor.redact(event.raw) }
    val collapsedMessage = remember(safeMessage) {
        safeMessage.replace('\n', ' ').replace('\r', ' ').trim()
    }
    // A single-line summary is always tap-to-expand, with a chevron on every row.
    Row(Modifier.fillMaxWidth()
        .clickable { expanded = !expanded }
        .heightIn(min = 34.dp)
        .padding(horizontal = 7.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Surface(shape = RoundedCornerShape(6.dp),
            color = tone.copy(alpha = 0.17f)) {
            Text(LogSeverity.code(event.level), color = tone,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp))
        }
        Text(timestamp, style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        Text(safeTag, style = MaterialTheme.typography.labelSmall,
            color = tone, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(0.30f))
        Text(collapsedMessage, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface, maxLines = 1,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(0.70f))
        Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
            contentDescription = if (expanded) "Collapse log details" else "Expand log details",
            modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (expanded) {
        Surface(modifier = Modifier.fillMaxWidth()
            .padding(start = 8.dp, end = 8.dp, bottom = 3.dp),
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
            border = BorderStroke(1.dp, tone.copy(alpha = 0.4f))) {
            Column(Modifier.padding(9.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(severity, color = tone, fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.labelLarge)
                    Spacer(Modifier.weight(1f))
                    Text(detailedTime, style = MaterialTheme.typography.labelMedium)
                    TextButton(onClick = onCopy) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy log entry",
                            modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Copy")
                    }
                }
                Text("Tag: " + safeTag, style = MaterialTheme.typography.labelMedium)
                Text("PID " + event.pid + "  ·  TID " + event.tid + "  ·  UID " + event.uid,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                HorizontalDivider()
                Text("Full message", style = MaterialTheme.typography.labelMedium)
                SelectionContainer {
                    Text(safeMessage, style = MaterialTheme.typography.bodySmall)
                }
                Text("Raw Logcat line · redacted", style = MaterialTheme.typography.labelMedium)
                SelectionContainer {
                    Text(safeRaw, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
    HorizontalDivider(thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.30f))
}


/** Local opt-in only. No remote tool can enable retention or background checks. */
@Composable
private fun IncidentArchiveCard(context: android.content.Context) {
    val app=context.applicationContext
    val scope=rememberCoroutineScope()
    var enabled by remember { mutableStateOf(dev.n2k02.mcplogger.core.IncidentArchiveDevice.enabled(app)) }
    var periodic by remember { mutableStateOf(dev.n2k02.mcplogger.core.IncidentArchiveDevice.periodic(app)) }
    var revision by remember { mutableStateOf(0) }
    var clear by remember { mutableStateOf(false) }
    val archiveStatus by produceState<org.json.JSONObject?>(initialValue=null,key1=revision,key2=enabled) {
        value=withContext(Dispatchers.IO){
            runCatching { dev.n2k02.mcplogger.core.IncidentArchiveDevice.status(app) }.getOrNull()
        }
    }
    ElevatedCard(Modifier.fillMaxWidth(),shape=RoundedCornerShape(20.dp)){
        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
            Text("Private incident reports",style=MaterialTheme.typography.titleSmall)
            Row(Modifier.fillMaxWidth().toggleable(value=enabled,role=Role.Switch,onValueChange={
                    dev.n2k02.mcplogger.core.IncidentArchiveDevice.setEnabled(app,it)
                    enabled=dev.n2k02.mcplogger.core.IncidentArchiveDevice.enabled(app)
                    periodic=dev.n2k02.mcplogger.core.IncidentArchiveDevice.periodic(app);revision++
                }).semantics{contentDescription="Save incident reports"},
                verticalAlignment=Alignment.CenterVertically){
                Text("Save structured crash and health evidence",Modifier.weight(1f))
                Switch(checked=enabled,onCheckedChange=null)
            }
            Text(if(enabled)"Incident capture enabled" else "Incident capture disabled",
                style=MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                Text("Local automatic checks (crashes + thermal)",Modifier.weight(1f))
                Switch(checked=periodic,enabled=enabled,modifier=Modifier.semantics{contentDescription="Periodic incident checks"},onCheckedChange={
                    dev.n2k02.mcplogger.core.IncidentArchiveDevice.setPeriodic(app,it);periodic=it;revision++
                })
            }
            val status=archiveStatus
            Text(status?.let{"${it.optInt("unreviewed_count")} unreviewed · ${it.optInt("count")} / ${it.optInt("capacity")} reports · ${it.optLong("capacity_drops")} drop attempts at capacity"}?:"Archive status unavailable",
                style=MaterialTheme.typography.bodySmall)
            status?.optLong("last_successful_local_scan_ms",0)?.takeIf{it>0}?.let{
                Text("Last successful crash check: "+java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it)),style=MaterialTheme.typography.bodySmall)
            }
            val rows=status?.optJSONArray("reports")
            if(rows!=null&&rows.length()>0) {
                Text("Saved report preview",style=MaterialTheme.typography.labelLarge)
                for(i in 0 until rows.length().coerceAtMost(5)){
                    val row=rows.optJSONObject(i)?:continue
                    Text(row.optString("kind").replace('_',' ')+" · "+row.optString("signature"),
                        style=MaterialTheme.typography.bodyMedium)
                    Text(if(row.isNull("package_name"))"App attribution unavailable" else row.optString("package_name"),style=MaterialTheme.typography.bodySmall)
                    row.optLong("delete_eligible_at_ms",0).takeIf{it>0}?.let{
                        Text("Pending deletion after "+java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it)),style=MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Text("Stored only on this phone, not raw logs. Automatic checks run locally even without internet while Logger is running: bounded crash/ANR checks at most every 15 minutes with a verified idle shell, plus Android severe thermal events. No wake lock or new connection. Sleep, stopped service or unavailable shell can leave gaps. New saved issues can show a private notification.",style=MaterialTheme.typography.bodySmall)
            Text("Authorized AI can read a whole report and acknowledge its review. The report stays available for 72 hours, then is eligible for cleanup on the next read or maintenance. Unread reports are retained; new reports are not saved when full.",style=MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                OutlinedButton(onClick={revision++}){Text("Refresh count")}
                OutlinedButton(onClick={clear=true}){Text("Delete archive")}
            }
        }
    }
    if(clear) AlertDialog(onDismissRequest={clear=false},title={Text("Delete all private incident reports?")},
        text={Text("This only deletes this app's saved incident reports, including unread reports. It never clears Android Logcat.")},
        confirmButton={TextButton(onClick={
            clear=false;scope.launch { withContext(Dispatchers.IO){runCatching{dev.n2k02.mcplogger.core.IncidentArchiveDevice.store(app).clearOwned()}};revision++ }
        }){Text("Delete reports")}},dismissButton={TextButton(onClick={clear=false}){Text("Cancel")}})
}
