package dev.n2k02.mcplogger

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import androidx.core.graphics.drawable.toBitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.n2k02.mcplogger.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

private data class DeployApp(val pkg: String, val name: String, val version: String, val eligible: Boolean, val installed: Boolean = true)

/** Exact package IDs checked against the app repositories, never inferred from a display label. */
private val knownRepositories = mapOf(
    "com.aidx.app" to "AIDX", "com.aayoutube.app" to "AAYoutube", "com.mradio.app" to "MRadio",
    "com.hfreebuds.app" to "HFreebuds", "com.vrec.app" to "VREC", "com.netspeed.app" to "NetSpeed",
    "dev.n2k02.chargewatt" to "ChargeWatt", "com.n2k02.pbar" to "PBar", "com.speedtester.app" to "SpeedTester",
    "com.pixelcast.app" to "PixelCast", "com.bcam.app" to "BCam", "com.movietogether.app" to "MovieTogether",
    "com.pcl.app" to "PCL"
)

@Suppress("DEPRECATION")
private fun installedApps(c: Context): List<DeployApp> {
    val pm = c.packageManager
    return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),0)
        .distinctBy { it.activityInfo.packageName }.mapNotNull { row ->
            runCatching {
                val pkg = row.activityInfo.packageName
                val info = row.activityInfo.applicationInfo
                DeployApp(pkg, info.loadLabel(pm).toString(), pm.getPackageInfo(pkg,0).versionName.orEmpty(),
                    DeploymentPolicy.allowedPackage(pkg) && info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0)
            }.getOrNull()
        }.filter { it.eligible || !DeploymentPolicy.allowedPackage(it.pkg) }.sortedBy { it.name.lowercase() }
}

@Composable
private fun DeploymentAppIcon(pkg: String) {
    val c = LocalContext.current.applicationContext
    val icon by produceState<ImageBitmap?>(null,pkg) {
        value = withContext(Dispatchers.IO) {
            runCatching { c.packageManager.getApplicationIcon(pkg).toBitmap(96,96).asImageBitmap() }.getOrNull()
        }
    }
    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest, modifier = Modifier.size(44.dp)) {
        Box(contentAlignment = Alignment.Center) {
            val bitmap = icon
            if (bitmap != null) Image(bitmap,null,Modifier.size(40.dp)) else Icon(Icons.Rounded.Apps,null,Modifier.size(24.dp))
        }
    }
}

@Composable
internal fun DeploymentSettingsPage(modifier: Modifier = Modifier) {
    val c = LocalContext.current.applicationContext
    val activity by ExperimentalDeployments.current.collectAsState()
    val revision by ExperimentalDeployments.revision.collectAsState()
    val active = remember(revision) { ExperimentalDeployments.enabled(c) }
    val remote = remember(revision) { ExperimentalDeployments.remote(c) }
    val approved = remember(revision) { ExperimentalDeployments.targets(c) }
    val history = remember(revision) { ExperimentalDeployments.history(c) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf("All apps") }
    var filterOpen by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var notice by rememberSaveable { mutableStateOf("") }
    var enableControl by remember { mutableStateOf<String?>(null) }
    var candidate by remember { mutableStateOf<DeployApp?>(null) }
    var repository by rememberSaveable { mutableStateOf("") }
    var channel by rememberSaveable { mutableStateOf(ReleaseChannel.EXPERIMENTAL) }
    var historyPackage by rememberSaveable { mutableStateOf<String?>(null) }
    var historyFilterOpen by remember { mutableStateOf(false) }
    val apps by produceState<List<DeployApp>?>(null,refresh) {
        value = withContext(Dispatchers.IO) { runCatching { installedApps(c) }.getOrDefault(emptyList()) }
    }
    val visible = (apps.orEmpty() + approved.filter { t -> apps.orEmpty().none { it.pkg == t.packageName } }
        .map { DeployApp(it.packageName,it.repository,"Not installed",false,false) }).distinctBy { it.pkg }
        .filter { app ->
            val isApproved = approved.any { it.packageName == app.pkg }
            (query.isBlank() || app.name.contains(query,true) || app.pkg.contains(query,true)) &&
                when(filter) {
                    "Approved" -> isApproved
                    "Not approved" -> !isApproved && app.eligible
                    "Unavailable" -> !app.eligible
                    else -> true
                }
        }.sortedWith(compareByDescending<DeployApp> { app -> approved.any { it.packageName == app.pkg } }.thenBy { it.name.lowercase() })
    fun changeControls(on: Boolean, allowRemote: Boolean) {
        notice = runCatching { ExperimentalDeployments.setControls(c,on,allowRemote); "" }.getOrElse { "Unable to save controls" }
    }
    fun edit(app: DeployApp, target: DeploymentTarget?) {
        repository = target?.let { DeploymentPolicy.fullRepository(it.repository) } ?: knownRepositories[app.pkg]?.let { "N2K02/$it" }.orEmpty()
        channel = target?.channel ?: ReleaseChannel.EXPERIMENTAL
        candidate = app
    }
    Column(modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = tab) {
            Tab(selected = tab == 0,onClick = { tab=0 },text = { Text("Apps") })
            Tab(selected = tab == 1,onClick = { tab=1 },text = { Text("History") })
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(),contentPadding=PaddingValues(12.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            if (tab == 0) {
                item {
                    Card {
                        Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                            Row(verticalAlignment=Alignment.CenterVertically) {
                                Icon(Icons.Rounded.Download,null,Modifier.size(24.dp))
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text("Deployment",style=MaterialTheme.typography.titleMedium)
                                    Text(activity,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.primary)
                                }
                                Text("${approved.count { it.channel != ReleaseChannel.DISABLED }} approved",style=MaterialTheme.typography.labelMedium)
                            }
                            HorizontalDivider()
                            Row(verticalAlignment=Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("MCP-triggered installs")
                                    Text("Install approved updates on request.",style=MaterialTheme.typography.bodySmall)
                                }
                                Switch(remote,{ if(it) enableControl="MCP" else changeControls(active,false) })
                            }
                            Row(verticalAlignment=Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Automatic build checks")
                                    Text("Find and install newer green releases.",style=MaterialTheme.typography.bodySmall)
                                }
                                Switch(active,{ if(it) enableControl="Automatic" else changeControls(false,remote) })
                            }
                            if(notice.isNotBlank()) Text(notice,style=MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                item {
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        Text("Installed apps",Modifier.weight(1f),style=MaterialTheme.typography.titleLarge)
                        IconButton(onClick={refresh++}) { Icon(Icons.Rounded.Refresh,"Refresh apps") }
                    }
                    OutlinedTextField(query,{query=it},Modifier.fillMaxWidth(),singleLine=true,
                        shape=RoundedCornerShape(18.dp),placeholder={Text("Search name or package")},
                        leadingIcon={Icon(Icons.Rounded.Search,null)},
                        trailingIcon=if(query.isNotBlank()) ({ IconButton(onClick={query=""}) { Icon(Icons.Rounded.Close,"Clear search") } }) else null)
                    Row(Modifier.padding(top=8.dp),verticalAlignment=Alignment.CenterVertically) {
                        Box {
                            OutlinedButton(onClick={filterOpen=true}) { Text(filter); Icon(Icons.Rounded.ExpandMore,null) }
                            DropdownMenu(filterOpen,{filterOpen=false}) {
                                listOf("All apps","Approved","Not approved","Unavailable").forEach { label ->
                                    DropdownMenuItem(text={Text(label)},onClick={filter=label;filterOpen=false})
                                }
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        Text("${visible.size} apps",style=MaterialTheme.typography.labelMedium)
                    }
                }
                if(apps==null) item { CircularProgressIndicator(Modifier.padding(16.dp).size(24.dp)) }
                else if(visible.isEmpty()) item { Text("No matching apps",Modifier.padding(16.dp)) }
                items(visible,key={it.pkg}) { app ->
                    val target=approved.firstOrNull { it.packageName == app.pkg }
                    Card {
                        Column(Modifier.fillMaxWidth().padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                                DeploymentAppIcon(app.pkg)
                                Column(Modifier.weight(1f)) {
                                    Text(app.name,style=MaterialTheme.typography.titleMedium,maxLines=2,overflow=TextOverflow.Ellipsis)
                                    Text(app.pkg,style=MaterialTheme.typography.bodySmall,maxLines=1,overflow=TextOverflow.Ellipsis)
                                    Text(app.version.ifBlank{"Version unavailable"},style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Switch(target!=null, { on ->
                                    if(on) edit(app,target)
                                    else if(target!=null) notice=runCatching { ExperimentalDeployments.setApproval(c,target,false); "" }.getOrElse{"Could not revoke approval"}
                                },enabled=app.eligible || target!=null)
                            }
                            if(target!=null) {
                                Row(verticalAlignment=Alignment.CenterVertically) {
                                    Box(Modifier.weight(1f)) {
                                        var open by remember { mutableStateOf(false) }
                                        OutlinedButton(onClick={open=true},enabled=app.eligible) { Text(target.channel.label); Icon(Icons.Rounded.ExpandMore,null) }
                                        DropdownMenu(open,{open=false}) {
                                            ReleaseChannel.entries.forEach { choice -> DropdownMenuItem(text={Text(choice.label)},onClick={
                                                open=false
                                                notice=runCatching { ExperimentalDeployments.setChannel(c,target,choice); "" }.getOrElse{"Could not change channel"}
                                            }) }
                                        }
                                    }
                                    TextButton(onClick={edit(app,target)},enabled=app.eligible) { Text("Source") }
                                    TextButton(enabled=app.eligible && target.channel!=ReleaseChannel.DISABLED && (active || remote),
                                        onClick={notice=ExperimentalDeployments.queue(c,app.pkg,remoteRequest=remote).optString("status")}) { Text("Check") }
                                }
                                Text(DeploymentPolicy.fullRepository(target.repository),style=MaterialTheme.typography.bodySmall)
                                Text(ExperimentalDeployments.lastCheck(c,app.pkg),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                            } else if(!app.eligible) Text("Protected service or unavailable · manual only",style=MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            } else {
                item {
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        Text("Installation history",Modifier.weight(1f),style=MaterialTheme.typography.titleLarge)
                        Box {
                            OutlinedButton(onClick={historyFilterOpen=true}) { Text(if(historyPackage==null) "All apps" else "Filter") }
                            DropdownMenu(historyFilterOpen,{historyFilterOpen=false}) {
                                DropdownMenuItem(text={Text("All apps")},onClick={historyPackage=null;historyFilterOpen=false})
                                history.map{it.optString("package_name")}.distinct().forEach{p->DropdownMenuItem(text={Text(p)},onClick={historyPackage=p;historyFilterOpen=false})}
                            }
                        }
                    }
                    Text("Latest 40 attempts stored privately on this phone.",style=MaterialTheme.typography.bodySmall)
                }
                val shown=history.filter{historyPackage==null || it.optString("package_name")==historyPackage}
                if(shown.isEmpty()) item { Text("No deployments yet",Modifier.padding(20.dp)) }
                items(shown,key={it.optString("id")}) { DeploymentHistoryCard(it) }
            }
        }
    }
    enableControl?.let { setting ->
        AlertDialog(onDismissRequest={enableControl=null},title={Text("Enable ${setting.lowercase()} updates?")},
            text={Text("Approved apps may be stopped, replaced with a verified newer APK and relaunched without another prompt. Active work may be interrupted.")},
            confirmButton={TextButton(onClick={enableControl=null;changeControls(if(setting=="Automatic") true else active,if(setting=="MCP") true else remote)}){Text("Enable")}},
            dismissButton={TextButton(onClick={enableControl=null}){Text("Cancel")}})
    }
    candidate?.let { app ->
        val parsed=DeploymentPolicy.repository(repository)
        AlertDialog(onDismissRequest={candidate=null},title={Text("Approve ${app.name}")},text={
            Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Text("Choose the trusted public GitHub release source and channel. Future installs will not ask again.")
                OutlinedTextField(repository,{repository=it},singleLine=true,label={Text("GitHub repository")},placeholder={Text("owner/project")})
                Box {
                    var open by remember { mutableStateOf(false) }
                    OutlinedButton(onClick={open=true}) { Text(channel.label);Icon(Icons.Rounded.ExpandMore,null) }
                    DropdownMenu(open,{open=false}) { ReleaseChannel.entries.forEach { choice -> DropdownMenuItem(text={Text(choice.label)},onClick={channel=choice;open=false}) } }
                }
                Text("Only matching signatures, newer versions and verified green releases are installed.",style=MaterialTheme.typography.bodySmall)
            }
        },confirmButton={TextButton(enabled=parsed!=null && app.eligible,onClick={
            val repo=parsed ?: return@TextButton
            notice=runCatching{ExperimentalDeployments.setApproval(c,DeploymentTarget(repo,app.pkg,channel),true); ""}.getOrElse{"Could not approve app"}
            candidate=null
        }){Text("Approve")}},dismissButton={TextButton(onClick={candidate=null}){Text("Cancel")}})
    }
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
