package dev.n2k02.mcplogger.core

import org.json.JSONObject
import java.security.MessageDigest

/** Transient structured evidence only. No raw message, stack trace, contact,
 * token, path, network address or unverified package is persisted. */
internal object IncidentEvidence {
    private const val MAX_ROWS=2000
    private const val MAX_MARKERS=40
    const val MAX_EVENT_AGE=7L*24*60*60*1000
    private val process=Regex("""^Process: ([A-Za-z][A-Za-z0-9_.]*(?::[A-Za-z0-9_.-]+)?), PID: (\d{1,9})\s*$""")
    private val anr=Regex("""\bANR in ([A-Za-z][A-Za-z0-9_.]*(?::[A-Za-z0-9_.-]+)?)\b""")
    private val anrEvent=Regex("""^\[\d+,\d+,([A-Za-z][A-Za-z0-9_.]*(?::[A-Za-z0-9_.-]+)?),""")
    private val signal=Regex("""\bFatal signal (\d{1,2})\b""")
    private val throwable=Regex("""^\s*(?:Caused by:\s*)?([A-Za-z_$][A-Za-z0-9_$.]{0,119}(?:Exception|Error))(?::|\s|$)""")
    private val frame=Regex("""^\s*at ([A-Za-z_$][A-Za-z0-9_$.]{1,150})\(([A-Za-z0-9_.-]{1,80}):(\d{1,6})\)\s*$""")
    // Obfuscated Android builds identify the owning package in the source annotation.
    private val attributedFrame=Regex("""^\s*at ([A-Za-z_$][A-Za-z0-9_$.]{1,150})\(:([A-Za-z][A-Za-z0-9_.]{1,119})@[A-Za-z0-9_.@-]{1,120}:(\d{1,6})\)\s*$""")
    private val pkgPattern=Regex("""[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z0-9_]+)+""")
    // Android logcat -v uid can print numeric IDs or Android account names.
    // Only documented numeric/app mappings are used for package attribution.
    // Unknown/isolated account names may identify context, never a package.
    private val numericUid=Regex("[0-9]{1,9}")
    private val namedAppUid=Regex("u([0-9]{1,4})_a([0-9]{1,4})")
    private val opaqueUid=Regex("u[0-9]{1,4}_[is][0-9]{1,5}")
    internal fun uidIdentity(raw:String):String? {
        if(numericUid.matches(raw))return raw.toLong().toString()
        when(raw){ "root"->return "0";"system"->return "1000";"shell"->return "2000" }
        namedAppUid.matchEntire(raw)?.let{m->
            return (m.groupValues[1].toLong()*100_000+10_000+m.groupValues[2].toLong()).toString()
        }
        return raw.takeIf(opaqueUid::matches)
    }
    private fun packageOf(name:String)=name.substringBefore(':').takeIf { it.length<=120 && pkgPattern.matches(it) && SensitiveLogRedactor.redact(it)==it }
    private fun verifiedPackage(name:String?,uids:Map<String,String>,uid:String,allowSystem:Boolean=false):String? {
        val pkg=name?.let(::packageOf) ?: return null
        if(!numericUid.matches(uid))return null
        val match=uids[pkg] ?: return null
        return pkg.takeIf { match==uid || allowSystem && uid=="1000" }
    }
    private fun uniquePackage(uid:String,uids:Map<String,String>) =
        if(!numericUid.matches(uid))null else uids.entries.filter { it.value==uid }.singleOrNull()?.key?.let(::packageOf)
    private fun safeClass(value:String?,pkg:String?):String? =
        value?.takeIf { it.length<=120 && SensitiveLogRedactor.redact(it)==it && (it.startsWith("java.")||it.startsWith("android.")||
            it.startsWith("kotlin.")||it.startsWith("kotlinx.")||pkg!=null&&it.startsWith(pkg+".")) }
    internal fun digest(value:String):String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }

    private val pidPattern=Regex("[0-9]{1,9}")
    private fun markerKind(e:LogEvent):String? = when(e.tag){
        "AndroidRuntime" -> if(e.message.startsWith("FATAL EXCEPTION"))"java_crash" else null
        "libc" -> if(signal.containsMatchIn(e.message.take(500)))"native_crash" else null
        "ActivityManager" -> if(anr.containsMatchIn(e.message.take(500)))"anr" else null
        "am_anr" -> if(anrEvent.containsMatchIn(e.message.take(500)))"anr" else null
        else -> null
    }

    fun collect(events:List<LogEvent>,uids:Map<String,String>,now:Long,source:String,
        maxMarkers:Int=MAX_MARKERS,maxAge:Long=MAX_EVENT_AGE,preferNative:Boolean=true):List<JSONObject>{
        if(now<0)return emptyList()
        val rows=events.takeLast(MAX_ROWS).filter{ it.epochMillis in (now-maxAge).coerceAtLeast(0)..now }
            .sortedBy{it.epochMillis}
        // Small/sparse incidents keep the original inexpensive scan. For
        // substantial multi-marker batches, classify once and index all correlation windows.
        val markers=if(preferNative&&rows.size>=256&&NativeLogRows.available)
            Array(rows.size){markerKind(rows[it])} else null
        val plan=markers?.takeIf{it.count{kind->kind!=null}>=12}
            ?.let{IncidentContextPlan.build(rows,it)}
        val found=ArrayList<JSONObject>()
        for(i in rows.indices.reversed()){
            if(found.size>=maxMarkers.coerceIn(1,200))break
            val e=rows[i]
            val kind=(if(markers!=null)markers[i] else markerKind(e))?:continue
            val msg=e.message.take(500)
            val identity=uidIdentity(e.uid)?:continue
            if(!pidPattern.matches(e.pid))continue
            val nativeContext=plan?.context(i)
            if(nativeContext!=null)NativeLogRows.incidentContextConfirmed.set(true)
            val context=nativeContext?:rows.subList(i,minOf(i+192,rows.size)).asSequence()
                .takeWhile{it.epochMillis-e.epochMillis<=2_000}
                .drop(1).filter{it.pid==e.pid&&uidIdentity(it.uid)==identity}.takeWhile{
                    !(it.tag=="AndroidRuntime"&&it.message.startsWith("FATAL EXCEPTION"))
                }.toList()
            val declared=context.firstNotNullOfOrNull{r->process.matchEntire(r.message.take(250))?.let{
                if(r.tag=="AndroidRuntime"&&it.groupValues[2]==e.pid)it.groupValues[1] else null}}
            val debugger=if(kind=="native_crash")NativeIncidentEvidence.extract(rows,e,identity) else null
            val nativePackage=verifiedPackage(debugger?.process,uids,identity)
            val pkg=if(kind=="anr")verifiedPackage((anr.find(msg)?:anrEvent.find(msg))?.groupValues?.get(1),uids,identity,true)
                else nativePackage ?: verifiedPackage(declared,uids,identity) ?: uniquePackage(identity,uids)
            val classes=if(kind=="java_crash")context.filter{it.tag=="AndroidRuntime"}.mapNotNull{r->
                safeClass(throwable.find(r.message.take(300))?.groupValues?.get(1),pkg)}.distinct().take(8) else emptyList()
            val exception=classes.firstOrNull()
            val signature=when(kind){
                "java_crash"->exception?:"fatal_exception_class_unavailable"
                "native_crash"->"signal_"+(signal.find(msg)?.groupValues?.get(1)?:"unknown")
                else->"application_not_responding"
            }
            val frames=if(pkg!=null&&kind=="java_crash")context.filter{it.tag=="AndroidRuntime"}.mapNotNull{r->
                val line=r.message.take(300)
                val normal=frame.matchEntire(line)
                val obfuscated=attributedFrame.matchEntire(line)
                val m=normal?:obfuscated
                val method=m?.groupValues?.get(1)
                if(m!=null&&method!=null&&SensitiveLogRedactor.redact(method)==method&&
                    (normal!=null&&method.startsWith(pkg+".")||obfuscated!=null&&obfuscated.groupValues[2]==pkg))
                    method+":"+m.groupValues[3] else null
                }.distinct().take(12) else emptyList()
            // The surrounding rows are transient; retain only same-process counts
            // in a bounded time window, never arbitrary message text.
            val related=if(kind!="anr"){
                val nearby=rows.asSequence().filter{it.pid==e.pid&&uidIdentity(it.uid)==identity&&
                    it.epochMillis in (e.epochMillis-30_000)..(e.epochMillis+10_000)&&it!==e}
                    .toList()
                val before=nearby.filter{it.epochMillis<e.epochMillis}
                val after=nearby.filter{it.epochMillis>=e.epochMillis}
                JSONObject().put("before_rows",before.size).put("after_rows",after.size)
                    .put("before_warning_or_error_rows",before.count{it.level in setOf("W","E","F")})
                    .put("after_warning_or_error_rows",after.count{it.level in setOf("W","E","F")})
            }else null
            val id=digest("$kind|${e.epochMillis}|$identity|${e.pid}")
            // Event marker identity, not raw log lines or hash of secret text.
            if(kind=="anr"&&pkg!=null&&found.any{it.optString("kind")=="anr"&&it.optString("package_name")==pkg&&
                kotlin.math.abs(it.optLong("event_at_ms")-e.epochMillis)<=2_000})continue
            found+=JSONObject().put("id",id).put("kind",kind).put("event_at_ms",e.epochMillis)
                .put("captured_at_ms",now).put("signature",signature).put("package_name",pkg?:JSONObject.NULL)
                .put("app_attribution",if(pkg==null)"unknown" else if(kind=="anr")"system_anr_mentions_installed_package" else if(nativePackage!=null)"debugger_pid_uid_matches_package" else if(declared!=null&&verifiedPackage(declared,uids,identity)==pkg)"process_line_matches_uid" else "unique_uid")
                .put("app_frames",org.json.JSONArray(frames)).put("cause_classes",org.json.JSONArray(classes)).put("matched_context_rows",context.size+(debugger?.rows?:0))
                .put("native_frames",org.json.JSONArray(debugger?.frames.orEmpty()))
                .apply{if(related!=null)put("related_logs",related)}
                .put("source",source).put("coverage", "Bounded retained Logcat; missing evidence may be overwritten or unavailable")
                .put("cause_note","Observed symptom or exception, not a proven root cause")
        }
        return found.distinctBy{it.getString("id")}
    }

    private fun number(source:JSONObject,key:String):Any {
        val n=source.opt(key) as? Number ?: return JSONObject.NULL
        return n.takeIf{it.toDouble().isFinite()&&it.toDouble()>=0} ?: JSONObject.NULL
    }
    /** Explicit, selected-app health snapshot: never persist other app names or raw dumps. */
    fun health(pkg:String,uid:String,uniqueUid:Boolean,now:Long,started:Long,metrics:Map<String,JSONObject>):JSONObject {
        require(packageOf(pkg)==pkg&&uid.matches(Regex("[0-9]{1,8}"))&&started in 0..now)
        val cpu=metrics["get_cpu_usage"]?:JSONObject()
        val mem=metrics["get_memory_pressure"]?:JSONObject()
        val bat=metrics["get_battery_diagnostics"]?:JSONObject()
        val thermal=metrics["get_thermal_state"]?:JSONObject()
        val runtime=metrics["get_app_runtime"]?:JSONObject()
        val cpuRows=cpu.optJSONArray("processes")?:org.json.JSONArray()
        val cpuValues=(0 until cpuRows.length().coerceAtMost(50)).mapNotNull{i->
            val r=cpuRows.optJSONObject(i)?:return@mapNotNull null
            val name=r.optString("process")
            if(name!=pkg&&!name.startsWith("$pkg:"))null
            else (r.opt("cpu_percent") as? Number)?.toDouble()?.takeIf{it.isFinite()&&it in 0.0..10000.0}
        }
        val power=bat.optJSONArray("estimated_power_since_charge")?:org.json.JSONArray()
        val selected=if(uniqueUid)(0 until power.length().coerceAtMost(50)).mapNotNull{power.optJSONObject(it)}
            .singleOrNull{it.optString("uid")==uid} else null
        val evidence=JSONObject().put("app_cpu_percent_sum",cpuValues.takeIf{it.isNotEmpty()}?.sum()?:JSONObject.NULL)
            .put("app_pss_kib",number(runtime,"total_pss_kib"))
            .put("device_available_ram_kib",number(mem,"available_ram_kib")).put("device_swap_used_kib",number(mem,"swap_used_kib"))
            .apply { for(resource in PressureDiagnostics.resources)for(kind in listOf("some","full"))
                put("device_psi_"+resource+"_"+kind+"_window_percent",PressureDiagnostics.healthWindowPercent(mem,resource,kind)) }
            .put("battery_level_percent",number(bat,"level_percent")).put("battery_temperature_c",number(bat,"temperature_c"))
            .put("thermal_status_code",number(thermal,"thermal_status_code"))
            .put("on_battery_ms_since_charge",number(bat,"on_battery_ms_since_charge"))
            .put("screen_off_ms_since_charge",number(bat,"screen_off_ms_since_charge"))
            .put("statistics_started_at",number(bat,"statistics_started_at"))
            .put("app_estimated_mah_since_charge",selected?.let{number(it,"estimated_mah_since_charge")}?:JSONObject.NULL)
            .put("app_cpu_ms_since_charge",selected?.let{number(it,"cpu_ms")}?:JSONObject.NULL)
            .put("app_battery_attribution",if(!uniqueUid)"shared_uid_unknown" else if(selected==null)"not_available_in_bounded_estimates" else "android_uid_estimate")
        return JSONObject().put("id",digest("health|$pkg|$now")).put("kind","health")
            .put("event_at_ms",now).put("captured_at_ms",now).put("package_name",pkg)
            .put("signature","selected_app_health_snapshot").put("window_start_ms",started)
            .put("window_end_ms",now).put("health",evidence)
            .put("source","existing_read_only_device_diagnostics")
            .put("coverage","Sequential short snapshots and cumulative Android estimates; null means unavailable.")
            .put("cause_note","CPU sample is not a sustained average. Cumulative energy is not current watts or proof of cause.")
    }
}
