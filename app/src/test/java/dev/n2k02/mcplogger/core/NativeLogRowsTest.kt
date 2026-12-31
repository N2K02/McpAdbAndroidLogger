package dev.n2k02.mcplogger.core

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.random.Random
import java.lang.management.ManagementFactory

class NativeLogRowsTest {
    private fun requireHost() {
        if (System.getenv("N2K02_VERIFY_RUST_HOST") == "1") assertTrue("JNI library not loaded", NativeLogRows.available)
        else assumeTrue("optional host JNI test; use the verified CI host build", NativeLogRows.available)
    }

    private fun reference(input: String) = LogFoxParser.parseSnapshotKotlin(input).rows
    private fun parity(input: String): ParsedLogSnapshot {
        val result = NativeLogRows.parseOrNull(input) ?: error("bounded native scan unexpectedly failed")
        assertEquals(reference(input), result.rows)
        return result
    }
    private fun row(i: Int, tag: String = "Synthetic", message: String = "entry $i") =
        "  1790000000.${(i % 1000).toString().padStart(3, '0')} 2000  42  43 E $tag    : $message  "

    @Test fun canonicalRowsAreActuallyParsedNatively() {
        requireHost()
        val rows = (0 until 2000).map { row(it, if (it % 7 == 0) "libc" else "Example") }
        val input = rows.joinToString("\n")
        val parsed = parity(input)
        assertEquals(2000, parsed.nativeRows)
        assertEquals(parsed, LogFoxParser.parseSnapshot(input))
    }

    @Test fun mixedUnicodeMalformedAndAllLineEndingsPreserveReference() {
        requireHost()
        val input = listOf("", "--------- beginning of main", row(1, "libc", "  fatal: example"),
            row(2, "tag", "é😀"), row(3, "tag", "line\u2028separator"), row(4, "tag", "\u0001"),
            row(5, ":fallback", "abc"), "1790000000.001 uid 2 3 E   :  x ",
            "1790000000000.12345678901 root 0 000  V spaced tag:msg", "1790000000.1\troot\t2\t3\tF\ttag:\tmsg",
            "\u20031790000000.0 1 2 3 I tag: unicode whitespace\u2003", "invalid", row(6, "tag", ""), "")
            .mapIndexed { i, s -> s + listOf("\r\n", "\r", "\n")[i % 3] }.joinToString("")
        val parsed = parity(input)
        assertTrue(parsed.nativeRows in 1 until parsed.rows.size)
    }

    @Test fun deterministicGeneratedRowsAndArbitraryMutationsMatch() {
        requireHost()
        val random = Random(8192)
        val samples = buildList {
            repeat(4000) { i ->
                val row = row(i, listOf("short", "spaced tag", "test:part", "漢字", "", ":weird")[random.nextInt(6)],
                    buildString { repeat(random.nextInt(40)) { append(random.nextInt(65536).toChar()) } })
                val mutated = if (i % 3 == 0) row.take(random.nextInt(row.length + 1)) else row
                add(mutated)
            }
        }
        parity(samples.joinToString("\r\n"))
    }

    @Test fun randomizedCanonicalAsciiGrammarMatchesReference() {
        requireHost()
        val random = Random(91273)
        fun ascii(n: Int) = buildString { repeat(n) { append(random.nextInt(32, 127).toChar()) } }
        val input = (0 until 3000).joinToString("\r\n") {
            val spaces = listOf(" ", "  ", "\t", " \t ")
            fun ws() = spaces.random(random)
            val timestamp = "1" + "0".repeat(random.nextInt(9, 13)) + "." + "7".repeat(random.nextInt(1, 23))
            val tag = "T" + ascii(random.nextInt(18))
            timestamp + ws() + "u${random.nextInt(100)}" + ws() + "001" + ws() + "2" + ws() +
                "VDIWEF".random(random) + ws() + tag + ":" + ascii(random.nextInt(100)) + ws()
        }
        assertEquals(3000, parity(input).nativeRows)
    }

    @Test fun oversizedSnapshotFallsBack() {
        requireHost()
        val tooMany = "\n".repeat(8192) + row(0)
        assertNull(NativeLogRows.parseOrNull(tooMany))
        assertEquals(reference(tooMany), LogFoxParser.parseSnapshot(tooMany).rows)
        val tooLarge = " ".repeat(NativeLogRows.MAX_UNITS + 1)
        assertNull(NativeLogRows.parseOrNull(tooLarge))
        assertEquals(reference(tooLarge), LogFoxParser.parseSnapshot(tooLarge).rows)
    }

    @Test fun malformedNativeResultIsRejectedAsAWhole() {
        assertNull(NativeLogRows.decode("x", intArrayOf(0)))
        assertNull(NativeLogRows.decode("a\nb", IntArray(15).apply { this[0] = 0; this[1] = 1; this[2] = -1 }))
        assertNull(NativeLogRows.decode("x", IntArray(15).apply { this[1] = 999; this[2] = -1 }))
        assertNull(NativeLogRows.decode("x", IntArray(15).apply { this[1] = 1; this[2] = Int.MAX_VALUE }))
    }

    @Test fun filtersCrashGroupingDedupAndExportStayIdentical() {
        requireHost()
        val input = (listOf(row(1, "AndroidRuntime", "FATAL EXCEPTION: main"),
            row(2, "AndroidRuntime", "Process: com.example.synthetic, PID: 42"),
            row(3, "AndroidRuntime", "java.lang.IllegalStateException: example"),
            row(4, "libc", "Fatal signal 6 (SIGABRT)"), row(5, "ActivityManager", "ANR in com.example.synthetic"),
            row(6, "Synthetic", "token=madeup secret=synthetic user=example@example.invalid")) +
            (7..18).map { row(it, "Synthetic", "SocketTimeoutException request $it") }).joinToString("\n")
        val old = reference(input)
        val new = parity(input).rows
        assertEquals(LogInsights.analyze(old), LogInsights.analyze(new))
        assertEquals(LogViewPolicy.select(old, LogViewFilter(crashesOnly = true), emptyMap(), 0),
            LogViewPolicy.select(new, LogViewFilter(crashesOnly = true), emptyMap(), 0))
        assertEquals(LogBuffer().add(old + old, "2000", "com.example.synthetic"),
            LogBuffer().add(new + new, "2000", "com.example.synthetic"))
        assertEquals(LogExportFormatter.export(old), LogExportFormatter.export(new))
        assertFalse(LogExportFormatter.export(new).contains("madeup"))
    }

    @Test fun smallSnapshotUsesKotlinWithoutChangingResults() {
        val input = row(0)
        assertEquals(ParsedLogSnapshot(reference(input), 0), LogFoxParser.parseSnapshot(input))
    }

    @Test fun publicSnapshotEntryStillWorksWithAnUnavailableLibrary() {
        val input = (0 until 200).joinToString("\n") { row(it) }
        val snapshot = LogFoxParser.parseSnapshot(input)
        assertEquals(reference(input), snapshot.rows)
        assertEquals(if (NativeLogRows.available) 200 else 0, snapshot.nativeRows)
    }

    private data class Sample(val wall: Long, val cpu: Long, val allocated: Long)

    @Test fun benchmarkSameInputWithParityWarmupAndAlternatingOrder() {
        requireHost()
        for (count in listOf(50, 500, 2000)) {
            val input = (0 until count).joinToString("\n") { i ->
                if (i % 17 == 0) row(i, "Locale", "é😀") else row(i, "Synthetic", "request $i completed: " + "x".repeat(40))
            }
            val expected = reference(input)
            val old = mutableListOf<Sample>()
            val new = mutableListOf<Sample>()
            val thread = ManagementFactory.getThreadMXBean()
            if (thread.isCurrentThreadCpuTimeSupported) thread.isThreadCpuTimeEnabled = true
            val heap = (thread as? com.sun.management.ThreadMXBean)?.takeIf { it.isThreadAllocatedMemorySupported }
            if (heap != null && !heap.isThreadAllocatedMemoryEnabled) heap.isThreadAllocatedMemoryEnabled = true
            val id = Thread.currentThread().id
            fun timed(action: () -> Unit): Sample {
                val beforeHeap = heap?.getThreadAllocatedBytes(id) ?: -1
                val beforeCpu = thread.currentThreadCpuTime
                val start = System.nanoTime()
                action()
                val elapsed = System.nanoTime() - start
                val cpu = thread.currentThreadCpuTime
                val allocated = heap?.getThreadAllocatedBytes(id) ?: -1
                return Sample(elapsed, if (beforeCpu < 0 || cpu < 0) -1 else cpu - beforeCpu,
                    if (beforeHeap < 0 || allocated < 0) -1 else allocated - beforeHeap)
            }
            repeat(72) { i ->
                var kotlinRows: List<LogEvent> = emptyList()
                var nativeRows: List<LogEvent> = emptyList()
                val k = { kotlinRows = reference(input) }
                val n = { nativeRows = NativeLogRows.parseOrNull(input)!!.rows }
                val oldSample: Sample
                val newSample: Sample
                if (i % 2 == 0) { oldSample = timed(k); newSample = timed(n) }
                else { newSample = timed(n); oldSample = timed(k) }
                assertEquals(expected, kotlinRows)
                assertEquals(expected, nativeRows)
                if (i >= 24) { old += oldSample; new += newSample }
            }
            fun median(samples: List<Sample>, value: (Sample) -> Long) = samples.map(value).sorted()[samples.size / 2]
            fun micros(nanos: Long) = if (nanos < 0) "unavailable" else (nanos / 1000).toString()
            println("Logger parser same-input JVM host rows=$count utf16=${input.length} " +
                "kotlinMedianUs=${micros(median(old, Sample::wall))} nativeMedianUs=${micros(median(new, Sample::wall))} " +
                "kotlinCpuUs=${micros(median(old, Sample::cpu))} nativeCpuUs=${micros(median(new, Sample::cpu))} " +
                "kotlinJvmAllocatedBytes=${median(old, Sample::allocated)} nativeJvmAllocatedBytes=${median(new, Sample::allocated)} " +
                "nativeScratchMaxBytes=${count * 15 * 4 + input.length * 2}")
            // Informational: machine/JIT scheduling varies; never gate on stopwatch speed.
        }
    }
}
