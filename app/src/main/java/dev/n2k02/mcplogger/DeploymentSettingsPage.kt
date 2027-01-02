package dev.n2k02.mcplogger

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.n2k02.mcplogger.core.ExperimentalDeployments
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

@Composable
internal fun DeploymentSettingsPage(modifier: Modifier = Modifier) {
    val c = LocalContext.current.applicationContext
    val activity by ExperimentalDeployments.current.collectAsState()
    val revision by ExperimentalDeployments.revision.collectAsState()
    val enabled = remember(revision) { ExperimentalDeployments.remote(c) }
    val history = remember(revision) { ExperimentalDeployments.history(c) }
    val activeId = remember(revision, activity) { ExperimentalDeployments.status(c, true).optJSONObject("active_request")?.optString("id") }
    var confirm by remember { mutableStateOf(false) }
    var deleteTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var notice by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    fun setConsent(on: Boolean) {
        notice = runCatching { ExperimentalDeployments.setGlobalConsent(c, on); "" }.getOrElse { "Unable to save permission" }
    }
    val shown = remember(history, query) {
        history.filter { query.isBlank() || it.optString("package_name").contains(query,true) ||
            it.optString("repository").contains(query,true) || it.optString("apk").contains(query,true) }
    }
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item {
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(Icons.Rounded.Download, null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f)) {
                            Text("Remote APK installation", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(if (enabled) activity else "Disabled", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(enabled, { if (it) confirm = true else setConsent(false) })
                    }
                    Text("Verified updates only · Stable, Experimental, Beta, Alpha", style = MaterialTheme.typography.labelSmall)
                    Text("Existing apps only. Package, signature, digest and newer version are verified. Protected services remain excluded.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item {
            Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Installation history", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text("${history.size} attempts · Latest 40 · On device", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = { deleteTarget = "*" }, enabled = !deleting) {
                    Icon(Icons.Rounded.DeleteSweep, "Clear all installation history and temporary APKs",
                        tint = MaterialTheme.colorScheme.error)
                }
            }
        }
        if (notice.isNotBlank() || deleting) item {
            Text(if (deleting) "Cleaning up…" else notice, Modifier.padding(horizontal = 4.dp),
                style = MaterialTheme.typography.bodySmall)
        }
        if (history.isNotEmpty()) item {
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                shape = MaterialTheme.shapes.large, placeholder = { Text("Search installations") },
                leadingIcon = { Icon(Icons.Rounded.Search, null) },
                trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Rounded.Close, "Clear search") } })
        }
        if (shown.isEmpty()) item {
            Text(if (history.isEmpty()) "No installations yet" else "No matching installations",
                Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
        }
        items(shown, key = { it.optString("id") }) { entry ->
            val id = entry.optString("id")
            DeploymentHistoryCard(entry, !deleting && id != activeId) { deleteTarget = id }
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text("Allow unattended MCP updates?") },
        text = { Text("Any connected MCP client with deployment access can request verified updates to eligible installed apps without another prompt. Active work may be interrupted. Turn off this switch to revoke permission.") },
        confirmButton = { TextButton(onClick = { confirm = false; setConsent(true) }) { Text("Allow") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } })
    deleteTarget?.let { target ->
        AlertDialog(onDismissRequest = { deleteTarget = null },
            title = { Text(if (target == "*") "Clear installation history?" else "Delete installation?") },
            text = { Text("Remove the selected history and unused private temporary APK files. Active and queued deployments and installed apps are kept.") },
            confirmButton = { TextButton(onClick = {
                deleteTarget = null
                deleting = true
                scope.launch {
                    try {
                        val result = withContext(Dispatchers.IO) { ExperimentalDeployments.deleteHistory(c, target.takeUnless { it == "*" }) }
                        notice = if (!result.cacheCleaned) "Temporary file cleanup failed. Retry."
                            else "${result.removed} removed" + if (result.retained > 0) " · ${result.retained} active kept" else ""
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { notice = "Could not clear installation history. Retry." }
                    finally { deleting = false }
                }
            }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("Cancel") } })
    }
}

@Composable
private fun DeploymentHistoryCard(entry: JSONObject, canDelete: Boolean, onDelete: () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val name = entry.optString("repository").substringAfter('/').ifBlank { entry.optString("package_name") }
    val status = entry.optString("status")
    val verified = entry.optLong("installed_at_ms") > 0
    val busy = status in setOf("downloading", "installing")
    val color = when {
        verified -> MaterialTheme.colorScheme.primary
        busy -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.error
    }
    val time = entry.optLong("installed_at_ms").takeIf { it > 0 } ?: entry.optLong("started_at_ms")
    val date = remember(time) { DateFormat.getDateTimeInstance(DateFormat.SHORT,DateFormat.SHORT).format(Date(time)) }
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).clickable(role = Role.Button, onClickLabel = if (expanded) "Hide details" else "Show details") { expanded = !expanded }
                    .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(shape = MaterialTheme.shapes.medium, color = color.copy(alpha = 0.12f), modifier = Modifier.size(36.dp)) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(if (verified) Icons.Rounded.CheckCircle else if (busy) Icons.Rounded.Schedule else Icons.Rounded.ErrorOutline,
                                null, tint = color, modifier = Modifier.size(20.dp))
                        }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                            maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
                        Text(status.replace('_',' '), style = MaterialTheme.typography.labelMedium, color = color)
                        Text("${entry.optString("channel","Experimental")} · $date", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, Modifier.size(20.dp))
                }
                IconButton(onClick = onDelete, enabled = canDelete) {
                    Icon(Icons.Rounded.DeleteOutline, "Delete $name installation", tint = if (canDelete) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (expanded) {
                HorizontalDivider(Modifier.padding(horizontal = 12.dp))
                SelectionContainer {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        DeploymentDetail("Package", entry.optString("package_name"))
                        DeploymentDetail("Versions", "${entry.optString("old_version")} → ${entry.optString("new_version",entry.optString("new_version_code"))}")
                        DeploymentDetail("Version codes", "${entry.optLong("old_version_code")} → ${entry.optLong("new_version_code")}")
                        DeploymentDetail("Date", DateFormat.getDateTimeInstance().format(Date(time)))
                        DeploymentDetail("APK", entry.optString("apk"))
                        DeploymentDetail("CI run", "${entry.optLong("run_number")} · ${entry.optString("built_commit")}")
                        if (entry.has("launch_result")) DeploymentDetail("Launch", entry.optString("launch_result").replace('_',' '))
                        if (entry.has("detail")) DeploymentDetail("Result", entry.optString("detail"))
                        HorizontalDivider()
                        Text("Release notes & verification", style = MaterialTheme.typography.labelLarge)
                        Text(entry.optString("release_notes"), style = MaterialTheme.typography.bodySmall)
                        DeploymentDetail("SHA-256", entry.optString("sha256"))
                        DeploymentDetail("Tag", entry.optString("tag"))
                        DeploymentDetail("APK size", "${entry.optLong("size_bytes")} bytes")
                        entry.optJSONObject("diagnostics")?.let { d ->
                            HorizontalDivider()
                            Text("Post-install diagnostics", style = MaterialTheme.typography.labelLarge)
                            for (field in listOf("runtime","cpu","crashes_anrs")) {
                                Text(field.replace('_',' '), style = MaterialTheme.typography.labelMedium)
                                Text(d.optJSONObject(field)?.toString(2).orEmpty().take(12000), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DeploymentDetail(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
        Text(label, Modifier.width(88.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value.ifBlank { "Unknown" }, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
    }
}
