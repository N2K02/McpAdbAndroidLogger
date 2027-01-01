package dev.n2k02.mcplogger.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class IncidentArchiveTest {
    private var clock=IncidentClock(1_800_000_000_000L,100_000,10)
    private var text:String?=null
    private var n=0
    private val principal=IncidentEvidence.digest("synthetic-reader")
    private val other=IncidentEvidence.digest("different-reader")
    private fun store(cap:Int=64)=IncidentArchive({text},{text=it},{clock},
        { ("receipt-"+(++n)).padEnd(40,'x') },cap)
    private fun report(tag:String,event:Long=clock.wall)=JSONObject().put("id",IncidentEvidence.digest(tag))
        .put("kind","java_crash").put("signature","java.lang.IllegalStateException")
        .put("event_at_ms",event).put("captured_at_ms",clock.wall).put("source","synthetic_fixture")
    private fun count(a:IncidentArchive)=a.list(25,null).getInt("count")
    private fun ack(a:IncidentArchive,r:JSONObject):JSONObject {
        val id=r.getString("id");val read=a.read(id,principal)
        a.delivered(read.delivery!!)
        return a.acknowledge(id,read.body.getString("review_receipt"),principal)
    }
    @Test fun richerEvidenceRepairsOldUnreviewedRecordWithoutDuplicateOrStaleReceipt(){
        val a=store();val r=report("repair",clock.wall-1000).put("package_name",JSONObject.NULL)
        a.append(listOf(r))
        val id=r.getString("id");val read=a.read(id,principal);a.delivered(read.delivery!!)
        val upgraded=JSONObject(r.toString()).put("package_name","com.example.preinstalled")
            .put("app_attribution","process_line_matches_uid").put("app_frames",org.json.JSONArray(listOf("ab.cd:42")))
            .put("cause_classes",org.json.JSONArray(listOf("java.lang.IllegalStateException")))
        assertEquals(0,a.append(listOf(upgraded),clock.wall))
        assertEquals(1,count(a))
        assertEquals("com.example.preinstalled",a.localDetail(id)!!.getString("package_name"))
        assertEquals("review_receipt_required",a.acknowledge(id,read.body.getString("review_receipt"),principal).getString("status"))
        assertEquals("pending_deletion",ack(a,upgraded).getString("status"))
        a.append(listOf(JSONObject(upgraded.toString()).put("app_frames",org.json.JSONArray(listOf("ab.cd:42","ab.ef:43")))))
        assertEquals(1,a.localDetail(id)!!.getJSONObject("evidence").getJSONArray("app_frames").length())
    }
    @Test fun wholeReadReceiptMustBeDeliveredAndScoped() {
        val a=store();val r=report("a");val id=r.getString("id")
        a.append(listOf(r));val read=a.read(id,principal);val token=read.body.getString("review_receipt")
        assertEquals("review_receipt_required",a.acknowledge(id,token,principal).getString("status"))
        a.delivered(read.delivery!!)
        assertEquals("review_receipt_required",a.acknowledge(id,token,other).getString("status"))
        assertEquals("pending_deletion",a.acknowledge(id,token,principal).getString("status"))
        assertNull(a.read(id,principal).delivery)
        assertNotNull(a.read(id,principal).body.getJSONObject("evidence"))
        assertFalse(text!!.contains(token)) // receipt secret never persisted in plaintext
    }

    @Test fun localInspectionNeverIssuesReceiptAndTracksAiReadSeparatelyFromReview() {
        val a=store();val r=report("local-view");val id=r.getString("id")
        a.append(listOf(r));val before=a.updates.value
        assertEquals(1,a.localOverview().getInt("unread_count"))
        val detail=a.localDetail(id)!!
        assertTrue(detail.isNull("read_at_ms"))
        assertFalse(detail.has("review_receipt"))
        assertEquals(r.getString("signature"),detail.getJSONObject("evidence").getString("signature"))
        assertEquals(before,a.updates.value)
        val read=a.read(id,principal)
        assertEquals(1,a.localOverview().getInt("unread_count"))
        a.delivered(read.delivery!!)
        assertTrue(a.updates.value>before)
        assertEquals(0,a.localOverview().getInt("unread_count"))
        assertEquals(1,a.localOverview().getInt("awaiting_review_count"))
        assertEquals(clock.wall,store().localDetail(id)!!.getLong("read_at_ms"))
        val marked=a.acknowledge(id,read.body.getString("review_receipt"),principal)
        assertEquals(1,a.localOverview().getInt("pending_deletion_count"))
        assertEquals(0,a.localOverview().getInt("awaiting_review_count"))
        assertEquals(72*60*60*1000L,marked.getLong("delete_eligible_at_ms")-marked.getLong("reviewed_at_ms"))
        assertNotNull(a.localDetail(id))
    }

    @Test fun localOverviewIncludesAllReportsNewestFirst() {
        val a=store()
        val rs=(1..40).map{report("row-$it",clock.wall-it)}
        assertEquals(40,a.append(rs))
        val rows=a.localOverview().getJSONArray("reports")
        assertEquals(40,rows.length())
        assertEquals(rs.first().getString("id"),rows.getJSONObject(0).getString("id"))
        assertEquals(rs.last().getString("id"),rows.getJSONObject(39).getString("id"))
    }

    @Test fun graceExactIdempotentRestartAndNoResurrection() {
        val a=store();val r=report("a");val id=r.getString("id")
        a.append(listOf(r));val read=a.read(id,principal);a.delivered(read.delivery!!)
        val token=read.body.getString("review_receipt")
        val marked=a.acknowledge(id,token,principal);val due=marked.getLong("delete_eligible_at_ms")
        clock=clock.copy(wall=clock.wall+24*60*60*1000,elapsed=clock.elapsed+24*60*60*1000)
        val restarted=store()
        assertEquals(due,restarted.acknowledge(id,token,principal).getLong("delete_eligible_at_ms"))
        clock=clock.copy(wall=due-1,elapsed=100_000+IncidentArchive.GRACE)
        assertEquals(1,count(restarted))
        clock=clock.copy(wall=due,elapsed=100_000+IncidentArchive.GRACE-1)
        assertEquals(1,count(restarted))
        clock=clock.copy(elapsed=100_000+IncidentArchive.GRACE)
        assertEquals(0,count(restarted))
        assertEquals(0,restarted.append(listOf(r)))
    }

    @Test fun staleReceiptAndRollbackNeverMarkOrDeleteEarly() {
        val a=store();val r=report("a");a.append(listOf(r));val rd=a.read(r.getString("id"),principal);a.delivered(rd.delivery!!)
        val token=rd.body.getString("review_receipt")
        clock=clock.copy(wall=clock.wall-10)
        assertEquals("review_receipt_expired",a.acknowledge(r.getString("id"),token,principal).getString("status"))
        clock=clock.copy(wall=clock.wall+2*24*60*60*1000)
        assertEquals("review_receipt_expired",a.acknowledge(r.getString("id"),token,principal).getString("status"))
        val m=ack(a,r);clock=clock.copy(wall=m.getLong("delete_eligible_at_ms")+1000,elapsed=clock.elapsed)
        assertEquals(1,count(a))
        clock=clock.copy(wall=clock.wall-2*IncidentArchive.GRACE,elapsed=clock.elapsed+IncidentArchive.GRACE)
        assertEquals(1,count(a))
    }

    @Test fun fullKeepsUnreadAndMarkedGraceDropsNewThenAllowsAfterCleanup() {
        val a=store(2);val x=report("a");val y=report("b")
        assertEquals(2,a.append(listOf(x,y)))
        ack(a,x)
        assertEquals(0,a.append(listOf(report("c"))))
        assertEquals(1,a.list(25,null).getLong("capacity_drops"))
        assertEquals(2,count(a))
        clock=clock.copy(wall=clock.wall+IncidentArchive.GRACE,elapsed=clock.elapsed+IncidentArchive.GRACE)
        assertEquals(1,count(a))
        assertEquals(1,a.append(listOf(report("c"))))
        assertEquals(2,count(a))
    }

    @Test fun paginationAndPathArgumentsRejectNonIds(){
        val a=store();assertEquals(0,a.append(listOf(report("private").put("raw","private message"))));a.append(listOf(report("a"),report("b"),report("c")))
        val page=a.list(1,null);val cursor=page.getString("next_cursor")
        assertEquals(1,page.getJSONArray("reports").length())
        assertEquals(2,a.list(25,cursor).getJSONArray("reports").length())
        assertThrows(IllegalArgumentException::class.java){a.read("../logcat",principal)}
        assertThrows(IllegalArgumentException::class.java){a.list(3,"../data")}
        a.clearOwned()
        assertEquals(0,count(a))
        assertEquals(0,a.append(listOf(report("old"))))
    }

    @Test fun manualDeleteIsSingleLocalReportAndSuppressesDuplicateCapture() {
        val a=store()
        val unread=report("unread")
        val reviewed=report("reviewed",clock.wall-10)
        val other=report("other",clock.wall-20)
        a.append(listOf(unread,reviewed,other))
        val mark=ack(a,reviewed)
        val before=a.updates.value
        val id=unread.getString("id")
        assertEquals(IncidentArchive.LocalDeleteResult.DELETED,a.localDelete(id))
        assertEquals(before+1,a.updates.value)
        assertNull(a.localDetail(id))
        assertEquals("not_found",a.read(id,principal).body.getString("status"))
        assertEquals(2,count(a))
        assertEquals(mark.getLong("delete_eligible_at_ms"),a.localDetail(reviewed.getString("id"))!!.getLong("delete_eligible_at_ms"))
        assertNotNull(a.localDetail(other.getString("id")))
        assertEquals(0,store().append(listOf(unread)))
        assertEquals(IncidentArchive.LocalDeleteResult.NOT_FOUND,a.localDelete(id))
        assertEquals(IncidentArchive.LocalDeleteResult.DELETED,a.localDelete(reviewed.getString("id")))
        assertEquals(1,count(a))
        assertNotNull(a.localDetail(other.getString("id")))
        assertEquals(0,store().append(listOf(reviewed)))
    }

    @Test fun manualDeleteInvalidOrNotFoundHasNoWritesAndDoesNotPruneOtherRecords() {
        val a=store()
        val old=report("old"); val keep=report("keep")
        a.append(listOf(old,keep))
        ack(a,old)
        val before=text
        val revision=a.updates.value
        clock=clock.copy(wall=clock.wall+IncidentArchive.GRACE,elapsed=clock.elapsed+IncidentArchive.GRACE)
        assertThrows(IllegalArgumentException::class.java){a.localDelete("../structured-incidents-v1.json")}
        assertThrows(IllegalArgumentException::class.java){a.localDelete("A".repeat(64))}
        assertEquals(IncidentArchive.LocalDeleteResult.NOT_FOUND,a.localDelete(IncidentEvidence.digest("absent")))
        assertEquals(before,text)
        assertEquals(revision,a.updates.value)
        // Explicit deletion of other report must not run a cleanup of even
        // an already eligible unrelated row inside this transaction.
        assertEquals(IncidentArchive.LocalDeleteResult.DELETED,a.localDelete(keep.getString("id")))
        val persisted=JSONObject(text!!).getJSONArray("records")
        assertEquals(1,persisted.length())
        assertEquals(old.getString("id"),persisted.getJSONObject(0).getJSONObject("report").getString("id"))
        a.cleanup()
        assertEquals(0,count(a))
    }

    @Test fun manualDeleteFailedOrUnconfirmedStorageDoesNotClaimSuccess() {
        var failureMode=0
        val a=IncidentArchive({text},{candidate ->
            when(failureMode) {
                1 -> throw java.io.IOException("synthetic write failure")
                2 -> Unit // Atomic writer silently left old archive intact.
                else -> text=candidate
            }
        },{clock})
        val r=report("failed")
        val id=r.getString("id")
        a.append(listOf(r))
        val before=text
        val revision=a.updates.value
        failureMode=1
        assertThrows(java.io.IOException::class.java){a.localDelete(id)}
        assertEquals(before,text)
        assertEquals(revision,a.updates.value)
        failureMode=2
        assertThrows(IllegalStateException::class.java){a.localDelete(id)}
        assertEquals(before,text)
        assertEquals(revision,a.updates.value)
        assertNotNull(a.localDetail(id))
        failureMode=0
        assertEquals(IncidentArchive.LocalDeleteResult.DELETED,a.localDelete(id))
        assertNull(a.localDetail(id))
    }

    @Test fun concurrentManualDeleteAndReceiptDeliveryDoNotResurrectOrTouchOtherReport() {
        val a=store()
        val deleted=report("delete-race"); val kept=report("keep-race")
        a.append(listOf(deleted,kept))
        val id=deleted.getString("id")
        val read=a.read(id,principal)
        val keptRead=a.read(kept.getString("id"),principal)
        a.delivered(keptRead.delivery!!)
        val pool=java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val start=java.util.concurrent.CountDownLatch(1)
            val deletion=pool.submit<IncidentArchive.LocalDeleteResult>{start.await();a.localDelete(id)}
            val delivery=pool.submit<Unit>{start.await();a.delivered(read.delivery!!);a.append(listOf(deleted));Unit}
            start.countDown()
            assertEquals(IncidentArchive.LocalDeleteResult.DELETED,deletion.get(5,java.util.concurrent.TimeUnit.SECONDS))
            delivery.get(5,java.util.concurrent.TimeUnit.SECONDS)
            assertEquals("not_found",a.acknowledge(id,read.body.getString("review_receipt"),principal).getString("status"))
            assertEquals(1,count(a))
            assertEquals("pending_deletion",a.acknowledge(kept.getString("id"),keptRead.body.getString("review_receipt"),principal).getString("status"))
        } finally { pool.shutdownNow() }
    }

    @Test fun nativeBatchMatchesManagedGraceAndBoundaries(){
        if(java.lang.Boolean.getBoolean("n2k02.native.required"))assertTrue(NativeLogRows.available)
        val rng=kotlin.random.Random(11)
        repeat(500){
            val t=IncidentClock(clock.wall+rng.nextLong(-IncidentArchive.GRACE*2,IncidentArchive.GRACE*2),
                clock.elapsed+rng.nextLong(-100_000,IncidentArchive.GRACE*2),rng.nextInt(-1,12).toLong())
            val records=LongArray(64*3)
            repeat(64){i->
                records[i*3]=clock.wall+rng.nextLong(-IncidentArchive.GRACE,IncidentArchive.GRACE)
                records[i*3+1]=rng.nextLong(0,IncidentArchive.GRACE)
                records[i*3+2]=rng.nextInt(-1,12).toLong()
            }
            val result=NativeLogRows.incidentDue(records,t)
            if(NativeLogRows.available){
                assertNotNull(result)
                repeat(64){i->assertEquals(if(IncidentArchive.due(records[i*3],records[i*3+1],records[i*3+2],t))1 else 0,result!![i])}
            }
        }
    }

    @Test fun deviceHealthEvidenceIsStoredWithoutAppAttributionOrRawCounters(){
        val a=store()
        val r=report("local-health").put("kind","health").put("source","opt_in_local_health")
            .put("signature","device_partial_wakelock").put("package_name",JSONObject.NULL)
            .put("health",JSONObject().put("observation_ms",900000)
                .put("max_uid_partial_wakelock_ms",450000).put("screen_off_observed_ms",900000)
                .put("on_battery_observed_ms",900000))
            .put("coverage","Bounded local observation window; missing signals are unavailable.")
            .put("cause_note","Device-level anomaly indicator, not a proven app or root cause.")
        assertEquals(1,a.append(listOf(r)))
        val detail=store().localDetail(r.getString("id"))!!.getJSONObject("evidence")
        assertTrue(detail.isNull("package_name"))
        assertEquals(450000,detail.getJSONObject("health").getInt("max_uid_partial_wakelock_ms"))
        val invalid=JSONObject(r.toString()).put("id",IncidentEvidence.digest("invalid-health"))
        invalid.getJSONObject("health").put("raw_wakelock_tag","private")
        assertEquals(0,a.append(listOf(invalid)))
    }

    @Test fun localCaptureSourcesAndUnreadCountSurviveReload() {
        val a=store()
        val crash=report("local-crash").put("source","opt_in_local_crash_scan")
        val thermal=report("local-thermal").put("kind","health").put("source","opt_in_local_thermal")
            .put("signature","device_thermal_severity_3").put("package_name",JSONObject.NULL)
            .put("health",JSONObject().put("thermal_status_code",3))
            .put("coverage","Android thermal status callback; no app attribution.")
            .put("cause_note","Observed thermal severity, not a proven root cause.")
        assertEquals(2,a.append(listOf(crash,thermal)))
        assertEquals(0,a.append(listOf(crash,thermal)))
        assertEquals(2,store().list(25,null).getInt("unreviewed_count"))
        ack(a,crash)
        assertEquals(1,store().list(25,null).getInt("unreviewed_count"))
    }

    @Test fun optInScanGateBoundedNoBusyNoReconnectNoRollback() {
        val g=IncidentScanGate()
        assertFalse(g.permit(0,false,true,false,false))
        assertFalse(g.permit(0,true,false,false,false))
        assertFalse(g.permit(0,true,true,true,false))
        assertFalse(g.permit(0,true,true,false,true))
        assertTrue(g.permit(100,true,true,false,false))
        assertFalse(g.permit(100+15*60_000-1,true,true,false,false))
        assertTrue(g.permit(100+15*60_000,true,true,false,false))
        assertFalse(g.permit(1,true,true,false,false))
        assertFalse(g.permit(2,true,true,false,false))
        assertTrue(IncidentScanGate.attemptAllowed(0,100))
        assertFalse(IncidentScanGate.attemptAllowed(100,100+15*60_000-1))
        assertTrue(IncidentScanGate.attemptAllowed(100,100+15*60_000))
        assertFalse(IncidentScanGate.attemptAllowed(100,90))
    }
}
