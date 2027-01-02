package dev.n2k02.mcplogger.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class IncidentClock(val wall:Long,val elapsed:Long,val boot:Long)

/** A small journal of immutable structured reports. Atomic disk I/O is injected;
 * synchronization covers receipt, review and prune mutations as one transaction. */
internal class IncidentArchive(
    private val load:()->String?,
    private val save:(String)->Unit,
    private val clock:()->IncidentClock,
    private val nonce:()->String={UUID.randomUUID().toString()+UUID.randomUUID().toString()},
    private val cap:Int=64,
) {
    companion object {
        const val GRACE=72L*60*60*1000
        const val MAX_BYTES=256*1024
        private const val MAX_RETIRED=256
        // Reserve room for every possible receipt/mark and deletion tombstone.
        private const val MUTATION_RESERVE=64*512+MAX_RETIRED*120
        private const val RECEIPT_TTL=24L*60*60*1000
        private val idPattern=Regex("[a-f0-9]{64}")
        internal fun due(wall:Long,elapsed:Long,boot:Long,now:IncidentClock):Boolean {
            if(wall<0||elapsed<0||now.wall<wall||now.wall-wall<GRACE)return false
            // Same boot uses monotonic evidence as well as wall time. Unknown boot
            // is treated conservatively as the same boot.
            return if(boot>=0&&now.boot>=0&&now.boot>boot) true
                else now.elapsed>=elapsed&&now.elapsed-elapsed>=GRACE
        }
    }
    private val revision=MutableStateFlow(0L)
    val updates=revision.asStateFlow()
    private data class Record(var report:JSONObject,var marked:IncidentClock?=null,
        var receiptHash:String?=null,var principalHash:String?=null,var deliveredAt:Long?=null)
    private data class State(val records:MutableList<Record> = mutableListOf(),
        val retired:LinkedHashMap<String,Long> = linkedMapOf(),var cutoff:Long=0,var drops:Long=0)
    data class Delivery(val id:String,val digest:String,val hash:String,val principal:String)
    data class Read(val body:JSONObject,val delivery:Delivery?)
    private val fields=setOf("id","kind","event_at_ms","captured_at_ms","signature","package_name","app_attribution",
        "app_frames","cause_classes","native_frames","capture_context","related_logs","matched_context_rows","source","coverage","cause_note","window_start_ms","window_end_ms","health")
    private val healthFields=setOf("app_cpu_percent_sum","app_pss_kib","device_available_ram_kib","device_swap_used_kib",
        "device_psi_memory_some_window_percent","device_psi_memory_full_window_percent",
        "device_psi_cpu_some_window_percent","device_psi_cpu_full_window_percent",
        "device_psi_io_some_window_percent","device_psi_io_full_window_percent",
        "battery_level_percent","battery_temperature_c","thermal_status_code","on_battery_ms_since_charge",
        "screen_off_ms_since_charge","statistics_started_at","app_estimated_mah_since_charge","app_cpu_ms_since_charge","app_battery_attribution",
        "observation_ms","battery_drop_percent","battery_percent_per_hour","device_cpu_busy_percent",
        "device_awake_ms","device_available_ram_percent","device_ram_start_percent","max_uid_partial_wakelock_ms",
        "screen_off_observed_ms","on_battery_observed_ms")
    private fun validReport(report:JSONObject):Boolean {
        if(!report.keys().asSequence().all{it in fields}||!idPattern.matches(report.optString("id"))||
            report.optString("kind") !in setOf("java_crash","native_crash","anr","health")||
            !report.optString("signature").matches(Regex("[A-Za-z0-9_.$]{1,150}"))||
            report.optLong("event_at_ms",-1)<0||report.optLong("captured_at_ms",-1)<0)return false
        if(report.optString("source") !in setOf("existing_logcat_read","opt_in_heartbeat_crash_scan","opt_in_local_crash_scan","opt_in_local_thermal","opt_in_local_health","existing_read_only_device_diagnostics","synthetic_fixture"))return false
        if(listOf("event_at_ms","captured_at_ms","matched_context_rows","window_start_ms","window_end_ms").any{key->
            report.has(key)&&((report.opt(key) as? Number)?.toLong()?.let{it>=0}!=true)
        })return false
        if(!report.isNull("package_name")&&!report.optString("package_name").matches(Regex("[A-Za-z][A-Za-z0-9_.]{1,119}")))return false
        val frames=report.optJSONArray("app_frames")
        if(report.has("app_frames")&&(frames==null||frames.length()>12||(0 until frames.length()).any{
            !frames.optString(it).matches(Regex("[A-Za-z_$][A-Za-z0-9_$.]{1,150}:[0-9]{1,6}"))
        }))return false
        val native=report.optJSONArray("native_frames")
        if(report.has("native_frames")&&(native==null||native.length()>12||(0 until native.length()).any{
            !native.optString(it).matches(Regex("[A-Za-z0-9_.+-]{1,80}\\.so@[0-9a-f]{4,16}"))
        }))return false
        val related=report.optJSONObject("related_logs")
        val relatedKeys=setOf("before_rows","after_rows","before_warning_or_error_rows","after_warning_or_error_rows")
        if(report.has("related_logs")&&(related==null||related.keys().asSequence().toSet()!=relatedKeys||
            !relatedKeys.all{key->(related.opt(key) as? Number)?.toLong()?.let{it in 0..2000}==true}||
            related.optInt("before_warning_or_error_rows")>related.optInt("before_rows")||
            related.optInt("after_warning_or_error_rows")>related.optInt("after_rows")))return false
        val capture=report.optJSONObject("capture_context")
        val captureKeys=setOf("sampled_at_ms","android_sdk","app_version_code_at_capture","available_ram_kib","battery_percent","thermal_status")
        if(report.has("capture_context")&&(capture==null||!capture.keys().asSequence().all{key->
            key in captureKeys && (capture.opt(key) as? Number)?.toLong()?.let{it>=0}==true
        }))return false
        val causes=report.optJSONArray("cause_classes")
        if(report.has("cause_classes")&&(causes==null||causes.length()>8||(0 until causes.length()).any{
            !causes.optString(it).matches(Regex("[A-Za-z_$][A-Za-z0-9_$.]{1,119}"))
        }))return false
        if(report.has("app_attribution")&&report.optString("app_attribution") !in setOf("unknown","system_anr_mentions_installed_package","process_line_matches_uid","unique_uid","debugger_pid_uid_matches_package"))return false
        if(report.has("coverage")&&report.optString("coverage") !in setOf(
            "Bounded retained Logcat; missing evidence may be overwritten or unavailable",
            "Sequential short snapshots and cumulative Android estimates; null means unavailable.",
            "Android thermal status callback; no app attribution.",
            "Bounded local observation window; missing signals are unavailable."))return false
        if(report.has("cause_note")&&report.optString("cause_note") !in setOf("Observed symptom or exception, not a proven root cause",
            "CPU sample is not a sustained average. Cumulative energy is not current watts or proof of cause.",
            "Observed thermal severity, not a proven root cause.",
            "Device-level anomaly indicator, not a proven app or root cause."))return false
        val health=report.optJSONObject("health")
        if(report.has("health")&&(health==null||!health.keys().asSequence().all{key->
            key in healthFields && if(key=="app_battery_attribution")health.optString(key) in setOf("shared_uid_unknown","not_available_in_bounded_estimates","android_uid_estimate")
            else health.isNull(key)||(health.opt(key) as? Number)?.toDouble()?.let{it.isFinite()&&it>=0}==true
        }))return false
        return true
    }
    private fun readState():State {
        val text=load()?:return State()
        // Corrupt or oversized data must fail closed, not be silently overwritten.
        require(text.toByteArray().size<=MAX_BYTES)
        val root=JSONObject(text);require(root.optInt("version")==1)
        val records=root.getJSONArray("records");require(records.length()<=cap)
        val state=State(cutoff=root.optLong("cutoff",0),drops=root.optLong("capacity_drops",0).coerceIn(0,1_000_000))
        repeat(records.length()){i->
            val row=records.getJSONObject(i);val report=row.getJSONObject("report")
            val id=report.getString("id");require(idPattern.matches(id)&&state.records.none{it.report.getString("id")==id})
            require(validReport(report)&&report.toString().toByteArray().size<=4096)
            val mark=row.optJSONObject("marked")
            val marked=mark?.let{IncidentClock(it.getLong("wall"),it.getLong("elapsed"),it.getLong("boot"))}
            state.records+=Record(report,marked,row.optString("receipt_hash").takeIf(idPattern::matches),
                row.optString("principal_hash").takeIf(idPattern::matches),row.optLong("delivered_at",-1).takeIf{it>=0})
        }
        val retired=root.optJSONArray("retired")?:JSONArray();require(retired.length()<=MAX_RETIRED)
        repeat(retired.length()){i->val x=retired.getJSONObject(i);val id=x.getString("id");require(idPattern.matches(id));state.retired[id]=x.getLong("event")}
        return state
    }
    private fun encoded(s:State):String=JSONObject().put("version",1).put("capacity_drops",s.drops).put("cutoff",s.cutoff)
        .put("records",JSONArray().apply{s.records.forEach{r->put(JSONObject().put("report",r.report)
            .put("marked",r.marked?.let{JSONObject().put("wall",it.wall).put("elapsed",it.elapsed).put("boot",it.boot)}?:JSONObject.NULL)
            .put("receipt_hash",r.receiptHash?:JSONObject.NULL).put("principal_hash",r.principalHash?:JSONObject.NULL)
            .put("delivered_at",r.deliveredAt?:JSONObject.NULL))}})
        .put("retired",JSONArray().apply{s.retired.forEach{(id,event)->put(JSONObject().put("id",id).put("event",event))}}).toString()
    private fun canonical(value:Any?):String=when(value){
        null,JSONObject.NULL->"null"
        is JSONObject->value.keys().asSequence().sorted().joinToString(",","{","}"){JSONObject.quote(it)+":"+canonical(value.opt(it))}
        is JSONArray->(0 until value.length()).joinToString(",","[","]"){canonical(value.opt(it))}
        is String->JSONObject.quote(value)
        else->value.toString()
    }
    private fun contentDigest(report:JSONObject)=IncidentEvidence.digest(canonical(report))
    private fun persist(s:State, verifyReadback:Boolean=false){
        val text=encoded(s)
        check(text.toByteArray().size<=MAX_BYTES)
        save(text)
        // Local permanent deletion must not report success if the atomic
        // writer failed silently or the durable archive cannot be read back.
        if(verifyReadback)check(load()==text){"Incident archive write not confirmed"}
        revision.value++
    }
    private fun retire(s:State,records:List<Record>){
        records.forEach{r->s.retired[r.report.getString("id")]=r.report.getLong("event_at_ms")}
        s.records.removeAll(records.toSet())
        while(s.retired.size>MAX_RETIRED){
            val first=s.retired.entries.first();s.cutoff=maxOf(s.cutoff,first.value);s.retired.remove(first.key)
        }
    }
    private fun prune(s:State,now:IncidentClock):Boolean {
        val marked=s.records.filter{it.marked!=null}
        if(marked.isEmpty())return false
        val raw=LongArray(marked.size*3)
        marked.forEachIndexed{i,r->val t=r.marked!!;raw[3*i]=t.wall;raw[3*i+1]=t.elapsed;raw[3*i+2]=t.boot}
        val native=NativeLogRows.incidentDue(raw,now)
        val due=marked.filterIndexed{i,r->
            val t=r.marked!!;val managed=due(t.wall,t.elapsed,t.boot,now)
            // Fail closed: never delete if a native decision disagrees.
            managed&&(native?.get(i)?:1)==1
        }
        if(due.isEmpty())return false
        retire(s,due)
        return true
    }
    @Synchronized fun cleanup(){ val s=readState();if(prune(s,clock()))persist(s) }
    @Synchronized fun append(reports:List<JSONObject>,minNewEventAt:Long=0):Int{
        val now=clock();val s=readState();var changed=prune(s,now);var added=0
        for(report in reports.take(40)){
            val id=report.optString("id");val event=report.optLong("event_at_ms",-1)
            if(!validReport(report)||event<=s.cutoff||event<0||event>now.wall||report.toString().toByteArray().size>4096)continue
            if(id in s.retired)continue
            val existing=s.records.firstOrNull{it.report.getString("id")==id}
            if(existing!=null){
                // Preserve reviewed records and invalidate receipts only when evidence improves.
                val old=existing.report
                val oldPkg=old.optString("package_name","").takeUnless{it=="null"||it.isBlank()}
                val newPkg=report.optString("package_name","").takeUnless{it=="null"||it.isBlank()}
                if(existing.marked==null&&old.optString("kind")==report.optString("kind")&&
                    old.optLong("event_at_ms")==event&&(oldPkg==null||oldPkg==newPkg)){
                    val next=JSONObject(old.toString())
                    if(oldPkg==null&&newPkg!=null){
                        next.put("package_name",newPkg).put("app_attribution",report.optString("app_attribution"))
                    }
                    for(key in listOf("app_frames","cause_classes","native_frames")){
                        val incoming=report.optJSONArray(key)
                        if(incoming!=null&&incoming.length()>(old.optJSONArray(key)?.length()?:0))next.put(key,incoming)
                    }
                    val incomingRelated=report.optJSONObject("related_logs")
                    if(incomingRelated!=null&&!old.has("related_logs"))next.put("related_logs",incomingRelated)
                    if(!old.has("capture_context")&&report.has("capture_context"))next.put("capture_context",report.optJSONObject("capture_context"))
                    if(old.optString("signature")=="fatal_exception_class_unavailable"&&
                        report.optString("signature")!="fatal_exception_class_unavailable")next.put("signature",report.getString("signature"))
                    if(contentDigest(next)!=contentDigest(old)&&validReport(next)&&next.toString().toByteArray().size<=4096){
                        next.put("matched_context_rows",maxOf(old.optInt("matched_context_rows"),report.optInt("matched_context_rows")))
                        existing.report=next
                        if(encoded(s).toByteArray().size>MAX_BYTES-MUTATION_RESERVE)existing.report=old
                        else {existing.receiptHash=null;existing.principalHash=null;existing.deliveredAt=null;changed=true}
                    }
                }
                continue
            }
            if(event<minNewEventAt)continue
            if(report.optString("kind")=="anr"&&report.optString("package_name").isNotBlank()&&
                report.optString("package_name")!="null"&&s.records.any{r->
                    r.report.optString("kind")=="anr"&&r.report.optString("package_name")==report.optString("package_name")&&
                    kotlin.math.abs(r.report.optLong("event_at_ms")-event)<=2_000})continue
            // No pruning unread reports or shortening a reviewed report's grace to fit new data.
            if(s.records.size>=cap){s.drops=(s.drops+1).coerceAtMost(1_000_000L);changed=true;continue}
            s.records+=Record(JSONObject(report.toString()))
            if(encoded(s).toByteArray().size>MAX_BYTES-MUTATION_RESERVE){s.records.removeAt(s.records.lastIndex);s.drops=(s.drops+1).coerceAtMost(1_000_000L);changed=true;continue}
            added++;changed=true
        }
        if(changed)persist(s)
        return added
    }
    private fun metadata(r:Record)=JSONObject().apply{
        listOf("id","kind","event_at_ms","captured_at_ms","package_name","signature","source").forEach{k->put(k,r.report.opt(k)?:JSONObject.NULL)}
        put("read_at_ms",r.deliveredAt?:JSONObject.NULL)
        put("reviewed_at_ms",r.marked?.wall?:JSONObject.NULL)
        put("delete_eligible_at_ms",r.marked?.wall?.let{if(it<=Long.MAX_VALUE-GRACE)it+GRACE else Long.MAX_VALUE}?:JSONObject.NULL)
        put("status",if(r.marked==null)"unreviewed" else "pending_deletion")
    }
    @Synchronized fun list(limit:Int,after:String?):JSONObject {
        require(after==null||idPattern.matches(after))
        val s=readState();if(prune(s,clock()))persist(s)
        val sorted=s.records.sortedWith(compareBy<Record>{it.report.getLong("event_at_ms")}.thenBy{it.report.getString("id")})
        val idx=if(after==null)0 else sorted.indexOfFirst{it.report.getString("id")==after}.let{require(it>=0);it+1}
        val page=sorted.drop(idx).take(limit.coerceIn(1,25))
        return JSONObject().put("reports",JSONArray(page.map(::metadata))).put("count",s.records.size)
            .put("unreviewed_count",s.records.count{it.marked==null})
            .put("capacity",cap).put("capacity_drops",s.drops).put("next_cursor",
                if(idx+page.size<sorted.size)page.last().report.getString("id") else JSONObject.NULL)
            .put("retention","Reviewed reports become deletion-eligible after 72 hours; unread reports are not evicted. Capacity drops new report attempts.")
    }
    /** Local UI only: one atomic read of the bounded archive, no paging race,
     * receipt issuance, read acknowledgment, or additional diagnostic capture. */
    @Synchronized fun localOverview():JSONObject {
        val s=readState();if(prune(s,clock()))persist(s)
        val sorted=s.records.sortedWith(compareByDescending<Record>{it.report.getLong("event_at_ms")}.thenBy{it.report.getString("id")})
        return JSONObject().put("reports",JSONArray(sorted.map(::metadata)))
            .put("count",s.records.size).put("capacity",cap).put("capacity_drops",s.drops)
            .put("unread_count",s.records.count{it.marked==null&&it.deliveredAt==null})
            .put("awaiting_review_count",s.records.count{it.marked==null&&it.deliveredAt!=null})
            .put("pending_deletion_count",s.records.count{it.marked!=null})
    }
    @Synchronized fun localDetail(id:String):JSONObject? {
        require(idPattern.matches(id))
        val s=readState();if(prune(s,clock()))persist(s)
        val r=s.records.firstOrNull{it.report.getString("id")==id}?:return null
        return metadata(r).put("evidence",JSONObject(r.report.toString()))
    }
    enum class LocalDeleteResult { DELETED, NOT_FOUND }
    /** Owner-confirmed local UI only. A validated identifier selects exactly one
     * record in the private archive; no filesystem path or shell operation.
     * A retired ID keeps an old log event from re-creating this report.
     * Deliberately do not prune unrelated records or mark a review receipt. */
    @Synchronized fun localDelete(id:String):LocalDeleteResult {
        require(idPattern.matches(id))
        val s=readState()
        val record=s.records.firstOrNull{it.report.getString("id")==id}
            ?:return LocalDeleteResult.NOT_FOUND
        retire(s,listOf(record))
        persist(s,verifyReadback=true)
        return LocalDeleteResult.DELETED
    }
    @Synchronized fun read(id:String,principal:String):Read{
        require(idPattern.matches(id)&&idPattern.matches(principal))
        val s=readState();if(prune(s,clock()))persist(s)
        val r=s.records.firstOrNull{it.report.getString("id")==id}?:return Read(JSONObject().put("status","not_found"),null)
        val body=metadata(r).put("evidence",JSONObject(r.report.toString()))
        if(r.marked!=null)return Read(body,null)
        val token=nonce();require(token.length in 32..100)
        val hash=IncidentEvidence.digest(token)
        // Receipt at the end, and only activate after successful full response write.
        body.put("review_receipt",token)
        return Read(body,Delivery(id,contentDigest(r.report),hash,principal))
    }
    @Synchronized fun delivered(d:Delivery){
        val s=readState();val now=clock()
        val r=s.records.firstOrNull{it.report.getString("id")==d.id}?:return
        if(r.marked!=null||contentDigest(r.report)!=d.digest)return
        r.receiptHash=d.hash;r.principalHash=d.principal;r.deliveredAt=now.wall
        persist(s)
    }
    @Synchronized fun acknowledge(id:String,receipt:String,principal:String):JSONObject{
        require(idPattern.matches(id)&&receipt.length in 32..100&&idPattern.matches(principal))
        val s=readState();val now=clock();if(prune(s,now))persist(s)
        val r=s.records.firstOrNull{it.report.getString("id")==id}?:return JSONObject().put("status","not_found")
        val h=IncidentEvidence.digest(receipt)
        if(r.receiptHash!=h||r.principalHash!=principal)return JSONObject().put("status","review_receipt_required")
        if(r.marked!=null)return metadata(r) // idempotent, no grace extension
        val delivered=r.deliveredAt?:return JSONObject().put("status","review_receipt_required")
        if(now.wall<delivered||now.wall-delivered>RECEIPT_TTL)return JSONObject().put("status","review_receipt_expired")
        r.marked=now;persist(s);return metadata(r)
    }
    @Synchronized fun clearOwned(){persist(State(cutoff=clock().wall.coerceAtLeast(0)))}
}
