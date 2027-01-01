package dev.n2k02.mcplogger

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.n2k02.mcplogger.core.ExperimentalDeployments
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

@Composable
internal fun DeploymentSettingsPage(modifier: Modifier = Modifier) {
    val c=LocalContext.current.applicationContext
    val activity by ExperimentalDeployments.current.collectAsState()
    val revision by ExperimentalDeployments.revision.collectAsState()
    val enabled=remember(revision) { ExperimentalDeployments.remote(c) }
    val history=remember(revision) { ExperimentalDeployments.history(c) }
    var confirm by remember { mutableStateOf(false) }
    var notice by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    fun setConsent(on: Boolean) {
        notice=runCatching { ExperimentalDeployments.setGlobalConsent(c,on); "" }.getOrElse { "Unable to save permission" }
    }
    LazyColumn(modifier.fillMaxSize(),contentPadding=PaddingValues(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        item {
            Card {
                Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                        Icon(Icons.Rounded.Download,null,Modifier.size(26.dp))
                        Column(Modifier.weight(1f)) {
                            Text("MCP APK installation",style=MaterialTheme.typography.titleLarge)
                            Text(if(enabled) activity else "Disabled",style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.primary)
                        }
                        Switch(enabled,{ if(it) confirm=true else setConsent(false) })
                    }
                    Text("MCP can submit an APK release link and install the verified update automatically. No per-app approval or channel selection.",style=MaterialTheme.typography.bodyMedium)
                    Text("Stable · Experimental · Beta · Alpha",style=MaterialTheme.typography.labelMedium)
                    Text("Existing apps only. Package, signature, digest and newer version are verified. Protected services remain excluded.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    if(notice.isNotBlank()) Text(notice,color=MaterialTheme.colorScheme.error)
                }
            }
        }
        item {
            Text("Installation history",style=MaterialTheme.typography.titleLarge)
            Text("Latest 40 attempts · Stored on this phone",style=MaterialTheme.typography.bodySmall)
            if(history.isNotEmpty()) OutlinedTextField(query,{query=it},Modifier.fillMaxWidth(),singleLine=true,
                placeholder={Text("Search installations")},leadingIcon={Icon(Icons.Rounded.Search,null)})
        }
        val shown=history.filter { query.isBlank() || it.optString("package_name").contains(query,true) ||
            it.optString("repository").contains(query,true) || it.optString("apk").contains(query,true) }
        if(shown.isEmpty()) item { Text(if(history.isEmpty()) "No installations yet" else "No matching installations",Modifier.padding(20.dp)) }
        items(shown,key={it.optString("id")}) { DeploymentHistoryCard(it) }
    }
    if(confirm) AlertDialog(onDismissRequest={confirm=false},title={Text("Allow unattended MCP updates?")},
        text={Text("Any connected MCP client with deployment access can request verified updates to eligible installed apps without another prompt. Active work may be interrupted. Turn off this switch to revoke permission.")},
        confirmButton={TextButton(onClick={confirm=false;setConsent(true)}){Text("Allow")}},
        dismissButton={TextButton(onClick={confirm=false}){Text("Cancel")}})
}

@Composable
private fun DeploymentHistoryCard(entry: JSONObject) {
    var release by rememberSaveable { mutableStateOf(false) }
    var diagnostics by rememberSaveable { mutableStateOf(false) }
    Card {
        Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text(entry.optString("repository").substringAfter('/'),style=MaterialTheme.typography.titleLarge)
            Text(entry.optString("status").replace('_',' '),style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary)
            Text("${entry.optString("old_version")} → ${entry.optString("new_version",entry.optString("new_version_code"))}",style=MaterialTheme.typography.titleMedium)
            Text("Version codes: ${entry.optLong("old_version_code")} → ${entry.optLong("new_version_code")}",style=MaterialTheme.typography.bodySmall)
            val installed=entry.optLong("installed_at_ms")
            val time=if(installed>0) installed else entry.optLong("started_at_ms")
            Text((if(installed>0) "Installed: " else "Attempted: ")+DateFormat.getDateTimeInstance().format(Date(time)),style=MaterialTheme.typography.bodySmall)
            Text(entry.optString("apk"),style=MaterialTheme.typography.bodySmall)
            Text("${entry.optString("channel","Experimental")} · CI run #${entry.optLong("run_number")} · ${entry.optString("built_commit")}",style=MaterialTheme.typography.bodySmall)
            if(entry.has("launch_result"))Text("Launch: ${entry.optString("launch_result").replace('_',' ')}",style=MaterialTheme.typography.bodySmall)
            HorizontalDivider()
            TextButton(onClick={release=!release},modifier=Modifier.fillMaxWidth()) {
                Text("Release notes & verification",Modifier.weight(1f));Icon(if(release) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,null)
            }
            if(release) {
                Text(entry.optString("release_notes"),style=MaterialTheme.typography.bodySmall)
                Text("SHA-256: ${entry.optString("sha256")}",style=MaterialTheme.typography.bodySmall)
                Text("Tag: ${entry.optString("tag")}",style=MaterialTheme.typography.bodySmall)
                Text("APK size: ${entry.optLong("size_bytes")} bytes",style=MaterialTheme.typography.bodySmall)
            }
            if(entry.has("diagnostics")) {
                TextButton(onClick={diagnostics=!diagnostics},modifier=Modifier.fillMaxWidth()) {
                    Text("Post-install diagnostics",Modifier.weight(1f));Icon(if(diagnostics) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,null)
                }
                if(diagnostics) {
                    val d=entry.optJSONObject("diagnostics")
                    for(name in listOf("runtime","cpu","crashes_anrs")) {
                        Text(name.replace('_',' '),style=MaterialTheme.typography.titleSmall)
                        Text(d?.optJSONObject(name)?.toString(2).orEmpty().take(12000),style=MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if(entry.has("detail"))Text(entry.optString("detail"),style=MaterialTheme.typography.bodySmall)
        }
    }
}
