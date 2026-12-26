package dev.n2k02.mcplogger.core

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class QuitLifecycleTest {
    @Test fun normalQuitDoesNotRestart() {
        val quit = QuitLifecycle()
        assertTrue(quit.requestOpen())
        quit.requestQuit()
        quit.beginServiceQuit()
        assertTrue(quit.quitting)
        assertFalse(quit.finishQuit())
        assertFalse(quit.quitting)
    }

    @Test fun reopeningDuringTeardownWaitsAndResumesExactlyOnce() {
        val quit = QuitLifecycle()
        quit.requestQuit()
        assertFalse(quit.requestOpen())
        // Delayed service delivery cannot discard the new open request.
        quit.beginServiceQuit()
        assertTrue(quit.finishQuit())
        assertFalse(quit.finishQuit())
        assertTrue(quit.requestOpen())
    }

    @Test fun secondQuitCancelsDeferredOpen() {
        val quit = QuitLifecycle()
        quit.requestQuit()
        assertFalse(quit.requestOpen())
        quit.requestQuit()
        assertFalse(quit.finishQuit())
    }

    @Test fun activityClosesAndRecordsIntentBeforeServiceDispatch() {
        val path = "app/src/main/java/dev/n2k02/mcplogger/MainActivity.kt"
        val s = listOf(File(path), File("../$path")).first { it.isFile }.readText()
            .substringAfter("onQuit = {")
        assertTrue(s.indexOf("setManuallyQuit(this, true)") in 0 until s.indexOf("setAction(LogMonitorService.QUIT)"))
        assertTrue(s.contains("finishAndRemoveTask()"))
    }
}
