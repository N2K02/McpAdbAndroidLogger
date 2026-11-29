package dev.n2k02.mcplogger.shizuku

import org.junit.Assert.*
import org.junit.Test

class ShizukuShellLifecycleTest {
    @Test fun destroyStopsAllOwnedChildrenAndRejectsNewCommands() {
        val stopped = mutableListOf<String>()
        val life = ShizukuShellLifecycle<String> { stopped.add(it) }
        val done = life.start { "done" }
        life.start { "running-a" }
        life.start { "running-b" }
        life.finish(done)
        life.destroy()
        life.destroy()
        life.finish("running-a")
        assertEquals(listOf("done", "running-a", "running-b"), stopped)
        assertThrows(IllegalStateException::class.java) { life.start { "never" } }
    }

    @Test fun oneFailedCleanupDoesNotPreventRemainingCleanup() {
        val stopped = mutableListOf<String>()
        val life = ShizukuShellLifecycle<String> {
            if (it == "broken") error("already gone")
            stopped.add(it)
        }
        life.start { "broken" }
        life.start { "healthy" }
        life.destroy()
        assertEquals(listOf("healthy"), stopped)
    }

    @Test fun serviceImplementsRequiredShizukuDestroyTransaction() {
        val p = "app/src/main/java/dev/n2k02/mcplogger/shizuku/ShizukuShellService.kt"
        val source = listOf(java.io.File(p), java.io.File("../" + p)).first { it.isFile }.readText()
        assertTrue(source.contains("TRANSACTION_DESTROY = 16777115"))
        assertTrue(source.contains("lifecycle.destroy()"))
        assertTrue(source.contains("exitProcess(0)"))
    }
}
