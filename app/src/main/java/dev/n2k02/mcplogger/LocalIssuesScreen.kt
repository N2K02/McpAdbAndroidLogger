package dev.n2k02.mcplogger

import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.n2k02.theme.N2K02DashboardMetricGrid
import dev.n2k02.theme.N2K02DashboardMetricItem
import dev.n2k02.theme.N2K02DashboardTone
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.n2k02.mcplogger.core.IncidentArchive
import dev.n2k02.mcplogger.core.IncidentPresentation
import dev.n2k02.mcplogger.core.IncidentArchiveDevice
import dev.n2k02.mcplogger.core.MonitorState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

private enum class IssueFilter(val title:String) { ALL("All"), UNREAD("Unread"), READ("AI read"), PENDING("Reviewed") }

private fun JSONObject.issueFilter():IssueFilter = when {
    optString("status")=="pending_deletion" -> IssueFilter.PENDING
    !isNull("read_at_ms") -> IssueFilter.READ
    else -> IssueFilter.UNREAD
}

private fun JSONObject.issueTitle():String = when(optString("kind")) {
    "java_crash" -> "App crash"
    "native_crash" -> "Native crash"
    "anr" -> "App not responding"
    else -> when(optString("signature")){
        "device_battery_drain" -> "Screen-off battery drain"
        "device_cpu_activity" -> "Screen-off CPU activity"
        "device_memory_pressure" -> "Persistent low memory"
        "device_partial_wakelock" -> "Extended partial wakelock"
        else -> if(optString("source")=="opt_in_local_thermal") "Thermal warning" else "Health snapshot"
    }
}

private fun timeLabel(value:Long):String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM,DateFormat.SHORT).format(Date(value))

private fun deletionLabel(due:Long,now:Long):String {
    if(due<=now)return "Ready for cleanup"
    val hours=(due-now-1)/3_600_000+1
    return if(hours>=24) "Cleanup in ${hours/24}d ${hours%24}h" else "Cleanup in $hours h"
}

private data class IssueOverview(val value:JSONObject?=null,val failed:Boolean=false)
private data class DeleteTarget(val id:String,val title:String,val eventAt:Long)

@Composable
private fun rememberIssueOverview(archive:IncidentArchive,refresh:Int=0):IssueOverview {
    val revision by archive.updates.collectAsStateWithLifecycle()
    val overview by produceState(IssueOverview(),archive,revision,refresh) {
        value=withContext(Dispatchers.IO) {
            runCatching { IssueOverview(archive.localOverview()) }.getOrElse { IssueOverview(failed=true) }
        }
    }
    return overview
}

@Composable
internal fun LocalIssuesHomeCard(onClick:()->Unit) {
    val app=LocalContext.current.applicationContext
    val archive=remember(app){IncidentArchiveDevice.store(app)}
    val preferences by IncidentArchiveDevice.changes.collectAsStateWithLifecycle()
    val overview=rememberIssueOverview(archive).value
    val automatic=remember(preferences){IncidentArchiveDevice.periodic(app)}
    val count=overview?.optInt("unread_count")
    OutlinedCard(onClick=onClick,modifier=Modifier.fillMaxWidth().heightIn(min=48.dp),
        shape=RoundedCornerShape(24.dp),
        colors=CardDefaults.outlinedCardColors(containerColor=MaterialTheme.colorScheme.surfaceContainerLow)) {
        Row(Modifier.padding(16.dp),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            Surface(shape=RoundedCornerShape(16.dp),color=MaterialTheme.colorScheme.secondaryContainer) {
                Icon(Icons.Rounded.ReportProblem,null,Modifier.padding(12.dp).size(24.dp),
                    tint=MaterialTheme.colorScheme.onSecondaryContainer)
            }
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(3.dp)) {
                Text("Local issues",style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
                Text(if(count==null)"Archive status unavailable" else "$count unread · ${overview?.optInt("pending_deletion_count") ?: 0} pending deletion",
                    style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                Text(if(automatic)"Automatic local checks enabled" else "Automatic local checks off",
                    style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if(count!=null&&count>0) Badge { Text(count.toString()) }
            Icon(Icons.Rounded.ChevronRight,null)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LocalIssuesScreen(modifier:Modifier=Modifier) {
    val app=LocalContext.current.applicationContext
    val archive=remember(app){IncidentArchiveDevice.store(app)}
    val preferences by IncidentArchiveDevice.changes.collectAsStateWithLifecycle()
    val revision by archive.updates.collectAsStateWithLifecycle()
    val scanRevision by IncidentArchiveDevice.scanUpdates.collectAsStateWithLifecycle()
    val serviceActive by MonitorState.foregroundServiceActive.collectAsStateWithLifecycle()
    var refresh by rememberSaveable { mutableIntStateOf(0) }
    var controlsExpanded by rememberSaveable { mutableStateOf(false) }
    var filter by rememberSaveable { mutableStateOf(IssueFilter.ALL) }
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    val scope=rememberCoroutineScope()
    // Confirmation is tied to exactly one local ID and intentionally discarded
    // if the activity is recreated before the owner confirms.
    var deleteTarget by remember { mutableStateOf<DeleteTarget?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var deleteFailure by remember { mutableStateOf(false) }
    val result=rememberIssueOverview(archive,refresh)
    val overview=result.value
    val automatic=remember(preferences){IncidentArchiveDevice.periodic(app)}
    val enabled=remember(preferences){IncidentArchiveDevice.enabled(app)}
    val lastScan=remember(scanRevision,refresh,preferences){IncidentArchiveDevice.lastScan(app) as? Long}
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    // Only refresh the displayed countdown while this page is visible. No shell or network.
    val now by produceState(System.currentTimeMillis(),lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while(true){value=System.currentTimeMillis();delay(60_000)}
        }
    }
    val reports=remember(overview,filter){
        val array=overview?.optJSONArray("reports")
        (0 until (array?.length()?:0)).mapNotNull{array?.optJSONObject(it)}
            .filter{filter==IssueFilter.ALL||it.issueFilter()==filter}
    }
    deleteTarget?.let { target ->
        val id=target.id
        AlertDialog(
            onDismissRequest={deleteTarget=null},
            title={Text("Delete saved report?")},
            text={Text(target.title+" · "+timeLabel(target.eventAt)+"\n\nPermanently remove only this saved incident report from this phone. This cannot be undone. Android Logcat and other saved reports will not be deleted. You can still review other reports normally.")},
            confirmButton={
                TextButton(onClick={
                    if(!deleting){
                        deleteTarget=null
                        deleting=true
                        scope.launch {
                            try {
                                when(withContext(Dispatchers.IO){archive.localDelete(id)}) {
                                    IncidentArchive.LocalDeleteResult.DELETED -> {
                                        if(expanded==id)expanded=null
                                        Toast.makeText(app,"Report deleted",Toast.LENGTH_SHORT).show()
                                    }
                                    IncidentArchive.LocalDeleteResult.NOT_FOUND -> {
                                        if(expanded==id)expanded=null
                                        Toast.makeText(app,"This report is no longer saved",Toast.LENGTH_SHORT).show()
                                    }
                                }
                            } catch (cancelled:CancellationException) {
                                throw cancelled
                            } catch (_:Exception) {
                                // Failure may be before or after the disk write;
                                // show the refreshed archive, not a false success.
                                deleteFailure=true
                            } finally {
                                deleting=false
                                refresh++
                            }
                        }
                    }
                }, enabled=!deleting) {
                    Text("Delete permanently",color=MaterialTheme.colorScheme.error)
                }
            },
            dismissButton={TextButton(onClick={deleteTarget=null}){Text("Cancel")}},
        )
    }
    if(deleteFailure)AlertDialog(
        onDismissRequest={deleteFailure=false},
        title={Text("Delete not confirmed")},
        text={Text("Could not confirm the saved report was deleted. Check the refreshed list and try again if it is still present.")},
        confirmButton={TextButton(onClick={deleteFailure=false;refresh++}){Text("OK")}},
    )
    LazyColumn(modifier.fillMaxSize(),contentPadding=PaddingValues(16.dp),
        verticalArrangement=Arrangement.spacedBy(12.dp)) {
        item(key="overview") {
            OutlinedCard(shape=RoundedCornerShape(24.dp),modifier=Modifier.fillMaxWidth(),
                colors=CardDefaults.outlinedCardColors(containerColor=MaterialTheme.colorScheme.surfaceContainerLow)) {
                Column(Modifier.padding(18.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Saved issues",style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.SemiBold)
                            Text(if(automatic&&serviceActive)"Monitoring on"
                                else if(automatic)"Monitoring paused"
                                else if(enabled)"Manual checks only" else "Monitoring off",
                                style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(onClick={refresh++}){Icon(Icons.Rounded.Refresh,"Refresh local issues")}
                    }
                    N2K02DashboardMetricGrid(
                        items=listOf(
                            N2K02DashboardMetricItem("Unread", overview?.optInt("unread_count")?.toString() ?: "—",
                                tone=if ((overview?.optInt("unread_count") ?: 0)>0) N2K02DashboardTone.WARN else N2K02DashboardTone.NEUTRAL),
                            N2K02DashboardMetricItem("AI read", overview?.optInt("awaiting_review_count")?.toString() ?: "—",
                                tone=N2K02DashboardTone.NEUTRAL),
                            N2K02DashboardMetricItem("Pending", overview?.optInt("pending_deletion_count")?.toString() ?: "—",
                                tone=N2K02DashboardTone.NEUTRAL),
                        ),
                        preferredColumns=3, compact=true,
                    )
                    if(overview!=null){
                        val used=overview.optInt("count")
                        val cap=overview.optInt("capacity").coerceAtLeast(1)
                        LinearProgressIndicator(progress={ (used.toFloat()/cap).coerceIn(0f,1f) },modifier=Modifier.fillMaxWidth())
                        Text("$used / $cap saved reports",style=MaterialTheme.typography.labelMedium)
                        if(overview.optLong("capacity_drops")>0)Text("Archive full previously · ${overview.optLong("capacity_drops")} dropped attempts",
                            color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
                    }
                    Text(lastScan?.let{"Last crash check: "+timeLabel(it)}?:"No successful automatic crash check recorded",
                        style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick={controlsExpanded=!controlsExpanded},
                        modifier=Modifier.align(Alignment.End)){
                        Icon(Icons.Rounded.Settings,null,Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Monitoring settings")
                        Icon(if(controlsExpanded)Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,null)
                    }
                    AnimatedVisibility(controlsExpanded){
                        Column(verticalArrangement=Arrangement.spacedBy(12.dp)){
                            HorizontalDivider()
                            Row(verticalAlignment=Alignment.CenterVertically){
                                Column(Modifier.weight(1f)){
                                    Text("Save private incident reports",style=MaterialTheme.typography.bodyMedium)
                                    Text("Keep reports on this phone",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Switch(checked=enabled,onCheckedChange={IncidentArchiveDevice.setEnabled(app,it)})
                            }
                            Row(verticalAlignment=Alignment.CenterVertically){
                                Column(Modifier.weight(1f)){
                                    Text("Automatic local checks",style=MaterialTheme.typography.bodyMedium)
                                    Text("Check for crashes, freezes and device issues",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Switch(checked=automatic,enabled=enabled,onCheckedChange={IncidentArchiveDevice.setPeriodic(app,it)})
                            }
                        }
                    }
                }
            }
        }
        item(key="filters") {
            FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(4.dp)){
                IssueFilter.entries.forEach{f->
                    FilterChip(selected=filter==f,onClick={filter=f;expanded=null},label={Text(f.title)})
                }
            }
        }
        if(overview==null) item(key="loading") {
            if(result.failed) Text("Cannot read the local archive. Existing reports have not been cleared.",color=MaterialTheme.colorScheme.error)
            else LinearProgressIndicator(Modifier.fillMaxWidth())
        } else if(reports.isEmpty()) item(key="empty") {
            OutlinedCard(modifier=Modifier.fillMaxWidth(),shape=RoundedCornerShape(24.dp),
                colors=CardDefaults.outlinedCardColors(containerColor=MaterialTheme.colorScheme.surfaceContainerLow)) {
                Column(Modifier.fillMaxWidth().padding(28.dp),horizontalAlignment=Alignment.CenterHorizontally,
                    verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Rounded.Inbox,null,Modifier.size(40.dp),tint=MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(if(filter==IssueFilter.ALL)"No saved issues" else "No matching issues",style=MaterialTheme.typography.titleMedium)
                    Text("No issues have been recorded.",
                        style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        items(reports,key={it.getString("id")}){row->
            val id=row.getString("id")
            IssueCard(row,archive,revision,expanded==id,now,
                onToggle={expanded=if(expanded==id)null else id},
                onDelete={if(!deleting)deleteTarget=DeleteTarget(id,row.issueTitle(),row.optLong("event_at_ms"))},deleteEnabled=!deleting)
        }
        item(key="privacy"){
            Text("Private on-device reports. Only a successfully delivered, authenticated review can start the 72-hour grace period.",
                style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun IssueCard(row:JSONObject,archive:IncidentArchive,revision:Long,expanded:Boolean,now:Long,
    onToggle:()->Unit,onDelete:()->Unit,deleteEnabled:Boolean){
    val context=LocalContext.current
    val status=row.issueFilter()
    var technical by rememberSaveable(row.getString("id")) { mutableStateOf(false) }
    val pkg=row.optString("package_name").takeUnless { it.isBlank() || it=="null" }
    val appName=remember(pkg) { pkg?.let { name -> runCatching {
        val info=context.packageManager.getApplicationInfo(name,0)
        context.packageManager.getApplicationLabel(info).toString()
    }.getOrDefault(name) } }
    val colors=MaterialTheme.colorScheme
    val container=when(status){
        IssueFilter.UNREAD -> colors.errorContainer
        IssueFilter.READ -> colors.secondaryContainer
        else -> colors.tertiaryContainer
    }
    val onContainer=when(status){
        IssueFilter.UNREAD -> colors.onErrorContainer
        IssueFilter.READ -> colors.onSecondaryContainer
        else -> colors.onTertiaryContainer
    }
    OutlinedCard(onClick=onToggle,modifier=Modifier.fillMaxWidth().heightIn(min=48.dp),shape=RoundedCornerShape(24.dp),
        colors=CardDefaults.outlinedCardColors(containerColor=MaterialTheme.colorScheme.surfaceContainerLow)){
        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){
                Surface(shape=RoundedCornerShape(14.dp),color=container){
                    Icon(when(status){
                        IssueFilter.UNREAD->Icons.Rounded.ReportProblem
                        IssueFilter.READ->Icons.Rounded.Visibility
                        else->Icons.Rounded.Schedule
                    },null,Modifier.padding(10.dp).size(22.dp),tint=onContainer)
                }
                Column(Modifier.weight(1f)){
                    Text(row.issueTitle(),style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
                    Text(if(row.optString("source")=="opt_in_local_thermal")"Device thermal event" else if(row.optString("source")=="opt_in_local_health")"Device-level observation" else appName ?: "App not identified",
                        style=MaterialTheme.typography.bodySmall,maxLines=2,overflow=TextOverflow.Ellipsis,
                        color=colors.onSurfaceVariant)
                }
                Icon(if(expanded)Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    if(expanded)"Hide details" else "Show details")
            }
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
                Surface(shape=RoundedCornerShape(50),color=container){
                    Text(when(status){IssueFilter.UNREAD->"Unread";IssueFilter.READ->"AI read";else->"Reviewed by AI"},
                        Modifier.padding(horizontal=10.dp,vertical=5.dp),color=onContainer,
                        style=MaterialTheme.typography.labelSmall)
                }
                Text(timeLabel(row.optLong("event_at_ms")),modifier=Modifier.weight(1f),
                    style=MaterialTheme.typography.bodySmall,color=colors.onSurfaceVariant)
            }
            if(status==IssueFilter.PENDING)Text(deletionLabel(row.optLong("delete_eligible_at_ms"),now),
                style=MaterialTheme.typography.labelMedium,color=colors.onSurfaceVariant)
            AnimatedVisibility(expanded){
                val detail by produceState<JSONObject?>(null,row.getString("id"),revision){
                    value=withContext(Dispatchers.IO){runCatching{archive.localDetail(row.getString("id"))}.getOrNull()}
                }
                Column(verticalArrangement=Arrangement.spacedBy(6.dp)){
                    HorizontalDivider()
                    val evidence=detail?.optJSONObject("evidence")
                    Text(IncidentPresentation.summary(row.optString("kind"),row.optString("signature")),
                        style=MaterialTheme.typography.bodyMedium)
                    if(evidence!=null){
                        Text(IncidentPresentation.evidenceLabel(evidence),
                            style=MaterialTheme.typography.bodySmall,color=colors.onSurfaceVariant)
                    }else Text("Saved details not available yet",style=MaterialTheme.typography.bodySmall)
                    if(evidence!=null&&status!=IssueFilter.PENDING){
                        Button(modifier=Modifier.fillMaxWidth(),onClick={
                            val manager=context.getSystemService(ClipboardManager::class.java)
                            if(manager!=null){
                                val request="Investigate my saved McpAdbAndroidLogger incident "+row.getString("id")+
                                    ". Select the correct online phone, read the complete authenticated incident report, "+
                                    "identify the likely cause and recommend or implement the fix. Acknowledge only after successful review. "+
                                    "Do not continuously poll the device."
                                val clip=ClipData.newPlainText("AI investigation request",request)
                                clip.description.extras=PersistableBundle().apply{
                                    putBoolean("android.content.extra.IS_SENSITIVE",true)
                                }
                                manager.setPrimaryClip(clip)
                                Toast.makeText(context,"Investigation request copied",Toast.LENGTH_SHORT).show()
                            }
                        }){
                            Icon(Icons.Rounded.ContentCopy,null,Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Copy AI investigation request")
                        }
                        Text("Paste into ChatGPT to investigate.",style=MaterialTheme.typography.bodySmall,
                            color=colors.onSurfaceVariant)
                    }
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,
                        verticalAlignment=Alignment.CenterVertically){
                        TextButton(onClick={technical=!technical}){
                            Text(if(technical)"Hide technical details" else "Technical details")
                            Icon(if(technical)Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,null)
                        }
                        IconButton(onClick=onDelete,enabled=deleteEnabled){
                            Icon(Icons.Rounded.DeleteOutline,"Delete report",tint=colors.error)
                        }
                    }
                    AnimatedVisibility(technical){
                        Column(verticalArrangement=Arrangement.spacedBy(5.dp)){
                            HorizontalDivider()
                            Text("Captured: "+timeLabel(row.optLong("captured_at_ms")),style=MaterialTheme.typography.bodySmall)
                            Text(if(row.isNull("read_at_ms"))"Not read by AI" else "AI read: "+timeLabel(row.optLong("read_at_ms")),
                                style=MaterialTheme.typography.bodySmall)
                            if(!row.isNull("reviewed_at_ms"))Text("Reviewed: "+timeLabel(row.optLong("reviewed_at_ms")),style=MaterialTheme.typography.bodySmall)
                            if(!row.isNull("delete_eligible_at_ms"))Text("Cleanup eligible: "+timeLabel(row.optLong("delete_eligible_at_ms")),style=MaterialTheme.typography.bodySmall)
                            pkg?.let{Text(it,style=MaterialTheme.typography.bodySmall)}
                            Text(row.optString("signature"),style=MaterialTheme.typography.bodySmall)
                            evidence?.let{data->
                                for(key in listOf("cause_classes","app_frames","native_frames")){
                                    val array=data.optJSONArray(key)
                                    if(array!=null&&array.length()>0){
                                        Text(when(key){"cause_classes"->"Exceptions";"app_frames"->"App stack";else->"Native stack"},style=MaterialTheme.typography.titleSmall)
                                        for(n in 0 until array.length())Text(array.optString(n),style=MaterialTheme.typography.bodySmall)
                                    }
                                }
                                for(section in listOf("capture_context","related_logs","health")){
                                    data.optJSONObject(section)?.let{metrics->
                                        for(key in metrics.keys().asSequence().sorted()){
                                            if(!metrics.isNull(key))Text(key.replace('_',' ')+": "+metrics.optString(key),
                                                style=MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                }
                                Text("Related entries: "+data.optInt("matched_context_rows"),style=MaterialTheme.typography.bodySmall)
                                Text(data.optString("coverage"),style=MaterialTheme.typography.bodySmall,color=colors.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}
