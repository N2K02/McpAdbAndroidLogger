package dev.n2k02.mcplogger.core

import java.util.UUID

/** One in-memory FIFO UI lane per phone. A reservation is not screen/input authorization.
 * No sleeping workers or timers: expiry and promotion occur at the next request.
 * An in-flight operation pins the lane until its actual completion, even after expiry or cancellation.
 */
internal class UiSessionQueue(private val now: () -> Long) {
    data class View(val status: String, val sessionId: String? = null,
        val packageName: String? = null, val position: Int? = null)
    private data class Job(val owner: String, val requestId: String, val pkg: String,
        val id: String, val queuedAt: Long, val sequence: Long, var started: Long? = null,
        var last: Long = queuedAt, var busy: Boolean = false, var cancelled: Boolean = false)

    private val waiting = ArrayDeque<Job>()
    private var active: Job? = null
    private var maintenance = false
    private var nextSequence = 0L
    private var maintenanceTicket: Long? = null

    private fun expired(j: Job, t: Long): Boolean =
        j.started?.let { t - it >= MAX_SESSION_MS || t - j.last >= IDLE_MS }
            ?: (t - j.queuedAt >= MAX_WAIT_MS)

    private fun advance(t: Long) {
        waiting.removeAll { expired(it, t) }
        active?.let {
            if (expired(it, t) || it.cancelled) {
                it.cancelled = true
                if (!it.busy) active = null
            }
        }
        if (!maintenance && active == null && waiting.isNotEmpty() &&
            (maintenanceTicket == null || waiting.first().sequence < maintenanceTicket!!)) {
            active = waiting.removeFirst().apply { started = t; last = t }
        }
    }

    private fun view(j: Job): View = if (j === active)
        View(if (j.cancelled) "ending" else "active", j.id, j.pkg, 0)
    else View("queued", j.id, j.pkg, waiting.indexOf(j) + 1 +
        if (maintenanceTicket?.let { it < j.sequence } == true) 1 else 0)

    @Synchronized fun request(owner: String, requestId: String, pkg: String): View {
        val t = now()
        advance(t)
        val previous = active?.takeIf { it.owner == owner && it.requestId == requestId }
            ?: waiting.firstOrNull { it.owner == owner && it.requestId == requestId }
        if (previous != null) {
            if (previous.pkg != pkg) return View("request_conflict")
            return view(previous)
        }
        if (waiting.size >= MAX_WAITING) return View("queue_full")
        val job = Job(owner, requestId, pkg, UUID.randomUUID().toString(), t, nextSequence++)
        waiting.addLast(job)
        advance(t)
        return view(job)
    }

    @Synchronized fun status(owner: String, id: String): View {
        val t = now()
        advance(t)
        val job = active?.takeIf { it.owner == owner && it.id == id }
            ?: waiting.firstOrNull { it.owner == owner && it.id == id }
            ?: return View("not_found_or_expired")
        if (job === active && !job.cancelled) job.last = t
        return view(job)
    }

    @Synchronized fun end(owner: String, id: String): View {
        val t = now()
        advance(t)
        val job = active?.takeIf { it.owner == owner && it.id == id }
            ?: waiting.firstOrNull { it.owner == owner && it.id == id }
            ?: return View("not_found_or_expired")
        if (job === active) {
            job.cancelled = true
            advance(t)
            return View(if (job.busy) "ending" else "ended", job.id, job.pkg)
        }
        waiting.remove(job)
        return View("cancelled", job.id, job.pkg)
    }

    /** Future platform actions must execute inside this guard, with independent authorization.
     * Concurrent actions, including those with the same session ID, are rejected.
     */
    fun <T> withActive(owner: String, id: String, pkg: String, operation: () -> T): T {
        val job = synchronized(this) {
            val t = now()
            advance(t)
            val j = active
            check(j != null && j.owner == owner && j.id == id && j.pkg == pkg &&
                !j.cancelled && !j.busy) { "ui_session_not_available" }
            j.busy = true
            j.last = t
            j
        }
        try {
            return operation()
        } finally {
            synchronized(this) {
                job.busy = false
                val t = now()
                // Check hard/idle expiry before renewing. Never release during an action.
                advance(t)
                if (active === job && !job.cancelled) job.last = t
            }
        }
    }

    @Synchronized fun tryMaintenance(): Boolean {
        if (maintenance) return false
        if (maintenanceTicket == null) maintenanceTicket = nextSequence++
        advance(now())
        if (active != null || waiting.firstOrNull()?.let { it.sequence < maintenanceTicket!! } == true) return false
        maintenanceTicket = null
        maintenance = true
        return true
    }
    @Synchronized fun releaseMaintenance() {
        maintenance = false
        maintenanceTicket = null
        advance(now())
    }
    @Synchronized fun cancelMaintenanceRequest() {
        maintenanceTicket = null
        advance(now())
    }
    @Synchronized fun canAct(owner: String, id: String, pkg: String): Boolean {
        advance(now())
        return active?.let { it.owner == owner && it.id == id && it.pkg == pkg && it.busy && !it.cancelled } == true
    }

    @Synchronized fun clear() {
        waiting.clear()
        active?.cancelled = true
        advance(now())
    }

    companion object {
        const val MAX_WAITING = 16
        const val IDLE_MS = 120_000L
        const val MAX_SESSION_MS = 900_000L
        const val MAX_WAIT_MS = 1_200_000L
    }
}

internal object UiAutomationLane {
    val queue = UiSessionQueue { android.os.SystemClock.elapsedRealtime() }
}
