package dev.n2k02.mcplogger.core

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LogInsightsTest {
    private var at = 0L
    private fun row(level: String, tag: String, message: String, pid: String = "10") =
        LogEvent(++at, at, "10100", pid, level, tag, message, "raw $message")

    private fun crash(pid: String = "77", error: String = "java.lang.IllegalStateException: boom") = listOf(
        row("E", "AndroidRuntime", "FATAL EXCEPTION: main", pid),
        row("I", "Other", "unrelated java.lang.SecurityException: x", "5"),
        row("E", "AndroidRuntime", "Process: com.example.app, PID: $pid", pid),
        row("E", "AndroidRuntime", error, pid))

    @Test fun crashNamesTheAppAndItsOwnException() {
        val finding = LogInsights.analyze(crash() + crash()).findings.single()
        assertEquals(LogInsights.Kind.CRASH, finding.kind)
        assertEquals("com.example.app crashed with IllegalStateException", finding.title)
        assertEquals(2, finding.count)
        assertEquals("IllegalStateException", finding.query)
    }

    @Test fun nativeCrashesAndFreezesAreFoundAndCrashesComeFirst() {
        val rows = List(9) { row("E", "Camera", "frame $it dropped") } +
            row("E", "ActivityManager", "ANR in com.slow.app (com.slow.app/.Main)") +
            row("F", "libc", "Fatal signal 11 (SIGSEGV), code 1, fault addr 0x0 in tid 5") +
            row("F", "DEBUG", "pid: 5, tid: 5, name: x  >>> com.native.app <<<") + crash()
        val found = LogInsights.analyze(rows).findings
        assertEquals(listOf(LogInsights.Kind.CRASH, LogInsights.Kind.NATIVE_CRASH, LogInsights.Kind.ANR,
            LogInsights.Kind.REPEATED), found.map { it.kind })
        assertEquals("com.native.app crashed in native code (SIGSEGV)", found[1].title)
        assertEquals("com.slow.app stopped responding", found[2].title)
        assertEquals(9, found[3].count)
    }

    @Test fun quietLogsAndFewErrorsSayNothing() {
        assertTrue(LogInsights.analyze(emptyList()).findings.isEmpty())
        val rows = List(200) { row("I", "Chatty", "tick $it") } + List(4) { row("E", "Rare", "failed $it") } +
            List(39) { row("W", "Warn", "slow $it") }
        assertTrue(LogInsights.analyze(rows).findings.isEmpty())
    }

    @Test fun changingNumbersDoNotHideARepeatedError() {
        assertEquals(LogInsights.shape(row("E", "A", "id 12 at 0xff \"x\"")), LogInsights.shape(row("E", "A", "id 9 at 0x1 \"y\"")))
        assertNotEquals(LogInsights.shape(row("E", "A", "one")), LogInsights.shape(row("E", "B", "one")))
    }

    @Test fun noiseSeenOnThreeDaysIsSkippedButNewProblemsAndCrashesStay() {
        val noise = List(20) { row("E", "Modem", "retry $it") }
        val shapes = LogInsights.analyze(noise).shapes
        var memory = NoiseMemory()
        repeat(5) { memory = memory.learn(shapes, 1) }
        assertTrue("One busy day is not normal yet", memory.noise(1).isEmpty())
        memory = memory.learn(shapes, 2).learn(shapes, 3)
        assertEquals(shapes, memory.noise(3))
        val rows = noise + List(6) { row("E", "Player", "stalled $it") } + crash()
        assertEquals(listOf("com.example.app crashed with IllegalStateException", "Player keeps reporting the same error"),
            LogInsights.analyze(rows, memory.noise(3)).findings.map { it.title })
    }

    @Test fun memoryIsBoundedAndSurvivesStorage() {
        val full = (1..400).fold(NoiseMemory()) { m, shape -> m.learn(setOf(shape), 1) }
        assertEquals(NoiseMemory.MAX_SHAPES, full.days.size)
        assertTrue(400 in full.days && 1 !in full.days)
        assertEquals(full, NoiseMemory.decode(full.encode()))
        for (bad in listOf(null, "", "x", "1,2", "1,9,1")) assertEquals(NoiseMemory(), NoiseMemory.decode(bad))
    }

    @Test fun adviceIsPlainAndSecretsStayOut() {
        val advice = LogInsights.analyze(crash(error = "java.lang.OutOfMemoryError: Failed to allocate")).findings.single().advice
        assertTrue(advice!!.contains("ran out of memory"))
        val finding = LogInsights.analyze(List(6) { row("E", "Login", "token=abc$it") }).findings.single()
        assertFalse((finding.title + finding.advice + finding.query).contains("abc"))
    }

    @Test fun summaryReadsNothingByItselfAndStoresNoText() {
        fun code(path: String) = listOf(File("src/main/java/dev/n2k02/mcplogger/$path"),
            File("app/src/main/java/dev/n2k02/mcplogger/$path")).first { it.isFile }.readText()
        for (path in listOf("core/LogInsights.kt", "SmartLogSummary.kt")) {
            for (banned in listOf("AdbTransport", "readOnDemand", "java.net", "startForegroundService"))
                assertFalse("$path uses $banned", code(path).contains(banned))
        }
    }
    @Test fun staleOrBackwardDateDoesNotSilenceAndCacheIsBoundedOnDecode() {
        val shapes=setOf(7)
        val memory=NoiseMemory().learn(shapes,1).learn(shapes,2).learn(shapes,3)
        assertEquals(shapes,memory.noise(24))
        assertTrue(memory.noise(25).isEmpty())
        assertTrue(memory.noise(2).isEmpty())
        assertTrue(memory.learn(shapes,25).noise(25).isEmpty())
        assertTrue(memory.learn(shapes,2).noise(2).isEmpty())
        assertEquals(NoiseMemory.MAX_SHAPES,NoiseMemory.decode("v2;"+(1..400).joinToString(";"){"$it,3,9"}).days.size)
        assertEquals(NoiseMemory(),NoiseMemory.decode("7,3,2026365"))
    }

    @Test fun actionableErrorCannotBeLearnedOrSuppressedAndSeverityIsDistinct() {
        val rows=List(6){row("E","Service","java.lang.SecurityException: permission denied")}
        val noise=rows.map{LogInsights.shape(it)}.toSet()
        val report=LogInsights.analyze(rows,noise)
        assertTrue(report.shapes.isEmpty())
        assertTrue(report.findings.single().advice!!.contains("permission"))
        assertNotEquals(LogInsights.shape(row("W","Service","retry 1")),LogInsights.shape(row("E","Service","retry 1")))
        val single=LogInsights.analyze(listOf(row("E","Memory","java.lang.OutOfMemoryError: failed")),emptySet())
        assertEquals("Memory reports OutOfMemoryError",single.findings.single().title)
    }

    @Test fun nativeBatchedNoiseMatchesManagedOrderAndExpiry() {
        if(java.lang.Boolean.getBoolean("n2k02.native.required")) assertTrue(NativeLogRows.available)
        val rng=kotlin.random.Random(910)
        var state=NoiseMemory().learnManaged((0..250).toSet(),10)
        var today=10
        repeat(1000) {
            today=(today+rng.nextInt(-2,25)).coerceAtLeast(0)
            val shapes=List(rng.nextInt(20,400)){rng.nextInt(500)}.toSet()
            val expected=state.learnManaged(shapes,today)
            val actual=state.learn(shapes,today)
            assertEquals(expected.encode(),actual.encode())
            state=actual
        }
        if(NativeLogRows.available) assertTrue(NativeLogRows.noiseConfirmed.get())
    }

}
