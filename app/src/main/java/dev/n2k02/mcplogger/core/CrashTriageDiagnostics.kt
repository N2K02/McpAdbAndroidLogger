package dev.n2k02.mcplogger.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Snapshot-only triage; does not read Android's private dropbox, tombstone paths,
 * or unredacted crash dumps. All events are from the bounded MCP Logcat reader.
 * System-UID events are not attributed to arbitrary third-party applications.
 */
internal object CrashTriageDiagnostics {
    private data class Key(val kind:String,val signature:String,val uid:String,val pkg:String?)
    private data class Evidence(val event:LogEvent,val pkg:String?)
    private data class Aggregate(val key: Key, val count:Int,
        val first:Long, val last:Long, val tags:List<String>)
    internal val nativeConfirmed = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun key(evidence:Evidence):Key {
        val event=evidence.event
        val kind=when(event.tag){"AndroidRuntime"->"java_crash";"libc"->"native_crash";else->"anr"}
        return Key(kind,event.message,IncidentEvidence.uidIdentity(event.uid)?:event.uid.take(16),evidence.pkg)
    }

    private fun managed(evidence:List<Evidence>, limit:Int):List<Aggregate> =
        evidence.groupBy(::key).entries.sortedByDescending { it.value.size }.take(limit).map { (key, matched) ->
            Aggregate(key, matched.size, matched.minOf { it.event.epochMillis }, matched.maxOf { it.event.epochMillis },
                matched.map { SensitiveLogRedactor.redact(it.event.tag).take(80) }.distinct().take(4))
        }

    private fun native(evidence:List<Evidence>, limit:Int):List<Aggregate>? {
        if (evidence.isEmpty() || !NativeLogRows.available) return null
        val groupIds = LinkedHashMap<Key,Int>()
        val tagIds = LinkedHashMap<String,Int>()
        val redactedTags = HashMap<String,String>()
        val keys = IntArray(evidence.size*2)
        val times = LongArray(evidence.size)
        for ((index,item) in evidence.withIndex()) {
            val event=item.event
            keys[index*2] = groupIds.getOrPut(key(item)) { groupIds.size }
            val tag=redactedTags.getOrPut(event.tag) { SensitiveLogRedactor.redact(event.tag).take(80) }
            keys[index*2+1]=tagIds.getOrPut(tag){tagIds.size}
            times[index]=event.epochMillis
        }
        val raw=NativeLogRows.crashTriage(keys,times,limit) ?: return null
        if(raw.size!=minOf(limit,groupIds.size)*8) return null
        val groups=groupIds.keys.toList()
        val tags=tagIds.keys.toList()
        val seen=HashSet<Int>()
        var previousCount=evidence.size.toLong()
        var previousId=-1L
        val result=ArrayList<Aggregate>(raw.size/8)
        for(i in raw.indices step 8) {
            val id=raw[i]; val count=raw[i+1]; val first=raw[i+2]; val last=raw[i+3]
            if(id !in 0L until groups.size.toLong() || count !in 1L..previousCount ||
                (count==previousCount && id<=previousId) || first>last || !seen.add(id.toInt())) return null
            val sample=ArrayList<String>(4)
            var ended=false
            for(j in i+4 until i+8) {
                val tag=raw[j]
                if (tag == -1L) { ended=true; continue }
                if (ended || tag !in 0L until tags.size.toLong() || tags[tag.toInt()] in sample) return null
                sample.add(tags[tag.toInt()])
            }
            if(sample.isEmpty() || sample.size>count) return null
            result.add(Aggregate(groups[id.toInt()],count.toInt(),first,last,sample))
            previousCount=count
            previousId=id
        }
        if (nativeConfirmed.compareAndSet(false,true)) {
            // Constant marker only, never log a signature, UID, tag or payload.
            runCatching { android.util.Log.i("LoggerTriage","Crash triage aggregation: Rust") }
        }
        return result
    }

    internal fun summarize(events: List<LogEvent>, pkg: String,
        uids: Map<String, String>, limit: Int = 25, preferNative:Boolean=true): JSONObject {
        require(pkg.isBlank() || PerformanceDiagnostics.validPackage(pkg))
        val uid = if (pkg.isBlank()) null else uids[pkg]
        val allowed = if (pkg.isBlank()) events else if (uid == null) emptyList()
            else events.filter { IncidentEvidence.uidIdentity(it.uid) == uid }
        val reports=IncidentEvidence.collect(allowed,uids,allowed.maxOfOrNull{it.epochMillis}?:0,
            "existing_logcat_read",maxMarkers=200,maxAge=Long.MAX_VALUE)
        val markers=allowed.filter { e ->
            (e.tag=="AndroidRuntime"&&e.message.startsWith("FATAL EXCEPTION"))||
            (e.tag=="libc"&&e.message.contains("Fatal signal"))||
            e.tag=="am_anr"||e.tag=="ActivityManager"&&e.message.contains("ANR in ")
        }.associateBy { e ->
            val kind=when(e.tag){"AndroidRuntime"->"java_crash";"libc"->"native_crash";else->"anr"}
            IncidentEvidence.digest("$kind|${e.epochMillis}|${IncidentEvidence.uidIdentity(e.uid)}|${e.pid}")
        }
        val evidence=reports.asReversed().mapNotNull { r ->
            val marker=markers[r.getString("id")]?:return@mapNotNull null
            if(pkg.isNotBlank()&&r.optString("package_name")!=pkg)return@mapNotNull null
            Evidence(marker.copy(message=r.getString("signature")),r.optString("package_name").takeUnless{it.isBlank()||it=="null"})
        }
        val cap=limit.coerceIn(1,50)
        val groups=(if(preferNative) native(evidence,cap) else null) ?: managed(evidence,cap)
        val rows = JSONArray()
        for ((key, count, first, last, tags) in groups) {
            val (kind, signature, eventUid, eventPackage) = key
            rows.put(JSONObject().put("type", kind)
                .put("signature", signature)
                .put("uid", eventUid)
                .put("package_name",eventPackage?:JSONObject.NULL)
                .put("count", count)
                .put("first_seen_ms", first)
                .put("last_seen_ms", last)
                .put("sample_tags", JSONArray(tags)))
        }
        return JSONObject().put("status", when {
            pkg.isNotBlank() && uid == null -> "package_uid_unavailable"
            evidence.isEmpty() -> "insufficient_evidence"
            else -> "events_detected"
        }).put("package_name", pkg)
            .put("source", "android_crash_buffer_and_freeze_rows")
            .put("event_count", evidence.size)
            .put("signatures", rows)
            .put("sampled_event_limit", 1800)
            .put("coverage", "Crashes for as long as Android's crash buffer holds them, also from " +
                "earlier days, until a restart or a cleared Logcat. Freezes only while their rows last. " +
                "App filters use verified UID and omit system-UID events even if they mention the package.")
            .put("notes", "Counts distinct bounded incident markers, not stack trace lines. Absence of matches does not prove " +
                "the app has not crashed. Raw stack traces, device paths and event messages are omitted.")
    }
}
