package dev.n2k02.mcplogger.core

internal data class ParsedLogSnapshot(val rows: List<LogEvent>, val nativeRows: Int)

/**
 * A single native call per bounded snapshot. Rust returns checked UTF-16 offsets,
 * never app data to disk/network. Kotlin keeps timestamps, LogEvent fields, crash
 * grouping, filters, redaction, permissions and cache policy unchanged.
 */
internal object NativeLogRows {
    // At small snapshot sizes JNI crossings can cost more than the regex.
    // Keep the lazy native path for large reads where the benchmark measured a gain.
    internal const val MIN_NATIVE_UNITS = 8192
    internal const val MAX_UNITS = 4 * 1024 * 1024
    private const val MAX_ROWS = 8192
    private const val STRIDE = 15
    // Lazy: no native load or extra allocation at app launch or idle.
    internal val available: Boolean by lazy {
        try {
            System.loadLibrary("n2k02_log_parser")
            true
        } catch (_: LinkageError) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    @JvmStatic private external fun thermalPeaksNative(rows: LongArray): LongArray?
    internal fun thermalPeaks(rows: LongArray): LongArray? {
        if (rows.size !in 2..4096 || rows.size % 2 != 0 || !available) return null
        return try {
            thermalPeaksNative(rows)?.takeIf { peaks ->
                peaks.size == 4 && peaks.all { it == 0L || Double.fromBits(it) in 0.1..180.0 }
            }
        } catch (_: LinkageError) { null }
    }

    @JvmStatic private external fun frameTrendNative(rows: LongArray, budget: Long): Int
    internal fun frameTrend(rows: LongArray, budget: Long): Int? {
        if (rows.size != 180 || !available) return null
        return try {
            frameTrendNative(rows, budget).takeIf { packed ->
                packed ushr 24 in 0..1 && (packed and 255) <= 30 &&
                    (packed ushr 8 and 255) <= 30 && (packed ushr 16 and 255) <= 30
            }
        } catch (_: LinkageError) { null }
    }

    @JvmStatic private external fun scan(input: String): IntArray?
    @JvmStatic private external fun incidentDueNative(rows:LongArray,wall:Long,elapsed:Long,boot:Long):IntArray?
    internal fun incidentDue(rows:LongArray,now:IncidentClock):IntArray? {
        if(rows.size>192||rows.size%3!=0||!available)return null
        val result=try{incidentDueNative(rows,now.wall,now.elapsed,now.boot)}catch(_:LinkageError){return null}
        return result?.takeIf{it.size==rows.size/3&&it.all{v->v in 0..1}}
    }
    @JvmStatic private external fun healthFlagsNative(values:LongArray):Int
    internal fun healthFlags(values:LongArray):Int? {
        if(values.size!=10||!available)return null
        return try { healthFlagsNative(values).takeIf{it in 0..15} } catch(_:LinkageError){null}
    }
    @JvmStatic private external fun crashTriageNative(keys:IntArray,times:LongArray,limit:Int):LongArray?

    /** Primitive identities and timestamps only; no user text or app identifiers cross JNI. */
    internal fun crashTriage(keys:IntArray,times:LongArray,limit:Int):LongArray? {
        if(times.size>200||keys.size!=times.size*2||limit !in 1..50||!available) return null
        return try { crashTriageNative(keys,times,limit) } catch (_:LinkageError){ null }
    }

    @JvmStatic private external fun incidentContextNative(keys:IntArray,times:LongArray):IntArray?
    internal fun incidentContext(keys:IntArray,times:LongArray):IntArray? {
        if(times.size>2000||keys.size!=times.size*2||!available)return null
        return try { incidentContextNative(keys,times) } catch (_:LinkageError){null}
    }
    internal val incidentContextConfirmed=java.util.concurrent.atomic.AtomicBoolean(false)

    @JvmStatic private external fun batteryAggregateNative(text:String,strict:Int):LongArray?
    internal fun batteryAggregate(text:String,strict:Boolean):LongArray? {
        if(text.length>524_288||(strict&&text.length>65_536)||!available)return null
        return try { batteryAggregateNative(text,if(strict)1 else 0) } catch (_:LinkageError){null}
    }

    @JvmStatic private external fun pressureReduceNative(rows:LongArray):LongArray?
    internal fun pressureReduce(rows:LongArray):LongArray? {
        if(rows.size>400||rows.size%4!=0||!available)return null
        return try { pressureReduceNative(rows) } catch (_:LinkageError){null}
    }

    @JvmStatic private external fun learnNoiseNative(rows:IntArray,shapes:IntArray,today:Int):IntArray?

    internal val noiseConfirmed = java.util.concurrent.atomic.AtomicBoolean(false)

    /** One batched update for a nontrivial local summary cache, never per row. */
    internal fun learnNoise(rows:IntArray,shapes:IntArray,today:Int):IntArray? {
        if(rows.size>900||rows.size%3!=0||shapes.size>512||today<0||!available)return null
        return try { learnNoiseNative(rows,shapes,today) } catch (_:LinkageError){ null }
    }

    fun parseOrNull(input: String): ParsedLogSnapshot? {
        if (input.length > MAX_UNITS || !available) return null
        val ranges = try { scan(input) } catch (_: LinkageError) { return null } ?: return null
        return decode(input, ranges)
    }

    /** Accept only complete, ordered line coverage; reject a malformed native result
     * as a whole instead of dropping rows or using an out-of-range substring. */
    internal fun decode(input: String, ranges: IntArray): ParsedLogSnapshot? {
        if (input.length > MAX_UNITS || ranges.isEmpty() || ranges.size % STRIDE != 0 ||
            ranges.size / STRIDE > MAX_ROWS) return null
        val rows = ArrayList<LogEvent>(ranges.size / STRIDE)
        var next = 0
        var fast = 0
        for (i in ranges.indices step STRIDE) {
            val start = ranges[i]
            val end = ranges[i + 1]
            if (start != next || end < start || end > input.length) return null
            // Kotlin's lineSequence() splits on CRLF, CR and LF. Preserve the
            // exact original row (including spaces) for the existing deduplicator.
            if (end == input.length) {
                if (i + STRIDE != ranges.size) return null
                next = end
            } else {
                next = when (input[end]) {
                    '\r' -> if (input.getOrNull(end + 1) == '\n') end + 2 else end + 1
                    '\n' -> end + 1
                    else -> return null
                }
                if (i + STRIDE == ranges.size) return null
            }
            val raw = input.substring(start, end)
            if (ranges[i + 2] == -1) {
                LogFoxParser.parse(raw)?.let(rows::add)
                continue
            }
            fun at(n: Int) = ranges[i + n]
            fun part(a: Int, b: Int) = input.substring(at(a), at(b))
            if (!(start <= at(2) && at(2) < at(3) && at(3) <= at(4) && at(4) < at(5) &&
                    at(5) <= at(6) && at(6) < at(7) && at(7) <= at(8) && at(8) < at(9) &&
                    at(9) <= at(10) && at(10) < at(11) && at(11) < at(12) && at(12) < at(13) &&
                    at(13) <= at(14) && at(14) <= end)) return null
            val level = input[at(10)]
            if (level !in "VDIWEF") return null
            // Keep Java/Kotlin floating-point conversion exactly as before, even
            // for long fractional timestamps; do not silently replace rounding.
            val time = part(2, 3).toDoubleOrNull() ?: return null
            rows += LogEvent(0, (time * 1000).toLong(), part(4, 5), part(6, 7), level.toString(),
                part(11, 12), part(13, 14), raw, tid = part(8, 9))
            fast++
        }
        if (next != input.length) return null
        return ParsedLogSnapshot(rows, fast)
    }
}
