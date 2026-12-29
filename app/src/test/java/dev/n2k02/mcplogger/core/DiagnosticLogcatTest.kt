package dev.n2k02.mcplogger.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DiagnosticLogcatTest {
    private fun event(id: Long, tag: String, level: String, pid: String = "123") =
        LogEvent(id, 1_700_000_000_000, "2000", pid, level, tag, "message", "")

    @Test fun bareTagsAndExplicitPrioritiesAreBothSafe() {
        val options = DiagnosticLogcat.parse(JSONObject("""{"tags":["scrcpy","AudioRecord:W"]}"""))
        assertEquals(listOf("scrcpy" to "V", "AudioRecord" to "W"), options.tags)
        assertTrue(DiagnosticLogcat.captureCommand(options).contains("scrcpy:V"))
        for (tag in listOf("scrcpy;id", "scrcpy:", "scrcpy:V:W", "*", "scrcpy V")) {
            assertThrows(IllegalArgumentException::class.java) {
                DiagnosticLogcat.parse(JSONObject().put("tags", org.json.JSONArray(listOf(tag))))
            }
        }
        assertTrue(DiagnosticLogcat.parse(JSONObject("""{"profile":"vrec"}""")).tags.contains("scrcpy" to "I"))
    }

    @Test fun audioProfileMatchesPriorityAndTag() {
        val options = DiagnosticLogcat.parse(JSONObject("""{"profile":"audio"}"""))
        val events = listOf(event(1, "AudioFlinger", "D"),
            event(2, "AudioFlinger", "W"),
            event(3, "AndroidRuntime", "E"),
            event(4, "Other", "F"))
        assertEquals(listOf(2L, 3L),
            DiagnosticLogcat.select(events, options).map { it.id })
        assertTrue(options.argv().contains("AudioFlinger:W"))
        assertEquals("*:S", options.argv().last())
    }

    @Test fun deviceObservedAudioAndThermalTagsHaveBoundedPresets() {
        val audio = DiagnosticLogcat.parse(JSONObject("""{"profile":"audio"}"""))
        assertTrue(audio.tags.contains("StHal" to "I"))
        assertTrue(audio.tags.contains("BTAudioSessionAidl" to "D"))
        assertTrue(audio.tags.size <= 48)
        val battery = DiagnosticLogcat.parse(JSONObject("""{"profile":"battery"}"""))
        assertTrue(battery.tags.contains("pixel-thermal" to "I"))
        assertTrue(battery.tags.size <= 48)
        val log = LogEvent(17L, 1_700_000_000_000L, "1000", "111",
            "I", "pixel-thermal", "VIRTUAL-SKIN:39", "")
        assertEquals(listOf(17L), DiagnosticLogcat.select(listOf(log), battery).map { it.id })
    }

    @Test fun rejectsCommandInjectionAndUnboundedModes() {
        for (payload in listOf(
            """{"tags":["AudioFlinger:W;id"]}""",
            """{"tags":["*:V"]}""",
            """{"tags":["AudioFlinger:Q"]}""",
            """{"buffers":["all;rm"]}""",
            """{"format":"raw;id"}""",
            """{"mode":"stream"}""",
            """{"pid":-1}""",
            """{"profile":"unknown"}"""
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                DiagnosticLogcat.parse(JSONObject(payload))
            }
        }
    }

    @Test fun snapshotArgvNeverIncludesShellOrClear() {
        val options = DiagnosticLogcat.parse(JSONObject(
            """{"tags":["SEQ-Audio:V"],"buffers":["main","crash"],
                "format":"time","pid":123}"""))
        assertEquals(listOf("logcat", "-d", "-v", "time", "-b", "main",
            "-b", "crash", "--pid", "123", "-s", "SEQ-Audio:V", "*:S"),
            options.argv())
        assertFalse(options.argv().contains("-c"))
    }

    @Test fun nativeCapturePreservesParserFormatAndBounds() {
        val options = DiagnosticLogcat.parse(JSONObject(
            """{"profile":"audio","buffers":["main","crash"],"pid":123}"""))
        val command = DiagnosticLogcat.captureCommand(options)
        assertTrue(command.contains("logcat -b main -b crash"))
        assertTrue(command.contains("-v uid -v epoch -d"))
        // "-t" would count lines before the tag filter and hide almost every matching row.
        assertFalse(command.contains("-t 2000"))
        assertTrue(command.endsWith(" | tail -n 2000"))
        assertTrue(command.contains("--pid 123"))
        assertTrue(command.contains("AudioFlinger:W"))
        assertFalse(command.contains(" -c"))
        assertFalse(command.contains(";"))
    }

    @Test fun crashToolsReadTheCrashBufferNotTheLatestMixedLines() {
        for (tool in listOf("get_crashes", "get_anrs", "get_crash_triage")) {
            val options = DiagnosticLogcat.parseFor(tool, JSONObject())
            val command = DiagnosticLogcat.captureCommand(options)
            assertTrue(tool, options.crashHistory)
            assertTrue(command.endsWith("logcat -b crash -v uid -v epoch -d -t 1500"))
            assertTrue(command.contains("ActivityManager:E am_anr:I *:S | tail -n 300"))
            assertFalse(command.contains("-b main"))
            assertFalse(command.contains(" -c"))
        }
        // Both parts together fit the cache of 2,000 rows, so no crash row is pushed out.
        val chosen = DiagnosticLogcat.parseFor("get_crashes", JSONObject("""{"buffers":["main"]}"""))
        assertFalse(chosen.crashHistory)
        assertFalse(DiagnosticLogcat.parseFor("get_live_logs", JSONObject()).crashHistory)
    }

    @Test fun onlyCrashReadsKeepRowsFromEarlierDays() {
        fun keeps(tool: String, args: String) =
            DiagnosticLogcat.keepsEarlierDays(DiagnosticLogcat.parseFor(tool, JSONObject(args)))
        assertTrue(keeps("get_crash_triage", "{}"))
        assertTrue(keeps("get_live_logs", """{"buffers":["crash"]}"""))
        assertFalse(keeps("get_live_logs", "{}"))
        assertFalse(keeps("get_live_logs", """{"buffers":["main","crash"]}"""))
        assertFalse(DiagnosticLogcat.keepsEarlierDays(null))
    }

    @Test fun aReadForOneAppSearchesTheWholeBufferByItsVerifiedUid() {
        val uids = mapOf("com.example.app" to "10427", "com.example.odd" to "1;id")
        fun command(args: String) = DiagnosticLogcat.captureCommand(
            DiagnosticLogcat.parseFor("get_live_logs", JSONObject(args), uids))
        val one = command("""{"package_name":"com.example.app"}""")
        assertEquals("logcat -b main -b system -b crash -v uid -v epoch -d" +
            " | grep -E '^ *[0-9.]+ +10427 ' | tail -n 2000", one)
        val row = Regex("^ *[0-9.]+ +10427 ")
        assertTrue(row.containsMatchIn("        1798521061.013 10427  4043  4043 I PBar: ready"))
        assertFalse(row.containsMatchIn("        1798521061.013  1000 10427  4043 I App: 10427 "))
        // Without a verified UID the read stays the ordinary bounded one.
        for (other in listOf("com.example.missing", "com.example.odd"))
            assertTrue(command("""{"package_name":"$other"}""").endsWith("-d -t 2000"))
        assertThrows(IllegalArgumentException::class.java) {
            DiagnosticLogcat.captureCommand(
                DiagnosticLogcat.parse(JSONObject()).copy(uid = "1;id"))
        }
    }

    @Test fun sinceAndPidFiltersAreCombined() {
        val options = DiagnosticLogcat.parse(JSONObject(
            """{"since":1700000000000,"pid":123}"""))
        assertEquals(listOf(1L), DiagnosticLogcat.select(
            listOf(event(1, "App", "I"), event(2, "App", "I", "456")),
            options).map { it.id })
    }
}
