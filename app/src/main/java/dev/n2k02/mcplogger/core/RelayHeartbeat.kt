package dev.n2k02.mcplogger.core

/**
 * When the phone renews its route at the Worker.
 *
 * Every renewal opens two new HTTPS connections, so it is the costliest thing this app does on
 * its own. It is needed only often enough to outlive the Worker's route, and sooner when
 * something changed: another network, a lost tunnel, a failed renewal or an open app screen.
 *
 * The caller asks once per [TICK_MS]. Times are elapsedRealtime, which also counts sleep, so a
 * phone that slept through the due time renews at its first tick after waking.
 */
internal class RelayHeartbeat(
    private val gate: QuickMcpTunnel.OfflineHeartbeatGate = QuickMcpTunnel.OfflineHeartbeatGate(),
) {
    private var networkChanged = false
    private var lastHealthy = false

    /** A different default network: the tunnel's connection belonged to the old one. */
    @Synchronized fun onNetworkChanged() { networkChanged = true; lastHealthy = false }

    /** [lastRenewedAt] is the last accepted renewal, 0 when the route is not known to be valid. */
    @Synchronized fun due(now: Long, lastRenewedAt: Long, routeTtlMs: Long, edgeConnected: Boolean,
                          screenOpen: Boolean, hasNetwork: Boolean): Boolean = when {
        // Nothing can be reached and nothing is wrong with the tunnel itself: do not retry or restart.
        !hasNetwork -> false
        !edgeConnected || networkChanged || lastRenewedAt <= 0L || now < lastRenewedAt -> true
        else -> now - lastRenewedAt >= intervalMs(routeTtlMs, screenOpen)
    }

    /** True when the tunnel must be restarted. After a network change one more miss is enough. */
    @Synchronized fun onResult(edgeHealthy: Boolean): Boolean {
        lastHealthy = edgeHealthy
        val moved = networkChanged
        networkChanged = false
        if (!edgeHealthy && moved) gate.onHeartbeat(false)
        return gate.onHeartbeat(edgeHealthy)
    }

    /** Piggyback only on a recently accepted healthy route, never during loss/backoff. */
    @Synchronized fun incidentScanAllowed(now:Long,lastRenewedAt:Long,ttl:Long,
        edgeConnected:Boolean,hasNetwork:Boolean):Boolean =
        lastHealthy&&!networkChanged&&edgeConnected&&hasNetwork&&lastRenewedAt>0&&
            now>=lastRenewedAt&&now-lastRenewedAt<routeTtlMs(ttl)

    companion object {
        const val TICK_MS = 60_000L
        const val NETWORK_SETTLE_MS = 5_000L
        /** Workers deployed before the route lifetime was announced keep a route this long. */
        const val DEFAULT_ROUTE_TTL_MS = 240_000L
        private const val MAX_ROUTE_TTL_MS = 60 * 60_000L
        private const val MAX_INTERVAL_MS = 10 * 60_000L

        /** Renews early enough that one failed attempt still leaves time for the next tick. */
        fun intervalMs(routeTtlMs: Long, screenOpen: Boolean): Long =
            if (screenOpen) TICK_MS
            else ((routeTtlMs - TICK_MS) / 2).coerceIn(TICK_MS, MAX_INTERVAL_MS)

        /** The Worker's own answer; anything missing or implausible means the old lifetime. */
        fun routeTtlMs(announced: Long): Long =
            announced.takeIf { it in DEFAULT_ROUTE_TTL_MS..MAX_ROUTE_TTL_MS } ?: DEFAULT_ROUTE_TTL_MS
    }
}

/** Tells a real change of the default network from Android's first report of it. */
internal class DefaultNetworkWatch {
    private var current: Long? = null
    private var seen = false
    @Volatile var available = true
        private set

    /** True when traffic now leaves through another network than before. */
    @Synchronized fun onAvailable(network: Long): Boolean {
        val changed = seen && current != network
        seen = true
        current = network
        available = true
        return changed
    }

    @Synchronized fun onLost(network: Long) {
        if (current != network) return
        current = null
        available = false
    }
}
