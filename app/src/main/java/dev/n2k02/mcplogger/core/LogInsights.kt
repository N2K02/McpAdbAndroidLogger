package dev.n2k02.mcplogger.core

import java.util.Locale
import kotlin.math.ln

/**
 * Reads one manual search the way a person would: crashes first, then errors that repeat, skipping
 * noise this phone always makes. Runs on the phone over rows already in memory. It starts no
 * reading of its own, needs no network or model, and stores no log text.
 */
internal object LogInsights {
    enum class Kind { CRASH, NATIVE_CRASH, ANR, REPEATED }

    data class Finding(
        val kind: Kind, val title: String, val advice: String?, val count: Int,
        val lastAt: Long, val uid: String, /** What to put in the search box to see these rows. */ val query: String,
    )
    data class Report(val findings: List<Finding>, /** Shapes of repeated errors, to learn from. */ val shapes: Set<Int>)

    private const val MAX_FINDINGS = 4
    private const val REPEATED_ERRORS = 5
    private const val REPEATED_WARNINGS = 40
    private val CRITICAL_ERRORS = setOf("OutOfMemoryError","SecurityException","NoClassDefFoundError",
        "NoSuchMethodError","ForegroundServiceDidNotStartInTimeException")
    private val exception = Regex("""\b((?:[a-z_][\w$]*\.)+[A-Z][\w$]*(?:Exception|Error|Throwable))\b""")
    private val processLine = Regex("""Process:\s*([A-Za-z][\w.:]*)""")
    private val anr = Regex("""ANR in ([A-Za-z][\w.:]*)""")
    private val signal = Regex("""Fatal signal (\d{1,2}) \((SIG[A-Z]+)\)""")
    private val nativeName = Regex(""">>> ([A-Za-z][\w.:]*) <<<""")
    private val changing = Regex("""0x[0-9a-fA-F]+|\b[0-9a-fA-F]{8,}\b|\d+|"[^"]*"|'[^']*'""")

    fun analyze(events: List<LogEvent>, knownNoise: Set<Int> = emptySet()): Report {
        val failures = ArrayList<Finding>()
        events.forEachIndexed { i, event ->
            when {
                event.message.contains("FATAL EXCEPTION") -> {
                    // The next rows of the same process name it and its exception.
                    val block = events.subList(i, minOf(i + 40, events.size)).filter { it.pid == event.pid }.take(12)
                    val process = block.firstNotNullOfOrNull { processLine.find(it.message)?.groupValues?.get(1) }
                    val thrown = block.firstNotNullOfOrNull { exception.find(it.message)?.groupValues?.get(1) }
                    val name = thrown?.substringAfterLast('.') ?: "an unknown error"
                    failures += Finding(Kind.CRASH, (process ?: "An app") + " crashed with " + name,
                        advice(name, block.joinToString(" ") { it.message }), 1, event.epochMillis, event.uid,
                        thrown?.substringAfterLast('.') ?: "FATAL EXCEPTION")
                }
                signal.containsMatchIn(event.message) -> {
                    val match = signal.find(event.message)!!
                    val block = events.subList(i, minOf(i + 40, events.size))
                    val process = block.firstNotNullOfOrNull { nativeName.find(it.message)?.groupValues?.get(1) }
                    failures += Finding(Kind.NATIVE_CRASH,
                        (process ?: "An app") + " crashed in native code (" + match.groupValues[2] + ")",
                        if (match.groupValues[2] == "SIGABRT") "Native code stopped itself. The abort message just before this row says why."
                        else "Native code touched memory it should not. The backtrace names the library.",
                        1, event.epochMillis, event.uid, "Fatal signal")
                }
                anr.containsMatchIn(event.message) -> {
                    val process = anr.find(event.message)!!.groupValues[1]
                    failures += Finding(Kind.ANR, "$process stopped responding",
                        "Its main thread was busy too long. Slow work belongs off the main thread.",
                        1, event.epochMillis, event.uid, "ANR in $process")
                }
            }
        }
        val grouped = failures.groupBy { it.kind to it.title }.values.map { same ->
            same.maxBy { it.lastAt }.copy(count = same.size)
        }.sortedWith(compareBy<Finding> { it.kind }.thenByDescending { it.lastAt })

        val shapes = HashSet<Int>()
        val repeated = events.filter { it.level == "E" || it.level == "W" }
            .filterNot { it.tag == "AndroidRuntime" || it.tag == "DEBUG" }
            .groupBy { it.level to shape(it) }
            .mapNotNull { (key, rows) ->
                val error = key.first == "E"
                // Never learn or silence an actionable error simply because an
                // otherwise similar recurring shape is familiar.
                val actionable = rows.firstOrNull { row ->
                    val name = exception.find(row.message)?.groupValues?.get(1)?.substringAfterLast('.')
                    advice(name.orEmpty(),row.message) != null
                }
                val critical = actionable?.let { row ->
                    val name=exception.find(row.message)?.groupValues?.get(1)?.substringAfterLast('.')
                    error && (name in CRITICAL_ERRORS ||
                        row.message.contains("Permission Denial"))
                } == true
                if (!critical && rows.size < if (error) REPEATED_ERRORS else REPEATED_WARNINGS) return@mapNotNull null
                if (actionable == null) {
                    shapes += key.second
                    if (key.second in knownNoise) return@mapNotNull null
                }
                val last = actionable ?: rows.maxBy { it.epochMillis }
                val name = exception.find(last.message)?.groupValues?.get(1)?.substringAfterLast('.')
                (ln(1.0 + rows.size) * (if (error) 3.0 else 1.0) + if (actionable != null) 100.0 else 0.0) to Finding(Kind.REPEATED,
                    SensitiveLogRedactor.redact(last.tag).take(40) + (if(rows.size==1) " reports " else " keeps reporting ") +
                        (name ?: if (error) "the same error" else "the same warning"),
                    advice(name.orEmpty(), last.message), rows.size, last.epochMillis, last.uid, last.tag)
            }.sortedByDescending { it.first }.map { it.second }.distinctBy { it.title }
        return Report((grouped + repeated).take(MAX_FINDINGS), shapes)
    }

    /** The same message with its changing parts removed, as a number: no log text is kept. */
    internal fun shape(event: LogEvent): Int =
        (event.level + "|" + event.tag + "|" + changing.replace(event.message.take(200), "#")).lowercase(Locale.ROOT).hashCode()

    private fun advice(name: String, text: String): String? = when {
        name == "OutOfMemoryError" -> "The app ran out of memory, often from large images or lists kept too long."
        name == "ForegroundServiceStartNotAllowedException" || name == "BackgroundServiceStartNotAllowedException" ->
            "Android blocks starting this service from the background. Start it while the app is open, or use WorkManager."
        name == "ForegroundServiceDidNotStartInTimeException" ->
            "The service was started but did not call startForeground within a few seconds."
        name == "SecurityException" || text.contains("Permission Denial") -> "A permission is missing or was denied."
        name in setOf("ClassNotFoundException", "NoSuchMethodException", "NoSuchMethodError", "NoClassDefFoundError") ->
            "A class or method is missing. In a release build, code shrinking may have removed it."
        name == "NetworkOnMainThreadException" -> "Network work ran on the main thread."
        name in setOf("DeadObjectException", "DeadSystemException") -> "The process on the other side had already stopped."
        name in setOf("UnknownHostException", "SocketTimeoutException", "ConnectException") -> "The network or the server was not reachable."
        name == "ActivityNotFoundException" -> "No installed app can open that screen or link."
        name == "NullPointerException" -> "Something expected to exist was missing."
        else -> null
    }
}

/**
 * Learns which repeated messages are this phone's normal noise: a shape seen on three different days
 * is no longer worth a line. Only numbers and days are kept, never the messages.
 */
internal data class NoiseMemory(val days: Map<Int, Pair<Int, Int>> = emptyMap()) {
    private fun recent(last: Int, today: Int): Boolean = today.toLong() - last in 0..MAX_AGE_DAYS

    fun learn(shapes: Set<Int>, today: Int): NoiseMemory {
        if (days.size <= MAX_SHAPES && shapes.size <= 512 && (days.size >= 64 || shapes.size >= 64)) {
            val rows=IntArray(days.size*3)
            var offset=0
            for ((shape,seen) in days) { rows[offset++]=shape; rows[offset++]=seen.first; rows[offset++]=seen.second }
            val native=NativeLogRows.learnNoise(rows,shapes.toIntArray(),today)
            if(native!=null && native.size<=MAX_SHAPES*3 && native.size%3==0) {
                val parsed=LinkedHashMap<Int,Pair<Int,Int>>()
                for(i in native.indices step 3) {
                    if(native[i+1] !in 1..NOISE_DAYS || native[i+2]<0 ||
                        !recent(native[i+2],today) || parsed.containsKey(native[i])) return learnManaged(shapes,today)
                    parsed[native[i]]=native[i+1] to native[i+2]
                }
                NativeLogRows.noiseConfirmed.set(true)
                return NoiseMemory(parsed)
            }
        }
        return learnManaged(shapes,today)
    }

    internal fun learnManaged(shapes: Set<Int>, today: Int): NoiseMemory {
        if (today < 0) return NoiseMemory()
        val next = LinkedHashMap(days.filterValues { recent(it.second,today) })
        for (shape in shapes) {
            val (count, last) = next[shape] ?: (0 to -1)
            next.remove(shape)
            next[shape] = if (last == today) count to last else (count + 1).coerceAtMost(NOISE_DAYS) to today
        }
        while (next.size > MAX_SHAPES) next.remove(next.keys.first())
        return NoiseMemory(next)
    }

    /** Known before today and still recent. A backward wall date cannot hide rows. */
    fun noise(today: Int): Set<Int> = if(today<0) emptySet() else
        days.filterValues { it.first >= NOISE_DAYS && recent(it.second,today) }.keys

    fun encode(): String = "v2;" + days.entries.joinToString(";") { (shape, seen) -> "$shape,${seen.first},${seen.second}" }

    companion object {
        const val NOISE_DAYS = 3
        const val MAX_SHAPES = 300
        private const val MAX_AGE_DAYS = 21L
        // V1 hashes did not include severity. Drop that ambiguous cache rather
        // than reusing a warning hash to silence an error; there is no raw log data.
        fun decode(text: String?): NoiseMemory {
            if (text == null || !text.startsWith("v2;") || text.length > 32_000) return NoiseMemory()
            val parsed = LinkedHashMap<Int, Pair<Int,Int>>()
            for (row in text.substring(3).split(';')) {
                val p = row.split(',').map { it.toIntOrNull() }
                if (p.size != 3 || p.any { it == null }) continue
                val shape = p[0]!!
                val count = p[1]!!
                val day = p[2]!!
                if (count !in 1..NOISE_DAYS || day < 0) continue
                parsed.remove(shape)
                parsed[shape] = count to day
                if(parsed.size > MAX_SHAPES) parsed.remove(parsed.keys.first())
            }
            return NoiseMemory(parsed)
        }
    }
}
