package dev.n2k02.mcplogger.core

import dev.n2k02.mcplogger.adb.AdbTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID

/** Explicit, bounded PSI via Android's supported linux.sys_stats producer.
 * No ftrace, process names, raw trace transfer, persistent tracing or privilege changes. */
internal object PressureDiagnostics {
    internal val resources = listOf("memory", "cpu", "io")
    private val names = mapOf("psi.mem.some" to ("memory" to "some"),
        "psi.mem.full" to ("memory" to "full"), "psi.cpu.some" to ("cpu" to "some"),
        "psi.cpu.full" to ("cpu" to "full"), "psi.io.some" to ("io" to "some"),
        "psi.io.full" to ("io" to "full"))
    private val procRow = Regex("""^(some|full)\s+avg10=([0-9.]+)\s+avg60=([0-9.]+)\s+avg300=([0-9.]+)\s+total=(\d+)$""")
    internal const val CONFIG = "duration_ms: 5000 buffers { size_kb: 256 fill_policy: RING_BUFFER } " +
        "data_sources { config { name: \"linux.sys_stats\" sys_stats_config { psi_period_ms: 500 } } }"
    internal const val SQL = "SELECT t.name, c.track_id, c.ts, c.value FROM counter c JOIN counter_track t " +
        "ON c.track_id=t.id WHERE t.name IN ('psi.mem.some','psi.mem.full','psi.cpu.some','psi.cpu.full'," +
        "'psi.io.some','psi.io.full') ORDER BY t.name,c.track_id,c.ts LIMIT 96"

    internal fun parseProc(raw:String):JSONObject {
        val rows=JSONObject()
        raw.lineSequence().take(20).forEach { line ->
            val m=procRow.matchEntire(line.trim())?:return@forEach
            val avg=m.groupValues.subList(2,5).map{it.toDoubleOrNull()}
            val total=m.groupValues[5].toLongOrNull()
            if(avg.any{it==null||!it.isFinite()||it !in 0.0..100.0}||total==null||total<0)return@forEach
            rows.put(m.groupValues[1],JSONObject().put("source","procfs")
                .put("avg10_percent",avg[0]).put("avg60_percent",avg[1]).put("avg300_percent",avg[2])
                .put("total_stall_microseconds",total))
        }
        return rows
    }

    internal fun procStatus(raw:String,rows:JSONObject):String = when {
        rows.length()>0 -> "ok"
        raw.contains("denied",true)||raw.contains("not permitted",true) -> "permission_denied"
        raw.contains("no such file",true)||raw.contains("not found",true) -> "not_supported"
        else -> "unavailable"
    }

    private data class Point(val kind:Int,val track:Long,val ts:Long,val total:Double)
    private data class Reduced(val kind:Int,val count:Int,val duration:Long,val delta:Double,val last:Double)
    private val orderedNames=names.keys.toList()
    /** Whitelist exact PSI tracks and reject mixed tracks, resets, insufficient samples,
     * or impossible rates. Perfetto stores total_ns, never avg10/60/300.
     * Only the numeric, already allowlisted samples are sent to Rust. */
    internal fun parseTrace(raw:String,preferNative:Boolean=true):JSONObject {
        val points=ArrayList<Point>()
        for(line in raw.lineSequence().take(100)){
            val f=line.trim().replace("\"","").split(',')
            if(f.size!=4||f[0] !in names)continue
            val id=f[1].trim().toLongOrNull()?.takeIf{it>=0}?:continue
            val ts=f[2].trim().toLongOrNull()?.takeIf{it>=0}?:continue
            val value=f[3].trim().toDoubleOrNull()?.takeIf{it.isFinite()&&it>=0&&it<=9.0e18}?:continue
            points+=Point(orderedNames.indexOf(f[0]),id,ts,value)
        }
        val reduced=if(preferNative&&points.size>=2&&NativeLogRows.available){
            val batch=LongArray(points.size*4)
            points.forEachIndexed{i,p->
                batch[i*4]=p.kind.toLong();batch[i*4+1]=p.track;batch[i*4+2]=p.ts;batch[i*4+3]=p.total.toBits()
            }
            val native=NativeLogRows.pressureReduce(batch)?.let{decodeReduction(it,points.size)}
            if(native!=null)runCatching{android.util.Log.i("LoggerRust","Native PSI window reduction active")}
            native?:managedReduction(points)
        }else managedReduction(points)
        val result=JSONObject()
        for(row in reduced){
            val (resource,kind)=names.getValue(orderedNames[row.kind])
            val rows=result.optJSONObject(resource)?:JSONObject().also{result.put(resource,it)}
            rows.put(kind,JSONObject().put("source","perfetto_sys_stats")
                .put("sample_count",row.count).put("sample_window_ms",row.duration/1e6)
                .put("window_stall_percent",row.delta*100.0/row.duration)
                .put("window_stall_microseconds",row.delta/1000.0)
                .put("total_stall_microseconds",row.last/1000.0))
        }
        return result
    }
    private fun decodeReduction(raw:LongArray,total:Int):List<Reduced>? {
        if(raw.size%5!=0||raw.size>30)return null
        val seen=mutableSetOf<Int>()
        val result=ArrayList<Reduced>(raw.size/5)
        for(i in raw.indices step 5){
            val k=raw[i];val count=raw[i+1];val duration=raw[i+2]
            val delta=Double.fromBits(raw[i+3]);val last=Double.fromBits(raw[i+4])
            if(k !in 0..5||k==3L||!seen.add(k.toInt())||count !in 2..total.toLong()||
                duration !in 250_000_000L..7_000_000_000L||!delta.isFinite()||delta<0||
                delta>duration.toDouble()||!last.isFinite()||last<delta||last>9.0e18)return null
            result+=Reduced(k.toInt(),count.toInt(),duration,delta,last)
        }
        return result
    }
    private fun managedReduction(points:List<Point>):List<Reduced>{
        val grouped=linkedMapOf<Int,MutableMap<Long,MutableList<Point>>>()
        for(p in points)grouped.getOrPut(p.kind){linkedMapOf()}.getOrPut(p.track){mutableListOf()}.add(p)
        val reduced=ArrayList<Reduced>()
        for((kind,tracks) in grouped){
            val samples=tracks.values.singleOrNull()?.sortedBy{it.ts}?:continue
            if(samples.size<2||samples.zipWithNext().any{(a,b)->b.ts<=a.ts||b.total<a.total})continue
            val first=samples.first();val last=samples.last()
            val duration=last.ts-first.ts
            val delta=last.total-first.total
            if(duration !in 250_000_000L..7_000_000_000L||delta>duration.toDouble())continue
            if(kind==3)continue // system-wide CPU full is undefined
            reduced+=Reduced(kind,samples.size,duration,delta,last.total)
        }
        return reduced
    }

    internal fun merge(direct:JSONObject,traced:JSONObject):JSONObject {
        val all=JSONObject()
        for(resource in resources){
            val rows=JSONObject()
            for(kind in listOf("some","full")){
                val d=direct.optJSONObject(resource)?.optJSONObject(kind)
                val t=traced.optJSONObject(resource)?.optJSONObject(kind)
                if(resource=="cpu"&&kind=="full")continue
                if(d!=null||t!=null)rows.put(kind,d?:t)
            }
            all.put(resource,rows)
        }
        return all
    }

    internal fun complete(rows:JSONObject):Boolean = resources.all { resource ->
        val r=rows.optJSONObject(resource)
        r!=null && r.has("some") && (resource=="cpu"||r.has("full"))
    }

    internal data class Outcome(val status:String,val rows:JSONObject=JSONObject())
    private suspend fun checked(command:String,maxBytes:Int=2048,timeout:Long=4000):PerfettoStageDiagnostics.ShellResult {
        return try {
            PerfettoStageDiagnostics.parse(AdbTransport.exec(
                PerfettoStageDiagnostics.checked(command,maxBytes),timeoutMs=timeout).getOrThrow())
        }catch(e:CancellationException){throw e}
        catch(_:Exception){PerfettoStageDiagnostics.ShellResult("",null)}
    }

    /** Use system or already bundled verified processor; no downloads or raw trace output. */
    suspend fun capture(nativeLibraryDir:String?):Outcome {
        val id=UUID.randomUUID().toString().replace("-","")
        val trace="/data/misc/perfetto-traces/n2k02_psi_$id.perfetto-trace"
        val staged="/data/local/tmp/n2k02_psi_tp_$id"
        var copied=false
        var traceAttempted=false
        try {
            return withTimeoutOrNull(20_000L) {
                val path=checked("command -v trace_processor_shell").output
                val executable=SurfaceActivityDiagnostics.resolveProcessor(path,nativeLibraryDir)?.first
                    ?:return@withTimeoutOrNull Outcome("processor_unavailable")
                var processor=executable
                var check=checked("$processor --version")
                if(!check.succeeded&&executable.endsWith("/libtraceprocessor.so")){
                    copied=true
                    val copy=checked("umask 077; cp $executable $staged && chmod 700 $staged",512,6000)
                    if(copy.succeeded){processor=staged;check=checked("$processor --version")}
                }
                if(!check.succeeded)return@withTimeoutOrNull Outcome("processor_"+PerfettoStageDiagnostics.executionStatus(check))
                traceAttempted=true
                val capture=checked("printf '%s\\n' '$CONFIG' | perfetto -c - --txt -o $trace",2048,10_000)
                val captureStatus=PerfettoStageDiagnostics.traceStatus(capture)
                if(captureStatus!="ok")return@withTimeoutOrNull Outcome(captureStatus)
                val stat=checked("stat -c %s $trace",128)
                if(!stat.succeeded||stat.output.toLongOrNull()?.let{it in 1..1_048_576}!=true)
                    return@withTimeoutOrNull Outcome("trace_missing_or_oversized")
                var result=checked("$processor query --format csv --no-progress --no-ftrace-raw --max-rows 100 --max-bytes 16384 $trace \"$SQL\"",16384,7000)
                if(PerfettoStageDiagnostics.queryStatus(result)=="cli_unsupported")
                    result=checked("$processor --no-ftrace-raw -Q \"$SQL\" $trace",16384,7000)
                val code=PerfettoStageDiagnostics.queryStatus(result)
                if(code!="ok")return@withTimeoutOrNull Outcome(code)
                val rows=parseTrace(result.output)
                Outcome(if(rows.length()==0)"no_psi_samples" else if(complete(rows))"ok" else "partial",rows)
            }?:Outcome("timeout")
        }finally{
            withContext(NonCancellable){
                if(traceAttempted)runCatching{AdbTransport.exec("rm -f $trace",timeoutMs=3000)}
                if(copied)runCatching{AdbTransport.exec("rm -f $staged",timeoutMs=3000)}
            }
        }
    }

    /** Device-level evidence only, from retained logcat rows. No raw messages or app names. */
    internal fun lmkEvidence(events:List<LogEvent>):JSONObject {
        val matches=events.filter{it.tag=="lmkd"&&it.message.contains("Kill ",ignoreCase=true)}
            .distinctBy{Triple(it.epochMillis,it.pid,it.message)}
        return JSONObject().put("matched_kill_log_rows",matches.size)
            .put("status",if(matches.isEmpty())"no_matching_rows_in_snapshot" else "observed")
            .put("first_seen_ms",matches.minOfOrNull{it.epochMillis}?:JSONObject.NULL)
            .put("last_seen_ms",matches.maxOfOrNull{it.epochMillis}?:JSONObject.NULL)
            .put("coverage","Bounded Logcat evidence; not a complete kill count or proof of app causality")
    }

    internal fun healthWindowPercent(memory:JSONObject,resource:String,kind:String):Any {
        val row=memory.optJSONObject("pressure")?.optJSONObject(resource)?.optJSONObject(kind)
            ?:return JSONObject.NULL
        if(row.optString("source")!="perfetto_sys_stats")return JSONObject.NULL
        return (row.opt("window_stall_percent") as? Number)?.toDouble()
            ?.takeIf{it.isFinite()&&it in 0.0..100.0}?:JSONObject.NULL
    }
}
