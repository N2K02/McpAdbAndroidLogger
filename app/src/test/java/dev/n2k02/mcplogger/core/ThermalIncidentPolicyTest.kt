package dev.n2k02.mcplogger.core

import org.junit.Assert.*
import org.junit.Test

class ThermalIncidentPolicyTest {
    @Test fun severeEpisodeAndEscalation() {
        val p=ThermalIncidentPolicy
        assertNull(p.decide(0,2,0,1000))
        assertEquals(ThermalIncidentPolicy.Decision(3,true),p.decide(0,3,0,1000))
        assertNull(p.decide(3,3,1000,1001))
        assertEquals(ThermalIncidentPolicy.Decision(4,true),p.decide(3,4,1000,1001))
        assertNull(p.decide(4,3,1001,1002))
        assertEquals(ThermalIncidentPolicy.Decision(0,false),p.decide(4,2,1001,1003))
    }
    @Test fun cooldownAndClockRollbackFailClosed() {
        val p=ThermalIncidentPolicy
        assertNull(p.decide(0,3,1000,1001))
        assertNull(p.decide(0,3,1000,999))
        assertNull(p.decide(3,4,1000,999))
        assertEquals(ThermalIncidentPolicy.Decision(3,true),p.decide(0,3,1000,901000))
        assertNull(p.decide(0,7,0,1000))
        assertNull(p.decide(0,-1,0,1000))
        assertNull(p.decide(0,3,-1,1000))
    }
}
