package dev.n2k02.mcplogger.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PressureDiagnosticsTest {
    @Test fun directCountersKeepRollingAveragesAndValidateRanges(){
        val r=PressureDiagnostics.parseProc("some avg10=1.00 avg60=2.00 avg300=3.00 total=123\nfull avg10=101 avg60=0 avg300=0 total=9")
        assertEquals(1,r.length())
        assertEquals(2.0,r.getJSONObject("some").getDouble("avg60_percent"),0.001)
        assertEquals("permission_denied",PressureDiagnostics.procStatus("Permission denied",JSONObject()))
    }

    @Test fun nanosecondCountersYieldMeasuredWindowNotFakeRollingAverage(){
        val r=PressureDiagnostics.parseTrace("""
            "name","track_id","ts","value"
            "psi.mem.some",2,1000000000,4000000000
            "psi.mem.some",2,2000000000,4100000000
            "psi.cpu.some",3,1000000000,8000000000
            "psi.cpu.some",3,2000000000,8000000000
            "psi.io.full",4,1000000000,1000
            "psi.io.full",4,2000000000,20001000
        """.trimIndent())
        val mem=r.getJSONObject("memory").getJSONObject("some")
        assertEquals(10.0,mem.getDouble("window_stall_percent"),0.001)
        assertEquals(100000.0,mem.getDouble("window_stall_microseconds"),0.001)
        assertEquals(4100000.0,mem.getDouble("total_stall_microseconds"),0.001)
        assertFalse(mem.has("avg10_percent"))
        assertEquals(0.0,r.getJSONObject("cpu").getJSONObject("some").getDouble("window_stall_percent"),0.001)
        assertEquals(2.0,r.getJSONObject("io").getJSONObject("full").getDouble("window_stall_percent"),0.001)
        assertFalse(PressureDiagnostics.complete(r))
    }

    @Test fun rejectsCounterResetDuplicateTrackAndImpossibleRate(){
        val r=PressureDiagnostics.parseTrace("""
            psi.mem.some,1,1000000000,300
            psi.mem.some,1,2000000000,200
            psi.cpu.some,2,1000000000,0
            psi.cpu.some,3,2000000000,0
            psi.io.some,4,1000000000,0
            psi.io.some,4,2000000000,2000000000
            psi.io.full,5,1000000000,NaN
            fake.track,6,2000000000,50
        """.trimIndent())
        assertEquals(0,r.length())
    }

    @Test fun mergePrefersDirectPerMetricAndKeepsPartialFallback(){
        val d=JSONObject().put("memory",PressureDiagnostics.parseProc("some avg10=1 avg60=2 avg300=3 total=123"))
        val t=PressureDiagnostics.parseTrace("psi.mem.some,1,1000000000,0\npsi.mem.some,1,2000000000,100000000\npsi.mem.full,2,1000000000,0\npsi.mem.full,2,2000000000,10000000")
        val all=PressureDiagnostics.merge(d,t)
        val memory=all.getJSONObject("memory")
        assertEquals("procfs",memory.getJSONObject("some").getString("source"))
        assertEquals("perfetto_sys_stats",memory.getJSONObject("full").getString("source"))
        assertEquals(0,all.getJSONObject("cpu").length())
        val report=JSONObject().put("pressure",all)
        assertEquals(JSONObject.NULL,PressureDiagnostics.healthWindowPercent(report,"memory","some"))
        assertEquals(1.0,PressureDiagnostics.healthWindowPercent(report,"memory","full"))
    }

    @Test fun systemCpuFullIsNeverTreatedAsMeaningfulPressure(){
        val trace=PressureDiagnostics.parseTrace("psi.cpu.full,1,1000000000,0\npsi.cpu.full,1,2000000000,0")
        assertEquals(0,trace.length())
        val d=JSONObject().put("cpu",PressureDiagnostics.parseProc("full avg10=0 avg60=0 avg300=0 total=0"))
        assertFalse(PressureDiagnostics.merge(d,trace).getJSONObject("cpu").has("full"))
    }

    @Test fun memorySectionsRemainIndependent(){
        val r=DeviceDiagnostics.parseMemory("MemTotal: 10000 kB\nMemAvailable: 5000 kB\n__MCP_PSI__\nPermission denied\n__MCP_PSI_CPU__\nsome avg10=1 avg60=2 avg300=3 total=5\n__MCP_PSI_IO__\nNo such file")
        assertEquals("permission_denied",r.getString("psi_status"))
        assertEquals("ok",r.getJSONObject("direct_psi_status").getString("cpu"))
        assertEquals("not_supported",r.getJSONObject("direct_psi_status").getString("io"))
        assertEquals(0,r.getJSONObject("psi").length())
    }

    @Test fun lmkEvidenceDoesNotExposeMessagesOrAssumeNoKills(){
        val event=LogEvent(1,1000,"1000","7","I","lmkd","Kill synthetic process","")
        val r=PressureDiagnostics.lmkEvidence(listOf(event,event,event.copy(tag="Other")))
        assertEquals(1,r.getInt("matched_kill_log_rows"))
        assertFalse(r.toString().contains("synthetic process"))
        assertEquals("no_matching_rows_in_snapshot",PressureDiagnostics.lmkEvidence(emptyList()).getString("status"))
    }
}
