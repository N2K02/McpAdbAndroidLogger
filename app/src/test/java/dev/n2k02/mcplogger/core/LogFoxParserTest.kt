package dev.n2k02.mcplogger.core

import org.junit.Assert.*
import org.junit.Test

class LogFoxParserTest {
    @Test fun parsesEpochUidAndError() {
        val event = LogFoxParser.parse("1720012345.123 10234 1412 1413 E AndroidRuntime: FATAL EXCEPTION")
        assertNotNull(event)
        assertEquals("10234", event!!.uid)
        assertEquals(1720012345123L, event.epochMillis)
        assertEquals("AndroidRuntime", event.tag)
        assertTrue(LogFoxParser.isCrash(event))
    }
    @Test fun ignoresMalformedOrTruncatedLogcat() {
        assertNull(LogFoxParser.parse("no timestamp"))
        assertNull(LogFoxParser.parse(""))
        assertNull(LogFoxParser.parse("17200.broken 2 3 4 E Tag: invalid"))
    }
    @Test fun shortTagsLoseLogcatPaddingSoTagFiltersMatch() {
        // Rows as a Pixel 8 Pro on Android 17 prints them.
        val native = LogFoxParser.parse("        1798516494.957 10363  7502  7655 F libc    : " +
            "Fatal signal 6 (SIGABRT), code -6 (SI_TKILL) in tid 7655")!!
        assertEquals("libc", native.tag)
        val crashes = DiagnosticLogcat.parse(org.json.JSONObject("""{"profile":"crashes"}"""))
        assertEquals(listOf(native), DiagnosticLogcat.select(listOf(native), crashes))
        assertEquals("am_anr", LogFoxParser.parse(
            "1798516494.957  1000  1520  1600 I am_anr  : [0,1234,com.example.app,0,Input]")!!.tag)
    }
    @Test fun anrsCountAsCrashSignals() {
        assertTrue(LogFoxParser.isCrash(LogEvent(1, 1, "1", "2", "E", "ActivityManager", "ANR in app", "x")))
    }
}
