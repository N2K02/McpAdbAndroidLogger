package dev.n2k02.mcplogger.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class IncidentEvidenceTest {
    private val t=1_800_000_000_000L
    private fun row(offset:Long,tag:String,msg:String,pid:String="123",uid:String="10100")=
        LogEvent(offset,t+offset,uid,pid,"E",tag,msg,"private raw $msg")
    @Test fun groupsActualMarkersAndRetainsOnlySafeClassFrames(){
        val rows=listOf(row(1,"AndroidRuntime","FATAL EXCEPTION: main"),row(2,"AndroidRuntime","Process: com.example.app, PID: 123"),
            row(3,"AndroidRuntime","java.lang.IllegalStateException: token=secret123"),
            row(4,"AndroidRuntime","    at com.example.app.Main.run(Main.kt:42)"),
            row(5,"AndroidRuntime","java.lang.OutOfMemoryError: other process",pid="987"),
            row(6000,"AndroidRuntime","FATAL EXCEPTION: worker"),row(6001,"AndroidRuntime","Process: com.example.app, PID: 123"),
            row(6002,"AndroidRuntime","java.lang.NullPointerException: person@example.com"))
        val p=IncidentEvidence.collect(rows,mapOf("com.example.app" to "10100"),t+7000,"synthetic")
        assertEquals(2,p.size)
        assertEquals(setOf("java.lang.IllegalStateException","java.lang.NullPointerException"),p.map{it.getString("signature")}.toSet())
        assertEquals("com.example.app.Main.run:42",p.last().getJSONArray("app_frames").getString(0))
        var journal:String?=null
        val a=IncidentArchive({journal},{journal=it},{IncidentClock(t+7000,1000,1)})
        val durable=IncidentEvidence.collect(rows,mapOf("com.example.app" to "10100"),t+7000,"existing_logcat_read")
        assertEquals(2,a.append(durable))
        assertEquals(2,a.list(10,null).getInt("count"))
        val text=p.toString()
        assertFalse(text.contains("secret123"));assertFalse(text.contains("person@example.com"));assertFalse(text.contains("private raw"))
        assertFalse(text.contains("OutOfMemoryError"))
    }
    @Test fun unknownUidAndFakeTagNotAttributed(){
        val p=IncidentEvidence.collect(listOf(row(1,"Fake","FATAL EXCEPTION"),row(2,"AndroidRuntime","FATAL EXCEPTION: main",uid="999"),row(3,"AndroidRuntime","Process: com.example.app, PID: 123",uid="999")),
            mapOf("com.example.app" to "10100"),t+10,"synthetic")
        assertEquals(1,p.size);assertTrue(p.single().isNull("package_name"))
    }
    @Test fun AndroidNamedUidsAndNumericAliasesGroupWithoutFalseAttribution(){
        val rows=listOf(LogFoxParser.parse("1800000000.001 shell 123 123 E AndroidRuntime: FATAL EXCEPTION: main")!!,
            LogFoxParser.parse("1800000000.002 2000 123 123 E AndroidRuntime: java.lang.IllegalStateException: private")!!,
            row(10,"AndroidRuntime","FATAL EXCEPTION: main",uid="u0_a100"),
            row(11,"AndroidRuntime","Process: com.example.app, PID: 123",uid="10100"),
            row(12,"AndroidRuntime","java.lang.NullPointerException: private",uid="u0_a100"),
            row(30,"AndroidRuntime","FATAL EXCEPTION: main",uid="u0_i12"),
            row(31,"AndroidRuntime","Process: com.example.app, PID: 123",uid="u0_i12"),
            row(40,"ActivityManager","ANR in com.example.app",uid="system"),
            row(50,"AndroidRuntime","FATAL EXCEPTION: main",uid="untrusted-secret"))
        val p=IncidentEvidence.collect(rows,mapOf("com.example.app" to "10100"),t+60,"existing_logcat_read")
        assertEquals(4,p.size)
        assertTrue(p.last().isNull("package_name"))
        assertEquals("java.lang.IllegalStateException",p.last().getString("signature"))
        assertEquals("com.example.app",p[2].getString("package_name"))
        assertTrue(p[1].isNull("package_name"))
        assertEquals("com.example.app",p[0].getString("package_name"))
        assertEquals("110100",IncidentEvidence.uidIdentity("u1_a100"))
        assertEquals("0",IncidentEvidence.uidIdentity("root"))
        assertNull(IncidentEvidence.uidIdentity("u0_a12345"))
        var journal:String?=null
        val a=IncidentArchive({journal},{journal=it},{IncidentClock(t+60,100,1)})
        assertEquals(4,a.append(p))
        assertFalse(journal!!.contains("private"));assertFalse(journal!!.contains("u0_i12"))
    }
    @Test fun nativeAndAnrMarkersAndDuplicateAnr(){
        val p=IncidentEvidence.collect(listOf(row(1,"libc","Fatal signal 11 (SIGSEGV)"),
            row(10,"ActivityManager","ANR in com.example.app",uid="1000"),
            row(11,"am_anr","[0,123,com.example.app,0,private reason]",uid="1000")),mapOf("com.example.app" to "10100"),t+20,"synthetic")
        assertEquals(setOf("native_crash","anr"),p.map{it.getString("kind")}.toSet())
        assertEquals(2,p.size);assertFalse(p.toString().contains("private reason"))
    }
    @Test fun verifiedSystemAppObfuscatedFramesCauseChainAndSeparatePids(){
        val pkg="com.example.preinstalled"
        val rows=listOf(row(1,"AndroidRuntime","FATAL EXCEPTION: main"),
            row(2,"AndroidRuntime","Process: $pkg:worker, PID: 123"),
            row(3,"AndroidRuntime","java.lang.RuntimeException: private text"),
            row(4,"AndroidRuntime","Caused by: java.lang.IllegalStateException: private detail"),
            row(5,"AndroidRuntime","    at ab.cd(:$pkg@100@1.0-release:42)"),
            row(6,"AndroidRuntime","    at ab.ef(:com.example.other@100:99)"),
            row(7,"AndroidRuntime","java.lang.NullPointerException",pid="999"))
        val report=IncidentEvidence.collect(rows,mapOf(pkg to "10100"),t+10,"synthetic_fixture").single()
        assertEquals(pkg,report.getString("package_name"))
        assertEquals("ab.cd:42",report.getJSONArray("app_frames").getString(0))
        assertEquals(1,report.getJSONArray("app_frames").length())
        assertEquals("java.lang.IllegalStateException",report.getJSONArray("cause_classes").getString(1))
        assertFalse(report.toString().contains("private detail"))
        val triage=CrashTriageDiagnostics.summarize(rows,"",mapOf(pkg to "10100"))
        assertEquals(1,triage.getInt("event_count"))
        assertEquals(pkg,triage.getJSONArray("signatures").getJSONObject(0).getString("package_name"))
    }
    @Test fun nativeDebuggerStackMatchesVictimPidAndUidWithoutPrivatePaths(){
        val rows=listOf(row(1,"libc","Fatal signal 6 (SIGABRT)"),
            row(10,"DEBUG","pid: 123, tid: 123, name: worker  >>> com.example.app <<<",pid="900",uid="root"),
            row(11,"DEBUG","uid: 10100",pid="900",uid="root"),
            row(12,"DEBUG","    #00 pc 0000000000012345 /data/private/libexample.so (secret text)",pid="900",uid="root"),
            row(13,"DEBUG","Abort message: secret token",pid="900",uid="root"))
        val report=IncidentEvidence.collect(rows,mapOf("com.example.app" to "10100"),t+20,"synthetic_fixture").single()
        assertEquals("debugger_pid_uid_matches_package",report.getString("app_attribution"))
        assertEquals("libexample.so@0000000000012345",report.getJSONArray("native_frames").getString(0))
        assertFalse(report.toString().contains("private"));assertFalse(report.toString().contains("secret"))
        val bad=rows.map{if(it.message=="uid: 10100")row(11,"DEBUG","uid: 10101",pid="900",uid="root") else it}
        assertEquals(0,IncidentEvidence.collect(bad,mapOf("com.example.app" to "10100"),t+20,"synthetic_fixture").single().getJSONArray("native_frames").length())
        var journal:String?=null
        val archive=IncidentArchive({journal},{journal=it},{IncidentClock(t+20,100,1)})
        assertEquals(1,archive.append(listOf(report)))
    }
    @Test fun nearbyLogCountsAreBoundedAndNeverIncludeOtherProcessesOrRawMessages(){
        val rows=listOf(row(1,"Other","private warning"),row(2,"Other","other process",pid="999"),
            row(10,"AndroidRuntime","FATAL EXCEPTION: main"),row(12,"AndroidRuntime","java.lang.IllegalStateException: secret"),
            row(20_000,"Other","outside window"))
        val report=IncidentEvidence.collect(rows,mapOf("com.example.app" to "10100"),t+30_000,"synthetic_fixture").single()
        val counts=report.getJSONObject("related_logs")
        assertEquals(1,counts.getInt("before_rows"));assertEquals(1,counts.getInt("after_rows"))
        assertEquals(1,counts.getInt("before_warning_or_error_rows"))
        assertFalse(report.toString().contains("private warning"));assertFalse(report.toString().contains("secret"))
    }
    @Test fun plainLanguageNeverClaimsAProvenCause(){
        val report=JSONObject().put("kind","native_crash").put("package_name",JSONObject.NULL)
        assertEquals("Limited evidence · app not identified",IncidentPresentation.evidenceLabel(report))
        assertEquals("A low-level component stopped unexpectedly.",IncidentPresentation.summary("native_crash","signal_6"))
        report.put("package_name","com.example.app").put("native_frames",JSONArray(listOf("libexample.so@1234")))
        assertEquals("App and diagnostic stack saved",IncidentPresentation.evidenceLabel(report))
    }
    @Test fun healthOnlySelectedUidNoOtherAppOrRawSecrets(){
        val power=JSONArray().put(JSONObject().put("uid",10100).put("estimated_mah_since_charge",3.5).put("package_or_uid","com.example.app"))
            .put(JSONObject().put("uid",10500).put("estimated_mah_since_charge",42).put("package_or_uid","private.other.app"))
        val metrics=mapOf("get_battery_diagnostics" to JSONObject().put("estimated_power_since_charge",power),
            "get_cpu_usage" to JSONObject().put("processes",JSONArray().put(JSONObject().put("process","com.example.app").put("cpu_percent",12.0))))
        val h=IncidentEvidence.health("com.example.app","10100",true,t,t-100,metrics)
        assertEquals(3.5,h.getJSONObject("health").getDouble("app_estimated_mah_since_charge"),0.001)
        assertFalse(h.toString().contains("private.other.app"))
        var journal:String?=null
        val a=IncidentArchive({journal},{journal=it},{IncidentClock(t,1000,1)})
        assertEquals(1,a.append(listOf(h)))
        assertTrue(IncidentEvidence.health("com.example.app","10100",false,t,t-100,metrics).getJSONObject("health").isNull("app_estimated_mah_since_charge"))
    }
}
