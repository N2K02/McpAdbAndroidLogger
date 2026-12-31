package dev.n2k02.mcplogger.core

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File

/** One per installation, Android no-backup private directory; no caller path. */
internal object IncidentArchiveDevice {
    private const val PREFS="incident_archive"
    private const val ENABLED="enabled"
    private const val PERIODIC="heartbeat_crash_checks"
    private var instance:IncidentArchive?=null
    private fun prefs(c:Context)=c.getSharedPreferences(PREFS,Context.MODE_PRIVATE)
    fun enabled(c:Context)=prefs(c).getBoolean(ENABLED,false)
    fun periodic(c:Context)=enabled(c)&&prefs(c).getBoolean(PERIODIC,false)
    @Synchronized fun setEnabled(c:Context,value:Boolean){
        prefs(c).edit().putBoolean(ENABLED,value).apply()
        if(!value)prefs(c).edit().putBoolean(PERIODIC,false).apply()
    }
    @Synchronized fun setPeriodic(c:Context,value:Boolean){prefs(c).edit().putBoolean(PERIODIC,value).apply()}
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
        .put("last_successful_heartbeat_scan_ms",lastScan(c))
    fun capture(c:Context,rows:List<LogEvent>,uids:Map<String,String>,now:Long,source:String){
        if(!enabled(c))return
        // Check opt-in again before persistence, including after user disables during capture.
        val previous=prefs(c).getLong("heartbeat_cursor_ms",0)
        val latestWindow=if(source=="opt_in_heartbeat_crash_scan"&&previous in 1..now)
            (previous-120_000L).coerceAtLeast(0) else 0L
        val reports=IncidentEvidence.collect(rows,uids,now,source).filter{it.optLong("event_at_ms")>=latestWindow}
        synchronized(this) {
            if(!enabled(c)||(source=="opt_in_heartbeat_crash_scan"&&!periodic(c)))return
            if(reports.isNotEmpty()){
                val added=store(c).append(reports)
                android.util.Log.i("LoggerIncident","Structured incident capture: candidates=${reports.size}, stored=$added")
            }
            if(source=="opt_in_heartbeat_crash_scan")prefs(c).edit().putLong("heartbeat_cursor_ms",now).apply()
        }
    }
    @Synchronized fun appendHealth(c:Context,report:JSONObject):Int =
        if(enabled(c))store(c).append(listOf(report)) else 0
}

/** No independent timer. Existing heartbeat may permit one narrow read per
 * 15 min while verified and idle. Skipped intervals are not claimed captured. */
internal class IncidentScanGate {
    private var last:Long?=null
    @Synchronized fun permit(now:Long,enabled:Boolean,connected:Boolean,busy:Boolean,quitting:Boolean):Boolean{
        if(!enabled||!connected||busy||quitting||now<0)return false
        val earlier=last
        if(earlier!=null){
            if(now<earlier){last=now;return false}
            if(now-earlier<15*60_000L)return false
        }
        last=now;return true
    }
    companion object {
        internal fun attemptAllowed(previous:Long,now:Long)=now>0 &&
            (previous<=0 || now>=previous && now-previous>=15*60_000L)
        // Filter system/event ANR rows first then crash-only context. Strictly fixed,
        // bounded output, no caller interpolation or system clearing.
        const val COMMAND="logcat -b system -b events -v uid -v epoch -d -s ActivityManager:E am_anr:I *:S | tail -n 80; logcat -b crash -v uid -v epoch -d -t 300"
    }
}
