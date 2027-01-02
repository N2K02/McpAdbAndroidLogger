package dev.n2k02.mcplogger.core

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.AtomicFile
import org.json.JSONObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import dev.n2k02.mcplogger.adb.AdbRecoverySettings
import java.io.File

/** One per installation, Android no-backup private directory; no caller path. */
internal object IncidentArchiveDevice {
    private const val PREFS="incident_archive"
    private const val ENABLED="enabled"
    private const val PERIODIC="heartbeat_crash_checks"
    private var instance:IncidentArchive?=null
    private val revision=MutableStateFlow(0L)
    val changes=revision.asStateFlow()
    private val scanRevision=MutableStateFlow(0L)
    val scanUpdates=scanRevision.asStateFlow()
    private fun prefs(c:Context)=c.getSharedPreferences(PREFS,Context.MODE_PRIVATE)
    fun enabled(c:Context)=prefs(c).getBoolean(ENABLED,false)
    fun periodic(c:Context)=enabled(c)&&prefs(c).getBoolean(PERIODIC,false)
    @Synchronized fun setEnabled(c:Context,value:Boolean){
        prefs(c).edit().putBoolean(ENABLED,value).apply()
        if(!value)prefs(c).edit().putBoolean(PERIODIC,false).remove("thermal_peak").apply()
        revision.value++
    }
    @Synchronized fun setPeriodic(c:Context,value:Boolean){
        val edit=prefs(c).edit().putBoolean(PERIODIC,value&&enabled(c))
        if(!value)edit.remove("thermal_peak")
        edit.apply();revision.value++
    }
    @Synchronized fun store(context:Context):IncidentArchive {
        instance?.let{return it}
        val app=context.applicationContext
        val atomic=AtomicFile(File(app.noBackupFilesDir,"structured-incidents-v1.json"))
        val archive=IncidentArchive(
            load={
                if(!atomic.baseFile.exists()&&!File(atomic.baseFile.path+".bak").exists())null
                else atomic.openRead().use{input->
                    val bytes=ByteArray(IncidentArchive.MAX_BYTES+1)
                    var n=0
                    while(n<bytes.size) { val got=input.read(bytes,n,bytes.size-n);if(got<0)break;if(got==0)error("zero read");n+=got }
                    require(n<=IncidentArchive.MAX_BYTES)
                    String(bytes,0,n,Charsets.UTF_8)
                }
            },
            save={text->
                val bytes=text.toByteArray(Charsets.UTF_8);require(bytes.size<=IncidentArchive.MAX_BYTES)
                val output=atomic.startWrite()
                try{output.write(bytes);atomic.finishWrite(output)}catch(e:Exception){atomic.failWrite(output);throw e}
            },
            clock={IncidentClock(System.currentTimeMillis(),SystemClock.elapsedRealtime(),
                runCatching{Settings.Global.getInt(app.contentResolver,Settings.Global.BOOT_COUNT).toLong()}.getOrDefault(-1))}
        )
        instance=archive;return archive
    }
    @Synchronized fun reserveHeartbeatAttempt(c:Context,wall:Long):Boolean{
        if(!periodic(c))return false
        val previous=prefs(c).getLong("heartbeat_attempt_ms",0)
        if(!IncidentScanGate.attemptAllowed(previous,wall))return false
        // Commit before the bounded shell read so a process restart cannot reset
        // the 15-minute rate limit. Disk failure safely denies the scan.
        return runCatching{prefs(c).edit().putLong("heartbeat_attempt_ms",wall).commit()}.getOrDefault(false)
    }
    fun lastScan(c:Context):Any = prefs(c).getLong("heartbeat_cursor_ms",0).takeIf{it>0}?:JSONObject.NULL
    fun status(c:Context)=store(c).list(5,null).put("capture_enabled",enabled(c)).put("heartbeat_checks_enabled",periodic(c))
        .put("local_checks_enabled",periodic(c)).put("last_successful_local_scan_ms",lastScan(c))
        .put("last_successful_heartbeat_scan_ms",lastScan(c))
    private fun automaticAllowed(c:Context)=periodic(c)&&
        !LogMonitorService.quitLifecycle.quitting&&!AdbRecoverySettings.manuallyQuit(c)

    fun capture(c:Context,rows:List<LogEvent>,uids:Map<String,String>,now:Long,source:String):Int {
        if(!enabled(c))return 0
        val automatic=source=="opt_in_local_crash_scan"||source=="opt_in_heartbeat_crash_scan"
        val previous=prefs(c).getLong("heartbeat_cursor_ms",0)
        val latestWindow=if(automatic&&previous in 1..now)
            (previous-120_000L).coerceAtLeast(0) else 0L
        val reports=IncidentEvidence.collect(rows,uids,now,source)
        // These are capture-time readings, not measurements at the historical crash.
        // Android framework reads only; no additional shell polling or wake lock.
        if(reports.isNotEmpty()){
            val sample=JSONObject().put("sampled_at_ms",System.currentTimeMillis())
                .put("android_sdk",android.os.Build.VERSION.SDK_INT)
            runCatching{
                val memory=android.app.ActivityManager.MemoryInfo()
                c.getSystemService(android.app.ActivityManager::class.java)?.let{
                    it.getMemoryInfo(memory);sample.put("available_ram_kib",memory.availMem/1024)
                }
            }
            runCatching{
                val percent=c.getSystemService(android.os.BatteryManager::class.java)
                    ?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
                if(percent!=null&&percent in 0..100)sample.put("battery_percent",percent)
            }
            if(android.os.Build.VERSION.SDK_INT>=29)runCatching{
                c.getSystemService(android.os.PowerManager::class.java)?.currentThermalStatus?.let{
                    sample.put("thermal_status",it)
                }
            }
            reports.forEach{report->
                val details=JSONObject(sample.toString())
                val pkg=report.optString("package_name").takeUnless{it.isBlank()||it=="null"}
                if(pkg!=null)runCatching{
                    @Suppress("DEPRECATION")
                    val info=c.packageManager.getPackageInfo(pkg,0)
                    @Suppress("DEPRECATION")
                    val code=if(android.os.Build.VERSION.SDK_INT>=28)info.longVersionCode else info.versionCode.toLong()
                    if(code>=0)details.put("app_version_code_at_capture",code)
                }
                report.put("capture_context",details)
            }
        }
        if(NativeLogRows.incidentContextConfirmed.getAndSet(false))
            android.util.Log.i("LoggerRust","Native incident context batch active")
        return synchronized(this) {
            if(!enabled(c)||(automatic&&!automaticAllowed(c)))return@synchronized 0
            val added=if(reports.isNotEmpty())store(c).append(reports,latestWindow) else 0
            if(added>0)android.util.Log.i("LoggerIncident","Structured incident capture: candidates=${reports.size}, stored=$added")
            if(automatic){
                prefs(c).edit().putLong("heartbeat_cursor_ms",now).apply()
                scanRevision.value++
            }
            added
        }
    }

    @Synchronized fun captureThermal(c:Context,status:Int,now:Long):Int {
        if(!automaticAllowed(c))return 0
        val p=prefs(c)
        val decision=ThermalIncidentPolicy.decide(p.getInt("thermal_peak",0),status,
            p.getLong("thermal_last_event_ms",0),now)
        if(decision==null)return 0
        val added=if(decision.report)store(c).append(listOf(JSONObject()
            .put("id",IncidentEvidence.digest("device_thermal|$status|$now"))
            .put("kind","health").put("event_at_ms",now).put("captured_at_ms",now)
            .put("signature","device_thermal_severity_$status").put("package_name",JSONObject.NULL)
            .put("app_attribution","unknown").put("source","opt_in_local_thermal")
            .put("health",JSONObject().put("thermal_status_code",status))
            .put("coverage","Android thermal status callback; no app attribution.")
            .put("cause_note","Observed thermal severity, not a proven root cause."))) else 0
        val edit=p.edit().putInt("thermal_peak",decision.peak)
        if(decision.report)edit.putLong("thermal_last_event_ms",now)
        edit.apply()
        return added
    }

    @Synchronized fun reserveHealthAttempt(c:Context,now:Long):Boolean {
        if(!automaticAllowed(c))return false
        val p=prefs(c)
        if(!IncidentScanGate.attemptAllowed(p.getLong("local_health_attempt_ms",0),now))return false
        return runCatching{p.edit().putLong("local_health_attempt_ms",now).commit()}.getOrDefault(false)
    }

    @Synchronized fun captureLocalHealth(c:Context,kind:LocalHealthPolicy.Kind,now:Long,started:Long,health:JSONObject):Int {
        if(!automaticAllowed(c)||now<=0||started !in 0..now)return 0
        val p=prefs(c);val key="local_health_last_"+kind.name
        if(!LocalHealthPolicy.cooldownAllowed(p.getLong(key,0),now))return 0
        // Reserve before writing evidence so a restart/full archive cannot cause alert storms.
        if(!p.edit().putLong(key,now).commit())return 0
        return store(c).append(listOf(JSONObject()
            .put("id",IncidentEvidence.digest("local_health|${kind.name}|$now"))
            .put("kind","health").put("event_at_ms",now).put("captured_at_ms",now)
            .put("signature",kind.signature).put("package_name",JSONObject.NULL)
            .put("app_attribution","unknown").put("source","opt_in_local_health")
            .put("window_start_ms",started).put("window_end_ms",now)
            .put("health",health)
            .put("coverage","Bounded local observation window; missing signals are unavailable.")
            .put("cause_note","Device-level anomaly indicator, not a proven app or root cause.")))
    }

    @Synchronized fun appendHealth(c:Context,report:JSONObject):Int =
        if(enabled(c))store(c).append(listOf(report)) else 0
}

/** One narrow local read per 15 min while verified and idle.
 * No connection establishment or wake lock; skipped intervals are not claimed captured. */
internal class IncidentScanGate {
    private var last:Long?=null
    @Synchronized fun permit(now:Long,enabled:Boolean,connected:Boolean,busy:Boolean,quitting:Boolean):Boolean{
        if(!enabled||!connected||busy||quitting||now<0)return false
        val earlier=last
        if(earlier!=null){
            if(now<earlier){last=now;return false}
            if(now-earlier<INTERVAL_MS)return false
        }
        last=now;return true
    }
    companion object {
        const val INTERVAL_MS=15*60_000L
        internal fun attemptAllowed(previous:Long,now:Long)=now>0 &&
            (previous<=0 || now>=previous && now-previous>=INTERVAL_MS)
        // Filter system/event ANR rows first then crash-only context. Strictly fixed,
        // bounded output, no caller interpolation or system clearing.
        const val COMMAND="logcat -b system -b events -v uid -v epoch -d -s ActivityManager:E am_anr:I *:S | tail -n 80; logcat -b main -v uid -v epoch -d -t 250 \"*:W\"; logcat -b crash -v uid -v epoch -d -t 1500"
    }
}
