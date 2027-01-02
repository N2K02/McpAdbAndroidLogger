package dev.n2k02.mcplogger.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AdvancedOnDemandDiagnosticsTest {
    private fun event(id: Long, uid: String, tag: String, level: String,
                      message: String) = LogEvent(id, 1794000000000L + id,
        uid, "123", level, tag, message, "")

    @Test fun triageGroupsValidatedUidEventsWithoutRawStackTraces() {
        val events = listOf(
            event(1, "10123", "AndroidRuntime", "E",
                "FATAL EXCEPTION: java.lang.IllegalStateException secret token"),
            event(2, "10123", "AndroidRuntime", "E",
                "java.lang.IllegalStateException stack at /data/user/private"),
            event(3, "10123", "ActivityManager", "E", "ANR in com.example.app"),
            event(4, "1000", "ActivityManager", "E", "ANR in com.example.app"),
            event(5, "10124", "AndroidRuntime", "E", "FATAL EXCEPTION"))
        val r = CrashTriageDiagnostics.summarize(events, "com.example.app",
            mapOf("com.example.app" to "10123"))
        assertEquals("events_detected", r.getString("status"))
        assertEquals(2, r.getInt("event_count"))
        val body = r.toString()
        assertFalse(body.contains("secret token"))
        assertFalse(body.contains("/data/user/private"))
        assertFalse(body.contains("10124"))
        assertFalse(body.contains("\"uid\":\"1000\""))
        assertTrue(r.getJSONArray("signatures").length() > 0)
    }

    @Test fun fullPackageInventoryKeepsPickerSeparateAndHandlesUnavailableFullList(){
        val (thirdParty,all)=PackageListParser.inventory("package:com.example.app uid:10100\n__MCP_ALL_PACKAGES__\npackage:com.example.system uid:10101\npackage:com.example.app uid:10100")
        assertEquals(setOf("com.example.app"),thirdParty.keys)
        assertEquals(setOf("com.example.app","com.example.system"),all.keys)
        val (fallback,known)=PackageListParser.inventory("package:com.example.app uid:10100\n__MCP_ALL_PACKAGES__\nPermission denied")
        assertEquals(fallback,known)
    }
    @Test fun triageFailsClosedForUnverifiedPackageAndEmptyBuffers() {
        val events = listOf(event(1, "1000", "ActivityManager", "E",
            "ANR in com.example.app"))
        val missing = CrashTriageDiagnostics.summarize(events, "com.example.app",
            emptyMap())
        assertEquals("package_uid_unavailable", missing.getString("status"))
        assertEquals(0, missing.getInt("event_count"))
        val none = CrashTriageDiagnostics.summarize(emptyList(), "", emptyMap())
        assertEquals("insufficient_evidence", none.getString("status"))
        assertThrows(IllegalArgumentException::class.java) {
            CrashTriageDiagnostics.summarize(events, "com.example;id", emptyMap())
        }
    }

    @Test fun triageFindsNativeCrashesAndFreezeRecordsFromEarlierDays() {
        val native = event(1, "10363", "libc", "F",
            "Fatal signal 6 (SIGABRT), code -6 (SI_TKILL) in tid 7655")
        val freeze = event(2, "1000", "am_anr", "I", "[0,1234,com.example.app,0,Input]")
        val events = listOf(native.copy(epochMillis = native.epochMillis - 3 * 86_400_000L), freeze)
        val all = CrashTriageDiagnostics.summarize(events, "", emptyMap())
        assertEquals(2, all.getInt("event_count"))
        assertTrue(all.toString().contains("signal_6"))
        assertTrue(all.toString().contains("application_not_responding"))
        val one = CrashTriageDiagnostics.summarize(events, "com.example.music",
            mapOf("com.example.music" to "10363"))
        assertEquals("events_detected", one.getString("status"))
        assertEquals(1, one.getInt("event_count"))
    }

    @Test fun nativeCrashTriageMatchesManagedGroupsAcrossSyntheticSnapshots() {
        if(System.getenv("N2K02_VERIFY_RUST_HOST")=="1") assertTrue(NativeLogRows.available)
        val rng=kotlin.random.Random(1723)
        val packages=mapOf("com.example.app" to "10123")
        repeat(100){ run ->
            val events=List(rng.nextInt(1,600)){ i ->
                val uid=listOf("10123","1000","unknown","10124").random(rng)
                val tags=listOf("AndroidRuntime","DEBUG","crash","libc","am_anr","ActivityManager","Other")
                val messages=listOf("FATAL EXCEPTION", "java.lang.IllegalStateException private fixture",
                    "Fatal signal 6 SIGABRT", "not responding", "ANR in com.example.synthetic",
                    "java.lang.NullPointerException", "ordinary row")
                event(rng.nextLong(10000),uid,tags.random(rng),"E",messages.random(rng))
            }
            val pkg=if(run%2==0) "" else "com.example.app"
            val limit=rng.nextInt(1,51)
            assertEquals(CrashTriageDiagnostics.summarize(events,pkg,packages,limit,false).toString(),
                CrashTriageDiagnostics.summarize(events,pkg,packages,limit).toString())
        }
        if(System.getenv("N2K02_VERIFY_RUST_HOST")=="1") assertTrue(CrashTriageDiagnostics.nativeConfirmed.get())
    }

    @Test fun numericNativeTriageRejectsMalformedDimensionsAndIds() {
        if(!NativeLogRows.available) return
        assertNull(NativeLogRows.crashTriage(intArrayOf(0,0),longArrayOf(),1))
        assertNull(NativeLogRows.crashTriage(intArrayOf(-1,0),longArrayOf(1),1))
        assertNull(NativeLogRows.crashTriage(intArrayOf(0,1),longArrayOf(1),1))
        assertArrayEquals(longArrayOf(0,2,10,20,0,-1,-1,-1),
            NativeLogRows.crashTriage(intArrayOf(0,0,0,0),longArrayOf(20,10),1))
    }

    @Test fun compareNativeAndManagedTriageEndToEndWithoutClaimingPhoneGains() {
        if(!NativeLogRows.available) return
        val events=List(1800){i->event(i.toLong(), "10123","AndroidRuntime","E",
            if(i%3==0) "FATAL EXCEPTION: main" else "java.lang.IllegalStateException synthetic fixture")}
        val expected=CrashTriageDiagnostics.summarize(events,"",emptyMap(),25,false).toString()
        val old=mutableListOf<Long>(); val new=mutableListOf<Long>()
        repeat(32){i->
            fun run(native:Boolean) {
                val start=System.nanoTime()
                val actual=CrashTriageDiagnostics.summarize(events,"",emptyMap(),25,native).toString()
                val elapsed=System.nanoTime()-start
                assertEquals(expected,actual)
                if(i>=8) (if(native)new else old).add(elapsed)
            }
            run(i%2==0); run(i%2!=0)
        }
        println("Synthetic host crash triage median managed="+old.sorted()[old.size/2]+
            "ns native="+new.sorted()[new.size/2]+"ns (includes JVM matching/JSON, no physical phone claim)")
    }

    @Test fun capabilityListDoesNotAssumeDumpsysPrivileges() {
        val r = OnDemandSystemDiagnostics.parseCapabilities("""
            Currently running services:
              activity
              audio
              jobscheduler
              thermalservice
        """.trimIndent())
        assertEquals("ok", r.getString("status"))
        assertEquals("service_listed_readability_unverified",
            r.getJSONObject("services").getString("audio_state"))
        assertEquals("not_listed",
            r.getJSONObject("services").getString("surfaceflinger"))
        assertFalse(r.toString().contains("Currently running services"))
        val unavailable = OnDemandSystemDiagnostics.parseCapabilities(
            "Permission denied")
        assertEquals("unavailable", unavailable.getString("status"))
    }

    @Test fun structuredAudioAndJobsAreHintsNotFalseVerdicts() {
        val audio = OnDemandSystemDiagnostics.parseAudio("com.example.app",
            "focus_gain for com.example.app\nrecording=true com.example.app")
        assertEquals("unknown", audio.getString("focus_state"))
        assertTrue(audio.getJSONArray("audio_evidence").toString()
            .contains("recording_started_mentioned"))
        val jobs = OnDemandSystemDiagnostics.parseJobs("com.example.app",
            "JobStatus{123 com.example.app}\nquota exhausted\n" +
            "unsatisfied connectivity constraint")
        assertEquals("unknown", jobs.getString("quota_state"))
        assertTrue(jobs.getJSONArray("restriction_evidence").toString()
            .contains("quota_mentioned"))
        assertTrue(jobs.getJSONArray("restriction_evidence").toString()
            .contains("unsatisfied_connectivity"))
    }

    @Test fun toolsAreAdvertisedAndDispatchOnlyWhenExplicitlyRequested() {
        val catalog = LocalMcpProtocol.execute(JSONObject(
            """{"jsonrpc":"2.0","method":"tools/list","id":1}"""))!!
            .getJSONObject("result").getJSONArray("tools")
        assertEquals(LocalMcpProtocol.builtInToolNames().size, catalog.length())
        val names = (0 until catalog.length()).map {
            catalog.getJSONObject(it).getString("name")
        }
        assertTrue("get_crash_triage" in names)
        assertTrue("get_device_capabilities" in names)

        var captures = 0
        val crashCall = JSONObject("""{"jsonrpc":"2.0","method":"tools/call","id":2,
            "params":{"name":"get_crash_triage","arguments":{}}}""")
        val response = LocalMcpProtocol.execute(crashCall,
            captureReader = { captures++; emptyList() })!!
        assertFalse(response.has("error"))
        assertEquals(1, captures)
        val data = JSONObject(response.getJSONObject("result")
            .getJSONArray("content").getJSONObject(0).getString("text"))
        assertEquals("insufficient_evidence", data.getString("status"))

        var probes = 0
        val req = JSONObject("""{"jsonrpc":"2.0","method":"tools/call","id":3,
            "params":{"name":"get_device_capabilities","arguments":{}}}""")
        val probe = LocalMcpProtocol.execute(req,
            performanceReader = { name, _ ->
                assertEquals("get_device_capabilities", name)
                probes++
                JSONObject().put("status", "ok")
            })!!
        assertFalse(probe.has("error"))
        assertEquals(1, probes)
    }
}
