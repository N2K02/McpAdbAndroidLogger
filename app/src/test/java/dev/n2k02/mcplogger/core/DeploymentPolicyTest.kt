package dev.n2k02.mcplogger.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DeploymentPolicyTest {
    private val target = DeploymentTarget("AIDX","com.aidx.app")
    private val head = "a".repeat(40)
    private val built = "b".repeat(40)
    private val hash = "c".repeat(64)
    private fun release() = JSONObject().put("draft",false).put("prerelease",true)
        .put("tag_name","experimental-pr-6-run-98")
        .put("body","Version code: 100098\n_Built from `bbbbbbb`_")
        .put("assets",JSONArray().put(JSONObject().put("name","AIDX.apk").put("state","uploaded")
            .put("size",1000L).put("digest","sha256:$hash")
            .put("browser_download_url","https://github.com/N2K02/AIDX/releases/download/experimental-pr-6-run-98/AIDX.apk")))
    private fun run() = JSONObject().put("name","Build APK").put("event","pull_request")
        .put("status","completed").put("conclusion","success").put("run_number",98).put("head_sha",head)
    private fun commit() = JSONObject().put("sha",built).put("parents",JSONArray().put(JSONObject().put("sha",head)))
    @Test fun onlyLocallyApprovedNonCriticalTargets() {
        assertEquals(listOf(target),DeploymentPolicy.targets("N2K02/AIDX=com.aidx.app"))
        for(pkg in listOf("dev.n2k02.mcplogger","dev.n2k02.localadb","dev.n2k02.nshield","moe.shizuku.privileged.api","com.aidx.app;id")) {
            assertFalse(DeploymentPolicy.allowedPackage(pkg))
        }
        for(text in listOf("https://evil.example/AIDX=com.aidx.app","../AIDX=com.aidx.app","AIDX=com.aidx.app\nB=com.aidx.app")) {
            assertTrue(runCatching{DeploymentPolicy.targets(text)}.isFailure)
        }
    }
    @Test fun requiresNewerExactVerifiedAssetAndGreenBuild() {
        val valid=DeploymentPolicy.release(target,release(),100097)!!
        assertEquals(100098L,valid.version)
        assertTrue(DeploymentPolicy.green(valid,run(),head,commit()))
        assertNull(DeploymentPolicy.release(target,release(),100098))
        assertNull(DeploymentPolicy.release(target,release().put("prerelease",false),1))
        assertNull(DeploymentPolicy.release(target,release().put("draft",true),1))
        val bad=release();bad.getJSONArray("assets").getJSONObject(0).put("digest","")
        assertNull(DeploymentPolicy.release(target,bad,1))
        val external=release();external.getJSONArray("assets").getJSONObject(0).put("browser_download_url","https://example.org/AIDX.apk")
        assertNull(DeploymentPolicy.release(target,external,1))
        assertFalse(DeploymentPolicy.green(valid,run().put("conclusion","failure"),head,commit()))
        assertFalse(DeploymentPolicy.green(valid,run().put("status","in_progress"),head,commit()))
        assertFalse(DeploymentPolicy.green(valid,run().put("run_number",99),head,commit()))
        assertFalse(DeploymentPolicy.green(valid,run(),head,commit().put("parents",JSONArray())))
    }
    @Test fun stableRequiresExactMainBuildAndNeverDowngrades() {
        val stableTarget=target.copy(channel=ReleaseChannel.STABLE)
        val stable=release().put("prerelease",false).put("tag_name","v1.0")
        stable.getJSONArray("assets").getJSONObject(0).put("browser_download_url","https://github.com/N2K02/AIDX/releases/download/v1.0/AIDX.apk")
        assertNull(DeploymentPolicy.release(target,stable,1))
        assertNull(DeploymentPolicy.release(stableTarget,release(),1))
        assertNull(DeploymentPolicy.release(stableTarget.copy(channel=ReleaseChannel.DISABLED),stable,1))
        assertNull(DeploymentPolicy.release(stableTarget,stable,100098))
        val valid=DeploymentPolicy.release(stableTarget,stable,1)!!
        val job=run().put("event","push").put("head_branch","main").put("head_sha",built)
        assertTrue(DeploymentPolicy.green(valid,job,built,commit()))
        assertFalse(DeploymentPolicy.green(valid,job.put("head_branch","experimental"),built,commit()))
        assertFalse(DeploymentPolicy.green(valid,job.put("head_branch","main").put("conclusion","failure"),built,commit()))
    }
    @Test fun approvedRepositoryAndChannel() {
        val t = DeploymentTarget("owner/project","com.example.app",ReleaseChannel.BETA)
        val url = "https://github.com/owner/project/releases/download/v1.2-beta.1/app.apk"
        assertEquals("owner/project",DeploymentPolicy.repository("https://github.com/owner/project"))
        assertEquals("v1.2-beta.1",DeploymentPolicy.urlTag(t,url))
        assertNull(DeploymentPolicy.urlTag(t,url.replace("owner/project","other/project")))
        assertNull(DeploymentPolicy.urlTag(t,url.replace("beta","alpha")))
        assertNull(DeploymentPolicy.urlTag(t,url+"?x=1"))
        assertEquals(ReleaseChannel.ALPHA,DeploymentPolicy.channelOf("v1.2-alpha1",true))
        assertNull(DeploymentPolicy.channelOf("v1.2-beta1",false))
        assertEquals(listOf(t),DeploymentPolicy.approvedTargets(emptyList(),t,true))
        assertTrue(DeploymentPolicy.approvedTargets(listOf(t),t,false).isEmpty())
    }
    @Test fun directUrlInfersSourceAndChannelWithoutApprovalList() {
        val base="https://github.com/N2K02/AIDX/releases/download/"
        assertEquals(ReleaseChannel.STABLE,DeploymentPolicy.directRelease(base+"v1.0/AIDX.apk")?.channel)
        assertEquals(ReleaseChannel.BETA,DeploymentPolicy.directRelease(base+"v1.0-beta1/AIDX.apk")?.channel)
        assertEquals(ReleaseChannel.ALPHA,DeploymentPolicy.directRelease(base+"v1.0-alpha1/AIDX.apk")?.channel)
        assertEquals(ReleaseChannel.EXPERIMENTAL,DeploymentPolicy.directRelease(base+"experimental-pr-6-run-98/AIDX.apk")?.channel)
        assertNull(DeploymentPolicy.directRelease("https://evil.example/a.apk"))
        assertNull(DeploymentPolicy.directRelease(base+"v1.0/AIDX.apk?x=1"))
        assertNull(DeploymentPolicy.directRelease(base+"../AIDX.apk"))
    }
    @Test fun remoteQueueCannotSupplyArbitraryArgumentsOrSelectAnotherDevice() {
        var calls=0
        fun call(args:JSONObject):JSONObject=LocalMcpProtocol.execute(JSONObject().put("jsonrpc","2.0").put("id",1)
            .put("method","tools/call").put("params",JSONObject().put("name","queue_experimental_update").put("arguments",args)),
            deviceIdentity=JSONObject().put("device_id","phone"),
            deploymentReader={_,args->
                calls++
                val pkg=args.optString("package_name")
                JSONObject().put("status",if(pkg.isNotEmpty()&&!DeploymentPolicy.allowedPackage(pkg)) "protected_package" else "queued")
            })!!
        val good=JSONObject().put("device_id","phone").put("apk_url","https://github.com/N2K02/AIDX/releases/download/experimental-pr-6-run-98/AIDX.apk")
        assertFalse(call(good).has("error"))
        assertEquals(-32602,call(JSONObject(good.toString()).put("url","https://example.org/a.apk")).getJSONObject("error").getInt("code"))
        assertEquals(-32602,call(JSONObject(good.toString()).put("device_id","other")).getJSONObject("error").getInt("code"))
        val blocked=call(JSONObject(good.toString()).put("package_name","dev.n2k02.localadb"))
        assertFalse(blocked.has("error"))
        assertEquals("protected_package",JSONObject(blocked.getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text")).getString("status"))
        assertFalse(call(JSONObject(good.toString()).put("package_name","com.aidx.app")).has("error"))
        assertEquals(-32602,call(JSONObject().put("device_id","phone").put("package_name","com.aidx.app")).getJSONObject("error").getInt("code"))
        val plan=JSONArray().put(JSONObject().put("operation","assert_visible").put("selector_type","text").put("selector_value","Example"))
        assertEquals(-32602,call(JSONObject(good.toString()).put("ui_test_steps",plan)).getJSONObject("error").getInt("code"))
        assertEquals(-32602,call(JSONObject(good.toString()).put("package_name","com.aidx.app").put("ui_test_steps",JSONArray())).getJSONObject("error").getInt("code"))
        assertFalse(call(JSONObject(good.toString()).put("package_name","com.aidx.app").put("ui_test_steps",plan)).has("error"))
        assertEquals(4,calls)
    }


    @Test fun geckoPrEditionUsesExactSuccessfulPrBuildContract() {
        val target = DeploymentTarget("AAYoutube","com.aayoutube.app")
        val tag = "experimental-gecko-pr-74-run-1319"
        val apk = "AAYoutube-gecko-10.5-experimental.40.apk"
        val url = "https://github.com/N2K02/AAYoutube/releases/download/$tag/$apk"
        val json = release().put("tag_name",tag)
            .put("body","Version code: 101319\n_Built from `bbbbbbb`_")
        json.getJSONArray("assets").getJSONObject(0).put("name",apk).put("browser_download_url",url)
        assertEquals(ReleaseChannel.EXPERIMENTAL,DeploymentPolicy.directRelease(url)?.channel)
        val selected = DeploymentPolicy.release(target,json,101318,url)!!
        assertEquals(1319L,selected.run)
        assertEquals(101319L,selected.version)
        assertEquals(url,selected.url)
        val green = run().put("run_number",1319)
        assertTrue(DeploymentPolicy.green(selected,green,head,commit()))
        assertFalse(DeploymentPolicy.green(selected,run().put("run_number",1318),head,commit()))
        assertFalse(DeploymentPolicy.green(selected,run().put("run_number",1319).put("conclusion","failure"),head,commit()))
        assertFalse(DeploymentPolicy.green(selected,run().put("run_number",1319).put("status","in_progress"),head,commit()))
        assertFalse(DeploymentPolicy.green(selected,run().put("run_number",1319).put("head_sha",built),head,commit()))
        assertFalse(DeploymentPolicy.green(selected,green,head,commit().put("parents",JSONArray())))
        assertFalse(DeploymentPolicy.green(selected,run().put("run_number",1319).put("event","push").put("head_branch","main").put("head_sha",built),built,commit()))
        assertNull(DeploymentPolicy.release(target,json,101319,url))
        assertNull(DeploymentPolicy.release(target,json,101318,url.replace("gecko-10.5","other-10.5")))
        assertNull(DeploymentPolicy.release(target,JSONObject(json.toString()).put("prerelease",false),101318,url))
        val badDigest = JSONObject(json.toString())
        badDigest.getJSONArray("assets").getJSONObject(0).put("digest","")
        assertNull(DeploymentPolicy.release(target,badDigest,101318,url))
    }
    @Test fun overflowingPrBuildRunCannotFallBackToGenericReleaseRules() {
        val tag = "experimental-gecko-pr-74-run-999999999999999999999"
        val url = "https://github.com/N2K02/AAYoutube/releases/download/$tag/AAYoutube.apk"
        val json = release().put("tag_name",tag)
        json.getJSONArray("assets").getJSONObject(0).put("name","AAYoutube.apk").put("browser_download_url",url)
        assertNull(DeploymentPolicy.release(DeploymentTarget("AAYoutube","com.aayoutube.app"),json,1,url))
    }
}
