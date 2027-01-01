package dev.n2k02.mcplogger.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Snapshot-only triage; does not read Android's private dropbox, tombstone paths,
 * or unredacted crash dumps. All events are from the bounded MCP Logcat reader.
 * System-UID events are not attributed to arbitrary third-party applications.
 */
internal object CrashTriageDiagnostics {
    private val exception = Regex("""\b([A-Za-z_$][\w$]*(?:\.[A-Za-z_$][\w$]*)*(?:Exception|Error))\b""")
    private val signal = Regex("""(?i)\b(?:fatal signal|signal)\s+(\d{1,2})\b""")
    private val crashTag = Regex("""(?i)(?:AndroidRuntime|DEBUG|libc|crash)""")
    private val anrTag = Regex("""(?i)(?:am_anr|ActivityManager)""")

    private fun failure(event: LogEvent): Boolean {
        val msg = event.message
        return event.tag == "am_anr" ||
            msg.contains("FATAL EXCEPTION", true) ||
            msg.contains("Fatal signal", true) ||
            msg.contains("ANR in ", true) ||
            (event.level in listOf("E", "F") && (
                crashTag.containsMatchIn(event.tag) && exception.containsMatchIn(msg) ||
                    anrTag.containsMatchIn(event.tag) && msg.contains("not responding", true)))
    }

    private fun signature(event: LogEvent): Pair<String, String> {
        val msg = event.message
        return when {
            event.tag == "am_anr" ||
                msg.contains("ANR in ", true) || msg.contains("not responding", true) ->
                "anr" to "application_not_responding"
            signal.containsMatchIn(msg) -> "native_crash" to
                ("signal_" + (signal.find(msg)?.groupValues?.get(1) ?: "unknown"))
            msg.contains("FATAL EXCEPTION", true) -> "java_crash" to
                (exception.find(msg)?.groupValues?.get(1)?.take(100) ?: "fatal_exception")
            exception.containsMatchIn(msg) -> "java_crash" to
                (exception.find(msg)?.groupValues?.get(1)?.take(100) ?: "exception")
            else -> "crash" to "unclassified_crash"
        }
    }

    private data class Aggregate(val key: Triple<String,String,String>, val count:Int,
        val first:Long, val last:Long, val tags:List<String>)
    internal val nativeConfirmed = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun key(event:LogEvent):Triple<String,String,String> {
        val (kind, signature) = signature(event)
        return Triple(kind, signature, event.uid.take(16))
    }

    private fun managed(evidence:List<LogEvent>, limit:Int):List<Aggregate> =
        evidence.groupBy(::key).entries.sortedByDescending { it.value.size }.take(limit).map { (key, matched) ->
            Aggregate(key, matched.size, matched.minOf { it.epochMillis }, matched.maxOf { it.epochMillis },
                matched.map { SensitiveLogRedactor.redact(it.tag).take(80) }.distinct().take(4))
        }

    private fun native(evidence:List<LogEvent>, limit:Int):List<Aggregate>? {
        if (evidence.isEmpty() || !NativeLogRows.available) return null
        val groupIds = LinkedHashMap<Triple<String,String,String>,Int>()
        val tagIds = LinkedHashMap<String,Int>()
        val redactedTags = HashMap<String,String>()
        val keys = IntArray(evidence.size*2)
        val times = LongArray(evidence.size)
        for ((index,event) in evidence.withIndex()) {
            keys[index*2] = groupIds.getOrPut(key(event)) { groupIds.size }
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
            else events.filter { it.uid == uid }
        val evidence = allowed.filter(::failure).takeLast(200)
        val cap=limit.coerceIn(1,50)
        val groups=(if(preferNative) native(evidence,cap) else null) ?: managed(evidence,cap)
        val rows = JSONArray()
        for ((key, count, first, last, tags) in groups) {
            val (kind, signature, eventUid) = key
            rows.put(JSONObject().put("type", kind)
                .put("signature", signature)
                .put("uid", eventUid)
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
            .put("notes", "Grouped signatures are heuristic. Absence of matches does not prove " +
                "the app has not crashed. Raw stack traces, device paths and event messages are omitted.")
    }
}
