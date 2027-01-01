package dev.n2k02.mcplogger.core

import org.junit.Assert.*
import org.junit.Test

class RelayHeartbeatTest {
    private val minute = 60_000L
    private val newTtl = 30 * minute

    private fun RelayHeartbeat.due(now: Long, last: Long, ttl: Long = newTtl, edge: Boolean = true,
                                   open: Boolean = false, network: Boolean = true) =
        due(now, last, ttl, edge, open, network)

    /** Renewals over [hours], asked once a minute as the service does. */
    private fun renewals(hours: Int, ttl: Long, open: Boolean = false): List<Long> {
        val beat = RelayHeartbeat()
        val at = mutableListOf(minute)
        for (now in 2 * minute..hours * 60 * minute step minute)
            if (beat.due(now, at.last(), ttl, open = open)) { at += now; beat.onResult(true) }
        return at
    }

    @Test fun aHealthyPhoneRenewsSixTimesAnHourInsteadOfSixty() {
        assertEquals(60, renewals(1, newTtl, open = true).size)
        assertEquals(6, renewals(1, newTtl).size)
    }

    @Test fun theRouteNeverExpiresEvenWhenOneRenewalFails() {
        for (ttl in listOf(RelayHeartbeat.DEFAULT_ROUTE_TTL_MS, 10 * minute, newTtl)) {
            val gaps = renewals(6, ttl).zipWithNext { a, b -> b - a }
            assertTrue("ttl=$ttl gaps=${gaps.max()}", gaps.all { it + minute < ttl })
        }
    }

    @Test fun anOlderWorkerKeepsTheShortLifetime() {
        assertEquals(RelayHeartbeat.DEFAULT_ROUTE_TTL_MS, RelayHeartbeat.routeTtlMs(0L))
        assertEquals(RelayHeartbeat.DEFAULT_ROUTE_TTL_MS, RelayHeartbeat.routeTtlMs(-5L))
        assertEquals(RelayHeartbeat.DEFAULT_ROUTE_TTL_MS, RelayHeartbeat.routeTtlMs(Long.MAX_VALUE))
        assertEquals(newTtl, RelayHeartbeat.routeTtlMs(newTtl))
        assertEquals(90_000L, RelayHeartbeat.intervalMs(RelayHeartbeat.DEFAULT_ROUTE_TTL_MS, false))
        assertEquals(10 * minute, RelayHeartbeat.intervalMs(newTtl, false))
    }

    @Test fun problemsAreCheckedEveryMinuteAsBefore() {
        val beat = RelayHeartbeat()
        assertFalse(beat.due(2 * minute, minute))
        assertTrue(beat.due(2 * minute, minute, edge = false))
        assertTrue(beat.due(2 * minute, 0L)) // the last renewal was refused
        assertTrue(beat.due(2 * minute, minute, open = true))
        assertTrue(beat.due(minute, 2 * minute)) // never wait on a time from the future
    }

    @Test fun aSleepingPhoneRenewsAtItsFirstTickAfterwards() {
        assertTrue(RelayHeartbeat().due(3 * 60 * minute, minute))
    }

    @Test fun withoutANetworkNothingIsTriedOrRestarted() {
        val beat = RelayHeartbeat()
        assertFalse(beat.due(60 * minute, minute, network = false))
        assertFalse(beat.due(60 * minute, 0L, edge = false, network = false))
        assertTrue(beat.due(61 * minute, 0L, edge = false))
    }

    @Test fun anotherNetworkIsCheckedAtOnceAndRestartsSooner() {
        val beat = RelayHeartbeat()
        beat.onNetworkChanged()
        assertTrue(beat.due(minute + 5_000L, minute))
        assertFalse(beat.onResult(edgeHealthy = false))
        assertTrue(beat.onResult(edgeHealthy = false))
        // A tunnel that survived the change stays up, and the next problem needs three misses again.
        beat.onNetworkChanged()
        assertFalse(beat.onResult(edgeHealthy = true))
        assertFalse(beat.due(2 * minute, minute))
        assertFalse(beat.onResult(false)); assertFalse(beat.onResult(false)); assertTrue(beat.onResult(false))
    }

    @Test fun onlyARealNetworkChangeCounts() {
        val watch = DefaultNetworkWatch()
        assertFalse(watch.onAvailable(1L))
        assertFalse(watch.onAvailable(1L))
        assertTrue(watch.onAvailable(2L))
        watch.onLost(1L) // the old one going away later changes nothing
        assertTrue(watch.available)
        watch.onLost(2L)
        assertFalse(watch.available)
        assertTrue(watch.onAvailable(2L))
        assertTrue(watch.available)
    }
    @Test fun incidentScanRequiresAcceptedHealthyRouteAndStopsDuringBackoff(){
        val h=RelayHeartbeat()
        assertFalse(h.incidentScanAllowed(1000,900,240000,true,true))
        h.onResult(true)
        assertTrue(h.incidentScanAllowed(1000,900,240000,true,true))
        assertFalse(h.incidentScanAllowed(1000,900,240000,false,true))
        assertFalse(h.incidentScanAllowed(1000,900,240000,true,false))
        assertFalse(h.incidentScanAllowed(241000,900,240000,true,true))
        h.onResult(false)
        assertFalse(h.incidentScanAllowed(1000,900,240000,true,true))
        h.onResult(true);h.onNetworkChanged()
        assertFalse(h.incidentScanAllowed(1000,900,240000,true,true))
    }

}
