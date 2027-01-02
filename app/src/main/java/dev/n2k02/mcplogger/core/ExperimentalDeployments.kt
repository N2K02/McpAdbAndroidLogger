package dev.n2k02.mcplogger.core

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.app.KeyguardManager
import dev.n2k02.mcplogger.adb.AdbRecoverySettings
import dev.n2k02.mcplogger.adb.ShizukuHostAdapter
import dev.n2k02.networkcore.AndroidVerifiedUpdateTransfer
import dev.n2k02.networkcore.VerifiedUpdateRequest
import dev.n2k02.networkcore.VerifiedUpdateOutcome
import dev.n2k02.networkcore.VerifiedUpdateSession
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.security.MessageDigest

/** Single service-owned lane; no remotely started service or arbitrary command. */
internal object ExperimentalDeployments {
    private const val PREFS = "experimental_deployments"
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private data class Request(val url: String, val pkg: String?, val id: String = java.util.UUID.randomUUID().toString(),
        val generation: Long, val uiPlan: List<UiTestPlan.Step>? = null, val deadline: Long = android.os.SystemClock.elapsedRealtime() + 24 * 60 * 60 * 1000L)
    private val queued = linkedMapOf<String,Request>()
    private val loop = java.util.concurrent.atomic.AtomicBoolean(false)
    private val consentGeneration = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var transfer: VerifiedUpdateSession? = null
    @Volatile private var activeRequest: Request? = null
    val current = MutableStateFlow("Idle")
    val revision = MutableStateFlow(0)
    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    // Never silently expand a previous per-app authorization to all apps.
    fun remote(c: Context) = prefs(c).getBoolean("global_url_install_consent",false)
    @Synchronized fun setGlobalConsent(c: Context, on: Boolean) {
        check(prefs(c).edit().putBoolean("global_url_install_consent",on)
            .remove("targets").remove("enabled").remove("remote").commit())
        consentGeneration.incrementAndGet()
        cancelTransfer()
        synchronized(queued) { queued.clear() }
        revision.value++
        wake.trySend(Unit)
    }
    fun cancelTransfer() { transfer?.cancel() }
    private fun authorized(c: Context, request: Request) =
        remote(c) && request.generation == consentGeneration.get() &&
        android.os.SystemClock.elapsedRealtime() < request.deadline &&
        MonitorState.foregroundServiceActive.value && !LogMonitorService.quitLifecycle.quitting &&
        !AdbRecoverySettings.manuallyQuit(c) && android.os.Process.myUid() / 100000 == 0
    private fun ready(c: Context) =
        c.getSystemService(PowerManager::class.java)?.isInteractive == true &&
        c.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false &&
        ShizukuHostAdapter.current()?.state?.value?.connected == true
    private fun allowed(c: Context, request: Request) = authorized(c,request) && ready(c)
    @Synchronized fun history(c: Context): List<JSONObject> {
        val a = runCatching { JSONArray(prefs(c).getString("history","[]")) }.getOrDefault(JSONArray())
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }
    }
    @Synchronized private fun record(c: Context, row: JSONObject) {
        val id = row.getString("id")
        val entries = (listOf(row) + history(c).filter { it.optString("id") != id }).take(40)
        check(prefs(c).edit().putString("history",JSONArray(entries).toString()).commit())
        revision.value++
    }
    fun status(c: Context, includeHistory: Boolean = false): JSONObject = JSONObject()
        .put("enabled",remote(c)).put("remote_enabled",remote(c)).put("authorization","global_verified_updates")
        .put("activity",current.value).apply {
            if (includeHistory || remote(c)) {
                put("queued",JSONArray(synchronized(queued) { queued.values.map { requestInfo(it) } }))
                activeRequest?.let { put("active_request",requestInfo(it)) }
                put("history",JSONArray(history(c).take(if (includeHistory) 40 else 10)))
            }
        }
    data class HistoryDeletion(val removed: Int, val retained: Int, val cacheCleaned: Boolean)
    @Synchronized fun deleteHistory(c: Context, id: String? = null): HistoryDeletion {
        val old = history(c)
        val active = activeRequest?.id
        val remaining = old.filter { row ->
            val rowId = row.optString("id")
            (id != null && rowId != id) || rowId == active
        }
        val retained = old.count { (id == null || it.optString("id") == id) && it.optString("id") == active }
        val cleaned = active != null || runCatching {
            val stage = File(c.cacheDir, "experimental-deployment")
            !stage.exists() || stage.deleteRecursively()
        }.getOrDefault(false)
        if (!cleaned) return HistoryDeletion(0, retained, false)
        if (remaining.size != old.size) {
            check(prefs(c).edit().putString("history", JSONArray(remaining).toString()).commit())
            revision.value++
        }
        return HistoryDeletion(old.size - remaining.size, retained, true)
    }

    @Synchronized private fun claimNext(): Request? = synchronized(queued) {
        queued.values.firstOrNull()?.also { activeRequest = it; queued.remove(it.id) }
    }
    @Synchronized private fun releaseClaim() { activeRequest = null; revision.value++ }
    private fun requestInfo(r: Request) = JSONObject().put("id",r.id).put("apk_url",r.url)
        .put("package_name",r.pkg ?: JSONObject.NULL).apply {
            r.uiPlan?.let { put("ui_test",JSONObject().put("status","not_run").put("planned_steps",it.size)) }
        }
    @Synchronized fun queue(c: Context, apkUrl: String, pkg: String? = null, uiPlan: List<UiTestPlan.Step>? = null): JSONObject {
        if (!remote(c)) return JSONObject().put("status","not_authorized")
        if (DeploymentPolicy.directRelease(apkUrl) == null || (pkg != null && !DeploymentPolicy.validPackage(pkg)))
            return JSONObject().put("status","invalid_release_request")
        if (pkg != null && !DeploymentPolicy.allowedPackage(pkg))
            return JSONObject().put("status","protected_package").put("detail","This app requires a manual update to preserve privileged service availability.")
        if (!MonitorState.foregroundServiceActive.value) return JSONObject().put("status","logger_service_stopped")
        if (uiPlan != null && (pkg == null || UiAutomationService.connected?.let { it.available() && it.targetAuthorized(pkg) } != true))
            return JSONObject().put("status","ui_test_authorization_required")
        val request = synchronized(queued) {
            val existing = activeRequest?.takeIf { it.url == apkUrl && it.pkg == pkg } ?: queued.values.firstOrNull { it.url == apkUrl && it.pkg == pkg }
            if (existing != null && existing.uiPlan != uiPlan) return JSONObject().put("status","deployment_plan_conflict").put("id",existing.id)
            if (existing != null) existing
            else if (queued.size >= 100) null
            else Request(apkUrl,pkg,generation=consentGeneration.get(),uiPlan=uiPlan?.toList()).also { queued[it.id]=it }
        } ?: return JSONObject().put("status","queue_full")
        revision.value++
        wake.trySend(Unit)
        return requestInfo(request).put("status","queued")
    }
    suspend fun runLoop(c: Context) {
        if (!loop.compareAndSet(false,true)) return
        try {
            File(c.cacheDir,"experimental-deployment").deleteRecursively()
            while (currentCoroutineContext().isActive) {
                val request = claimNext()
                if (request == null) { current.value="Idle"; wake.receive(); continue }
                if (!authorized(c,request)) {
                    try { recordFailure(c,request,"expired_or_revoked") } finally { releaseClaim() }
                    continue
                }
                if (!ready(c)) {
                    synchronized(this) { synchronized(queued) { queued[request.id]=request }; releaseClaim() }
                    current.value="Waiting for unlocked phone and Shizuku"
                    withTimeoutOrNull(30_000L) { wake.receive() }
                    continue
                }
                var laneHeld=false
                try {
                    while(authorized(c,request) && ready(c)) {
                        if(UiAutomationLane.queue.tryMaintenance()) { laneHeld=true; break }
                        current.value="Waiting for UI test session"
                        delay(1000)
                    }
                    if(laneHeld && allowed(c,request)) deploy(c,request)
                    else recordFailure(c,request,"expired_or_revoked")
                }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (history(c).none { it.optString("id")==request.id })
                        recordFailure(c,request,e.message?.takeIf { it in SAFE_REASONS } ?: e.javaClass.simpleName)
                } finally {
                    if(laneHeld) UiAutomationLane.queue.releaseMaintenance()
                    else UiAutomationLane.queue.cancelMaintenanceRequest()
                    releaseClaim(); current.value="Idle"
                }
            }
        } finally { cancelTransfer(); releaseClaim(); loop.set(false); current.value="Idle" }
    }
    private val SAFE_REASONS = setOf("No green experimental release","App is not installed","Shizuku not ready","NetworkCore unavailable","Release no longer authorized","APK verification failed","Installation failed","Launch failed","GitHub metadata unavailable","No matching verified release")
    private fun recordFailure(c: Context, request: Request, reason: String) {
        val source=DeploymentPolicy.directRelease(request.url)
        record(c,requestInfo(request).put("repository",source?.let { DeploymentPolicy.fullRepository(it.repository) }.orEmpty())
            .put("channel",source?.channel?.label.orEmpty()).put("apk",request.url.substringAfterLast('/'))
            .put("started_at_ms",System.currentTimeMillis()).put("status","not_installed").put("detail",reason))
    }
    private fun github(path: String): String {
        val connection = URL("https://api.github.com/repos/$path").openConnection() as javax.net.ssl.HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false; connection.connectTimeout = 10000; connection.readTimeout = 15000
            connection.setRequestProperty("Accept","application/vnd.github+json")
            connection.setRequestProperty("User-Agent","N2K02-MCP-Deployment")
            check(connection.responseCode == 200) { "GitHub metadata unavailable" }
            return connection.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream(); val b = ByteArray(8192)
                while (true) { val n = input.read(b); if (n < 0) break; check(out.size() + n <= 4*1024*1024); out.write(b,0,n) }
                out.toString(Charsets.UTF_8.name())
            }
        } finally { connection.disconnect() }
    }
    private val flags get() = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
    @Suppress("DEPRECATION")
    private fun packageInfo(c: Context,pkg: String) = c.packageManager.getPackageInfo(pkg,flags)
    @Suppress("DEPRECATION")
    private fun version(info: android.content.pm.PackageInfo) = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    @Suppress("DEPRECATION")
    private fun signers(info: android.content.pm.PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        return signatures.orEmpty().map { digest(it.toByteArray()) }.toSet()
    }
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    @Suppress("DEPRECATION")
    private fun verify(c: Context, request: Request,r: DeploymentRelease,file: File): android.content.pm.PackageInfo {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val b=ByteArray(65536); while (true) { val n=input.read(b); if(n<0) break; md.update(b,0,n) } }
        val hash=md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        check(file.length()==r.size && hash==r.sha) { "APK verification failed" }
        val incoming=c.packageManager.getPackageArchiveInfo(file.absolutePath,flags) ?: error("APK verification failed")
        val pkg=incoming.packageName
        check(DeploymentPolicy.allowedPackage(pkg) && (request.pkg==null || pkg==request.pkg)) { "APK verification failed" }
        val installed=try { packageInfo(c,pkg) } catch (_: PackageManager.NameNotFoundException) { error("App is not installed") }
        check(installed.applicationInfo?.let { it.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)==0 }==true &&
            c.packageManager.getLaunchIntentForPackage(pkg)!=null) { "App is not installed" }
        val oldSigners=signers(installed)
        check(version(incoming)==r.version && r.version>version(installed) && oldSigners.isNotEmpty() && signers(incoming)==oldSigners) { "APK verification failed" }
        return incoming
    }
    private fun find(c: Context,t: DeploymentTarget,installed: Long, apkUrl: String?): DeploymentRelease? {
        val repo = DeploymentPolicy.fullRepository(t.repository)
        val a = if (apkUrl != null) {
            val tag = requireNotNull(DeploymentPolicy.urlTag(t,apkUrl))
            JSONArray().put(JSONObject(github("$repo/releases/tags/$tag")))
        } else JSONArray(github("$repo/releases?per_page=30"))
        val candidates = (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let { json -> DeploymentPolicy.release(t,json,installed,apkUrl) } }
        val r = candidates.filter { apkUrl == null || it.url == apkUrl }.maxByOrNull { it.version } ?: return null
        val ref = JSONObject(github("${DeploymentPolicy.fullRepository(t.repository)}/git/ref/tags/${r.tag}")).getJSONObject("object")
        check(ref.optString("type") == "commit") { "No green experimental release" }
        val sha = ref.optString("sha")
        check(sha.matches(Regex("[a-f0-9]{40}"))) { "No green experimental release" }
        val runs = JSONObject(github("${DeploymentPolicy.fullRepository(t.repository)}/actions/runs?head_sha=$sha&per_page=30")).getJSONArray("workflow_runs")
        val built = JSONObject(github("${DeploymentPolicy.fullRepository(t.repository)}/commits/${r.commit}"))
        val verified = (0 until runs.length()).map { runs.getJSONObject(it) }.firstOrNull { DeploymentPolicy.green(r,it,sha,built) } ?: error("No green experimental release")
        return r.copy(run = verified.getLong("run_number"))
    }
    private suspend fun deploy(c: Context,request: Request) {
        val source=requireNotNull(DeploymentPolicy.directRelease(request.url))
        var t=DeploymentTarget(source.repository,request.pkg.orEmpty(),source.channel)
        current.value="Checking ${t.repository}"
        val shizuku=ShizukuHostAdapter.current()?.takeIf { it.state.value.connected } ?: error("Shizuku not ready")
        val r=find(c,t,-1,request.url) ?: error("No matching verified release")
        check(allowed(c,request)) { "Release no longer authorized" }
        val stage=File(c.cacheDir,"experimental-deployment").canonicalFile
        check(!stage.exists() && stage.mkdirs())
        val row=requestInfo(request).put("repository",DeploymentPolicy.fullRepository(t.repository))
            .put("channel",t.channel.label).put("apk",r.name).put("tag",r.tag).put("run_number",r.run)
            .put("built_commit",r.commit).put("new_version_code",r.version).put("sha256",r.sha)
            .put("size_bytes",r.size).put("release_notes",r.notes).put("started_at_ms",System.currentTimeMillis()).put("status","downloading")
        var installedOk = false
        try {
            record(c,row)
            current.value = "Downloading ${t.repository}"
            val complete = File(stage,"complete.part")
            val session = AndroidVerifiedUpdateTransfer.open(c,VerifiedUpdateRequest(r.url,r.size,r.sha,stage,complete,r.size * 3 + 1024L*1024)) {
                allowed(c,request)
            }
            transfer = session
            val outcome = try { session.use { it.execute { n -> current.value = "Downloading ${t.repository} · ${n*100/r.size}%" } } } finally { transfer = null }
            check(outcome == VerifiedUpdateOutcome.Complete) { "NetworkCore unavailable" }
            val apk = File(stage,"verified.apk")
            check(complete.renameTo(apk))
            val incoming = verify(c,request,r,apk)
            t=t.copy(packageName=incoming.packageName)
            val installed=packageInfo(c,t.packageName)
            row.put("package_name",t.packageName).put("old_version",installed.versionName ?: "").put("old_version_code",version(installed))
            row.put("new_version",incoming.versionName ?: "").put("status","installing")
            record(c,row)
            current.value = "Installing ${t.repository}"
            val installedResult = shizuku.deployVerified(t.packageName,apk) { allowed(c,request) }
            row.put("install_result",installedResult)
            // Read back the actual installed version, even if transport reported an error.
            val after = packageInfo(c,t.packageName)
            installedOk = version(after) == r.version && signers(after) == signers(incoming)
            if (installedOk) row.put("installed_at_ms",System.currentTimeMillis()).put("status","installed")
            else row.put("status",installedResult)
            record(c,row)
            if (installedOk || installedResult == "install_failed_after_stop") {
                val component = c.packageManager.getLaunchIntentForPackage(t.packageName)?.component?.flattenToString()
                if (component != null && component.matches(Regex("[A-Za-z0-9_.$/]+")) && allowed(c,request)) {
                    current.value = "Launching ${t.repository}"
                    val response = shizuku.execVerified("am start -W --user 0 -n '$component'",15000)
                    val launched = response.lineSequence().any { it.trim() == "Status: ok" }
                    row.put("launch_result",if (launched) "launched" else "launch_unverified")
                    if (installedOk && launched) row.put("status","launched")
                    record(c,row)
                    if (installedOk && launched) {
                        current.value = "Checking ${t.repository}"
                        delay(5000)
                        suspend fun capture(block: suspend () -> JSONObject): JSONObject = try { withTimeoutOrNull(15000) { block() } ?: JSONObject().put("status","unavailable") }
                            catch (e: CancellationException) { throw e } catch (_: Exception) { JSONObject().put("status","unavailable") }
                        val uidMap = mapOf(t.packageName to (after.applicationInfo?.uid?.toString() ?: ""))
                        val diagnostics = JSONObject().put("runtime",capture { AppRuntimeDiagnostics.inspect(t.packageName) })
                            .put("cpu",capture { PerformanceDiagnostics.cpu(t.packageName,10) })
                            .put("crashes_anrs",capture { CrashTriageDiagnostics.summarize(LogMonitorService.readOnDemand().filter { it.epochMillis >= row.optLong("installed_at_ms") },t.packageName,uidMap,10) })
                        // Already holding the exclusive maintenance lane: do not queue a nested session.
                        val uiSmoke = if (allowed(c,request)) runCatching {
                            UiAutomationService.connected?.smoke(t.packageName)
                                ?: JSONObject().put("status","skipped").put("reason","local_authorization_required")
                        }.getOrElse { JSONObject().put("status","unavailable") }
                        else JSONObject().put("status","skipped").put("reason","authorization_or_device_state")
                        row.put("ui_smoke",uiSmoke)
                        request.uiPlan?.let { plan ->
                            current.value = "Running UI test for ${t.repository}"
                            val service = UiAutomationService.connected
                            val testResult = if (allowed(c,request) && service != null && service.available() &&
                                service.targetAuthorized(t.packageName)) runCatching {
                                service.runTest("deployment:"+request.id,t.packageName,plan) {
                                    allowed(c,request) && service.available() && service.targetAuthorized(t.packageName)
                                }
                            }.getOrElse { JSONObject().put("status","unavailable").put("reason","ui_test_interrupted") }
                            else JSONObject().put("status","skipped").put("reason","authorization_or_device_state")
                            row.put("ui_test",testResult)
                        }
                        row.put("diagnostics",diagnostics).put("status","installed_and_sampled")
                    }
                } else row.put("launch_result","deferred")
            }
            revision.value++
        } catch (e: CancellationException) {
            row.put("status",if(installedOk) "installed_diagnostics_interrupted" else "interrupted_verify_installed_version")
            throw e
        } catch (e: Exception) {
            row.put("status",if(installedOk) "installed_followup_failed" else "failed_verify_installed_version")
                .put("detail",e.message?.takeIf { it in SAFE_REASONS } ?: e.javaClass.simpleName)
            throw e
        } finally {
            row.put("finished_at_ms",System.currentTimeMillis())
            try { record(c,row) } finally { stage.deleteRecursively() }
        }
    }
}
