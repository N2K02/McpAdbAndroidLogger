package dev.n2k02.mcplogger

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.n2k02.mcplogger.core.ExperimentalDeployments
import dev.n2k02.mcplogger.core.DeploymentPolicy
import dev.n2k02.mcplogger.core.ReleaseChannel
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

@Composable
internal fun DeploymentSettingsPage(modifier: Modifier = Modifier) {
    val c = LocalContext.current.applicationContext
    val activity by ExperimentalDeployments.current.collectAsState()
    val revision by ExperimentalDeployments.revision.collectAsState()
    var text by rememberSaveable { mutableStateOf(ExperimentalDeployments.config(c)) }
    var on by rememberSaveable { mutableStateOf(ExperimentalDeployments.enabled(c)) }
    var remote by rememberSaveable { mutableStateOf(ExperimentalDeployments.remote(c)) }
    var confirmation by rememberSaveable { mutableStateOf(false) }
    var notice by rememberSaveable { mutableStateOf("") }
    var onlyPackage by rememberSaveable { mutableStateOf<String?>(null) }
    var filterOpen by remember { mutableStateOf(false) }
    val history = remember(revision) { ExperimentalDeployments.history(c) }
    val approved = remember(revision) { ExperimentalDeployments.targets(c) }
    val active = remember(revision) { ExperimentalDeployments.enabled(c) }
    val valid = runCatching { DeploymentPolicy.targets(text).isNotEmpty() }.getOrDefault(false)
    LazyColumn(modifier.fillMaxSize(),contentPadding=PaddingValues(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        item {
            Card {
                Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                    Text("Deployment controls",style=MaterialTheme.typography.titleLarge)
                    Text(activity,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.primary)
                    Text(if(active) "Automatic checks enabled" else "Automatic checks disabled",style=MaterialTheme.typography.labelLarge)
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Automatic APK updates")
                            Text("Only approved apps, while unlocked and the logger is running.",style=MaterialTheme.typography.bodySmall)
                        }
                        Switch(on,{ on=it; if(!it) { remote=false; ExperimentalDeployments.configure(c,ExperimentalDeployments.config(c),false,false) } })
                    }
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Allow MCP deployment requests")
                            Text("Separate opt-in from log access.",style=MaterialTheme.typography.bodySmall)
                        }
                        Switch(remote,{remote=it;if(!it) ExperimentalDeployments.configure(c,ExperimentalDeployments.config(c),ExperimentalDeployments.enabled(c),false)},enabled=on)
                    }
                    OutlinedTextField(text,{text=it},Modifier.fillMaxWidth(),label={Text("Approved repository = package")},placeholder={Text("AIDX=com.aidx.app")},minLines=2,maxLines=6)
                    Text("One N2K02 repository per line. Existing signed apps only. Logger, LocalADB, Shizuku and NShield are excluded pending safe handoff support.",style=MaterialTheme.typography.bodySmall)
                    Button(onClick={confirmation=true},enabled=!on || valid,modifier=Modifier.fillMaxWidth()) { Text("Save deployment preferences") }
                    if(notice.isNotEmpty()) Text(notice,style=MaterialTheme.typography.bodySmall)
                }
            }
        }
        if(approved.isNotEmpty()) {
            item { Text("Approved apps",style=MaterialTheme.typography.titleMedium) }
            items(approved,key={it.packageName}) { t ->
                Card {
                    Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        Text(t.repository,style=MaterialTheme.typography.titleMedium)
                        Text(t.packageName,style=MaterialTheme.typography.bodySmall)
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            var open by remember { mutableStateOf(false) }
                            Box(Modifier.weight(1f)) {
                                OutlinedButton(onClick={open=true}) { Text(t.channel.label);Icon(Icons.Rounded.ExpandMore,null) }
                                DropdownMenu(open,{open=false}) {
                                    ReleaseChannel.entries.forEach { channel ->
                                        DropdownMenuItem(text={Text(channel.label)},onClick={open=false;ExperimentalDeployments.setChannel(c,t,channel)})
                                    }
                                }
                            }
                            TextButton(enabled=active && t.channel != ReleaseChannel.DISABLED,onClick={notice=ExperimentalDeployments.queue(c,t.packageName,false).optString("status")}) { Text("Check now") }
                        }
                        Text(when(t.channel) {
                            ReleaseChannel.EXPERIMENTAL -> "Verified experimental releases"
                            ReleaseChannel.STABLE -> "Verified stable releases; no downgrade"
                            ReleaseChannel.BETA -> "Verified beta releases"
                            ReleaseChannel.ALPHA -> "Verified alpha releases"
                            ReleaseChannel.DISABLED -> "Manual installation only"
                        },style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        item {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text("Installation history",Modifier.weight(1f),style=MaterialTheme.typography.titleLarge)
                Box {
                    OutlinedButton(onClick={filterOpen=true}) { Text(onlyPackage?.let { p -> approved.firstOrNull { it.packageName==p }?.repository ?: p } ?: "All apps") }
                    DropdownMenu(filterOpen,{filterOpen=false}) {
                        DropdownMenuItem(text={Text("All apps")},onClick={onlyPackage=null;filterOpen=false})
                        history.map{it.optString("package_name")}.distinct().forEach{p->DropdownMenuItem(text={Text(p)},onClick={onlyPackage=p;filterOpen=false})}
                    }
                }
            }
            Text("Latest 40 deployment attempts are stored privately on this phone.",style=MaterialTheme.typography.bodySmall)
        }
        val shown = history.filter { onlyPackage == null || it.optString("package_name") == onlyPackage }
        if(shown.isEmpty()) item { Text("No deployments yet",Modifier.padding(vertical=24.dp),color=MaterialTheme.colorScheme.onSurfaceVariant) }
        items(shown,key={it.optString("id")}) { entry -> DeploymentHistoryCard(entry) }
    }
    if(confirmation) AlertDialog(onDismissRequest={confirmation=false},title={Text("Save deployment preferences?")},
        text={Text("Approved apps may be stopped, replaced with a verified newer APK and relaunched automatically. App data is preserved; active work may be interrupted. Downloads require eligible Wi-Fi.")},
        confirmButton={TextButton(onClick={confirmation=false;notice=runCatching{ExperimentalDeployments.configure(c,text,on,remote); "Saved"}.getOrElse{"Invalid target list or settings"}}){Text("Save")}},
        dismissButton={TextButton(onClick={confirmation=false}){Text("Cancel")}})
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
