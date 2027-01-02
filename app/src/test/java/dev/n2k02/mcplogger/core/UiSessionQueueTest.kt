package dev.n2k02.mcplogger.core

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors

class UiSessionQueueTest {
    private var clock = 0L
    private val queue = UiSessionQueue { clock }
    private fun request(n: Int, owner: String = "agent") =
        queue.request(owner, "synthetic-job-$n", "com.example.app$n")

    @Test fun fifoAcrossAgentsAndIdempotentRetry() {
        val a = request(1)
        val b = request(2, "other")
        val c = request(3)
        assertEquals("active", a.status)
        assertEquals(1, b.position)
        assertEquals(2, c.position)
        assertEquals(b, request(2, "other"))
        assertEquals("not_found_or_expired", queue.status("agent", b.sessionId!!).status)
        assertEquals("not_found_or_expired", queue.end("other", a.sessionId!!).status)
        assertEquals("ended", queue.end("agent", a.sessionId!!).status)
        assertEquals("active", queue.status("other", b.sessionId!!).status)
        assertEquals(1, queue.status("agent", c.sessionId!!).position)
        queue.end("other", b.sessionId!!)
        assertEquals("active", queue.status("agent", c.sessionId!!).status)
    }

    @Test fun cancellationExpiryAndQueueBound() {
        val a = request(1)
        val b = request(2)
        assertEquals("cancelled", queue.end("agent", b.sessionId!!).status)
        val next = request(3)
        repeat(UiSessionQueue.MAX_WAITING - 1) { request(10 + it) }
        assertEquals("queue_full", request(99).status)
        clock += UiSessionQueue.IDLE_MS
        assertEquals("not_found_or_expired", queue.status("agent", a.sessionId!!).status)
        assertEquals("active", queue.status("agent", next.sessionId!!).status)
        queue.clear()
        assertEquals("not_found_or_expired", queue.status("agent", next.sessionId!!).status)
    }

    @Test fun expiredOrCancelledActionPinsLaneUntilActualCompletion() {
        val a = request(1)
        val b = request(2)
        val entered = CountDownLatch(1)
        val leave = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val action = pool.submit {
                queue.withActive("agent", a.sessionId!!, a.packageName!!) {
                    entered.countDown()
                    check(leave.await(5, TimeUnit.SECONDS))
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            clock += UiSessionQueue.IDLE_MS
            assertEquals("ending", queue.status("agent", a.sessionId!!).status)
            assertEquals("queued", queue.status("agent", b.sessionId!!).status)
            assertTrue(runCatching { queue.withActive("agent", b.sessionId!!, b.packageName!!) {} }.isFailure)
            leave.countDown()
            action.get(5, TimeUnit.SECONDS)
            assertEquals("active", queue.status("agent", b.sessionId!!).status)
        } finally {
            leave.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun deploymentAndUiNeverOverlap() {
        assertTrue(queue.tryMaintenance())
        val a=request(1)
        val b=request(2)
        assertEquals("queued",a.status)
        assertEquals(2,b.position)
        queue.releaseMaintenance()
        assertEquals("active",queue.status("agent",a.sessionId!!).status)
        assertFalse(queue.tryMaintenance())
        queue.end("agent",a.sessionId!!)
        assertFalse(queue.tryMaintenance())
        queue.end("agent",b.sessionId!!)
        assertTrue(queue.tryMaintenance())
        queue.clear()
        assertFalse(queue.tryMaintenance())
        queue.releaseMaintenance()
    }
    @Test fun maintenanceTicketPreservesArrivalOrderAndCannotStarve() {
        val first=request(1)
        val second=request(2)
        assertFalse(queue.tryMaintenance())
        val third=request(3)
        assertEquals(3,third.position)
        queue.end("agent",first.sessionId!!)
        assertEquals("active",queue.status("agent",second.sessionId!!).status)
        queue.end("agent",second.sessionId!!)
        assertEquals("queued",queue.status("agent",third.sessionId!!).status)
        assertTrue(queue.tryMaintenance())
        assertEquals("queued",queue.status("agent",third.sessionId!!).status)
        queue.releaseMaintenance()
        assertEquals("active",queue.status("agent",third.sessionId!!).status)
    }
    @Test fun cancelledMaintenanceDoesNotBlockWaitingSessions() {
        val first=request(1)
        assertFalse(queue.tryMaintenance())
        val second=request(2)
        queue.end("agent",first.sessionId!!)
        assertEquals("queued",queue.status("agent",second.sessionId!!).status)
        queue.cancelMaintenanceRequest()
        assertEquals("active",queue.status("agent",second.sessionId!!).status)
    }
    @Test fun scopeAndExceptionRelease() {
        val a = request(1)
        assertTrue(runCatching { queue.withActive("other", a.sessionId!!, a.packageName!!) {} }.isFailure)
        assertTrue(runCatching { queue.withActive("agent", a.sessionId!!, "com.example.other") {} }.isFailure)
        assertTrue(runCatching { queue.withActive("agent", a.sessionId!!, a.packageName!!) { error("test") } }.isFailure)
        assertEquals("ok", queue.withActive("agent", a.sessionId!!, a.packageName!!) { "ok" })
    }
}
