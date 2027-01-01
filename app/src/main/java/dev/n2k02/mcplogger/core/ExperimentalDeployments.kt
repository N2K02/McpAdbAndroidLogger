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
    private data class Request(val remote: Boolean, val url: String?, val deadline: Long = android.os.SystemClock.elapsedRealtime() + 24 * 60 * 60 * 1000L)
    private val queued = linkedMapOf<String,Request>()
    private val loop = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var transfer: VerifiedUpdateSession? = null
    val current = MutableStateFlow("Idle")
    val revision = MutableStateFlow(0)
    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun config(c: Context) = prefs(c).getString("targets","").orEmpty()
    fun enabled(c: Context) = prefs(c).getBoolean("enabled",false)
    fun remote(c: Context) = prefs(c).getBoolean("remote",false)
    private fun channelKey(t: DeploymentTarget) = "channel:${t.repository}:${t.packageName}"
    fun targets(c: Context) = runCatching { DeploymentPolicy.targets(config(c)).map { t ->
        val channel = prefs(c).getString(channelKey(t), ReleaseChannel.EXPERIMENTAL.name)
        t.copy(channel = ReleaseChannel.entries.firstOrNull { it.name == channel } ?: ReleaseChannel.DISABLED)
    } }.getOrDefault(emptyList())
    @Synchronized fun setChannel(c: Context, t: DeploymentTarget, channel: ReleaseChannel) {
        check(t in targets(c))
        check(prefs(c).edit().putString(channelKey(t),channel.name).commit())
        cancelTransfer()
        synchronized(queued) { queued.remove(t.packageName) }
        revision.value++
        wake.trySend(Unit)
    }
    fun lastCheck(c: Context, pkg: String) = prefs(c).getString("check:$pkg","Not checked").orEmpty()
    @Synchronized fun setApproval(c: Context, target: DeploymentTarget, approved: Boolean) {
        if (approved) {
            val info = c.packageManager.getApplicationInfo(target.packageName, 0)
            require(info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0 && c.packageManager.getLaunchIntentForPackage(target.packageName) != null)
        }
        val next = DeploymentPolicy.approvedTargets(targets(c),target,approved)
        val edit = prefs(c).edit().putString("targets",next.joinToString("\n") { "${it.repository}=${it.packageName}" })
        if (approved) edit.putString(channelKey(target),target.channel.name) else edit.remove(channelKey(target))
        check(edit.commit())
        cancelTransfer()
        synchronized(queued) { queued.remove(target.packageName) }
        revision.value++
        wake.trySend(Unit)
    }
    @Synchronized fun setControls(c: Context, on: Boolean, remoteOn: Boolean) = configure(c,config(c),on,remoteOn)
    @Synchronized fun configure(c: Context, text: String, on: Boolean, remoteOn: Boolean) {
        DeploymentPolicy.targets(text)
        // No approved targets is a safe idle state.
        check(prefs(c).edit().putString("targets",text).putBoolean("enabled",on).putBoolean("remote",remoteOn).commit())
        cancelTransfer()
        synchronized(queued) { queued.clear() }
        revision.value++
        wake.trySend(Unit)
    }
    fun cancelTransfer() { transfer?.cancel() }
    private fun allowed(c: Context, target: DeploymentTarget, remoteRequest: Boolean): Boolean =
        (if (remoteRequest) remote(c) else enabled(c)) && target.channel != ReleaseChannel.DISABLED && target in targets(c) && MonitorState.foregroundServiceActive.value &&
        !LogMonitorService.quitLifecycle.quitting && !AdbRecoverySettings.manuallyQuit(c) &&
        android.os.Process.myUid() / 100000 == 0 &&
        c.getSystemService(PowerManager::class.java)?.isInteractive == true &&
        c.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false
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
    fun status(c: Context, includeHistory: Boolean = false): JSONObject = JSONObject().put("enabled",enabled(c)).put("remote_enabled",remote(c))
        .put("activity",current.value).apply {
            if (includeHistory || remote(c)) {
                put("queued_packages",JSONArray(synchronized(queued) { queued.keys.toList() }))
                put("targets",JSONArray().apply { targets(c).forEach { t ->
                    put(JSONObject().put("repository",DeploymentPolicy.fullRepository(t.repository)).put("package_name",t.packageName)
                        .put("channel",t.channel.name.lowercase()).put("approved",true).put("eligible_for_mcp",remote(c) && t.channel != ReleaseChannel.DISABLED).put("last_check",prefs(c).getString("check:${t.packageName}","Not checked")))
                } })
                put("history",JSONArray(history(c).take(if (includeHistory) 40 else 5)))
            }
        }
    fun queue(c: Context, pkg: String, remoteRequest: Boolean, apkUrl: String? = null): JSONObject {
        val target = targets(c).firstOrNull { it.packageName == pkg && it.channel != ReleaseChannel.DISABLED }
        if (target == null || !(if (remoteRequest) remote(c) else enabled(c)))
            return JSONObject().put("status","not_authorized")
        if (apkUrl != null && DeploymentPolicy.urlTag(target, apkUrl) == null)
            return JSONObject().put("status","unapproved_release_url")
        if (!MonitorState.foregroundServiceActive.value) return JSONObject().put("status","logger_service_stopped")
        synchronized(queued) { queued[pkg] = Request(remoteRequest,apkUrl) }
        wake.trySend(Unit)
        return JSONObject().put("status","queued").put("package_name",pkg)
    }
    suspend fun runLoop(c: Context) {
        if (!loop.compareAndSet(false,true)) return
        var cursor = 0
        try {
            // Remove only private staging left by a prior process death.
            File(c.cacheDir,"experimental-deployment").deleteRecursively()
            while (currentCoroutineContext().isActive) {
                val list = targets(c).filter { it.channel != ReleaseChannel.DISABLED }
                val request = synchronized(queued) { queued.entries.firstOrNull()?.let { it.key to it.value }?.also { queued.remove(it.first) } }
                val target = if (request != null) list.firstOrNull { it.packageName == request.first }
                    else if (!enabled(c) || list.isEmpty()) null else list[(cursor++ and Int.MAX_VALUE) % list.size]
                if (target != null && allowed(c,target,request?.second?.remote == true)) {
                    try { deploy(c,target,request != null,request?.second?.remote == true,request?.second?.url) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { checkResult(c,target,e.message?.takeIf { it in SAFE_REASONS } ?: e.javaClass.simpleName) }
                    finally { current.value = "Idle" }
                } else if (target != null && request != null) {
                    val pending = request.second
                    if (pending.deadline > android.os.SystemClock.elapsedRealtime() && target in targets(c) &&
                        (if (pending.remote) remote(c) else enabled(c))) {
                        synchronized(queued) { if (!queued.containsKey(target.packageName)) queued[target.packageName] = pending }
                        checkResult(c,target,"Waiting for device readiness")
                        withTimeoutOrNull(30_000L) { wake.receive() }
                        continue
                    }
                    checkResult(c,target,"Request expired or no longer authorized")
                }
                // Drain explicit requests before returning to rate-limited discovery.
                if (synchronized(queued) { queued.isNotEmpty() }) continue
                withTimeoutOrNull(300_000L) { wake.receive() }
            }
        } finally { cancelTransfer(); loop.set(false); current.value = "Idle" }
    }
    private val SAFE_REASONS = setOf("No green experimental release","App is not installed","Shizuku not ready","NetworkCore unavailable","Release no longer authorized","APK verification failed","Installation failed","Launch failed","No newer experimental APK","GitHub metadata unavailable")
    private fun checkResult(c: Context,t: DeploymentTarget,detail: String) {
        prefs(c).edit().putString("check:${t.packageName}",detail).apply()
        revision.value++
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
    private fun verify(c: Context,t: DeploymentTarget,r: DeploymentRelease,file: File): android.content.pm.PackageInfo {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val b = ByteArray(65536); while (true) { val n = input.read(b); if (n < 0) break; md.update(b,0,n) } }
        val hash = md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        check(file.length() == r.size && hash == r.sha) { "APK verification failed" }
        val installed = packageInfo(c,t.packageName)
        val incoming = c.packageManager.getPackageArchiveInfo(file.absolutePath,flags) ?: error("APK verification failed")
        val oldSigners = signers(installed)
        check(incoming.packageName == t.packageName && version(incoming) == r.version && r.version > version(installed) &&
            oldSigners.isNotEmpty() && signers(incoming) == oldSigners) { "APK verification failed" }
        return incoming
    }
    private fun find(c: Context,t: DeploymentTarget,installed: Long, apkUrl: String?): DeploymentRelease? {
        val repo = DeploymentPolicy.fullRepository(t.repository)
        val a = if (apkUrl != null) {
            val tag = requireNotNull(DeploymentPolicy.urlTag(t,apkUrl))
            JSONArray().put(JSONObject(github("$repo/releases/tags/$tag")))
        } else JSONArray(github("$repo/releases?per_page=30"))
        val candidates = (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let { json -> DeploymentPolicy.release(t,json,installed) } }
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
    private suspend fun deploy(c: Context,t: DeploymentTarget,explicit: Boolean,remoteRequest: Boolean,apkUrl: String?) {
        current.value = "Checking ${t.repository}"
        val installed = try { packageInfo(c,t.packageName) } catch (_: PackageManager.NameNotFoundException) { error("App is not installed") }
        check(installed.applicationInfo?.let { it.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0 } == true &&
            c.packageManager.getLaunchIntentForPackage(t.packageName) != null) { "App is not installed" }
        val shizuku = ShizukuHostAdapter.current()?.takeIf { it.state.value.connected } ?: error("Shizuku not ready")
        val r = find(c,t,version(installed),apkUrl) ?: run { checkResult(c,t,"No newer ${t.channel.label.lowercase()} APK"); return }
        if (!explicit && history(c).any { it.optString("package_name") == t.packageName && it.optLong("new_version_code") == r.version }) {
            checkResult(c,t,"Already attempted; use Check now to retry"); return
        }
        check(allowed(c,t,remoteRequest)) { "Release no longer authorized" }
        val stage = File(c.cacheDir,"experimental-deployment").canonicalFile
        check(!stage.exists() && stage.mkdirs())
        val row = JSONObject().put("id",java.util.UUID.randomUUID().toString()).put("package_name",t.packageName)
            .put("repository",DeploymentPolicy.fullRepository(t.repository)).put("channel",t.channel.label).put("apk",r.name).put("tag",r.tag).put("run_number",r.run)
            .put("built_commit",r.commit).put("old_version",installed.versionName ?: "").put("old_version_code",version(installed))
            .put("new_version_code",r.version).put("sha256",r.sha).put("size_bytes",r.size).put("release_notes",r.notes)
            .put("started_at_ms",System.currentTimeMillis()).put("status","downloading")
        record(c,row)
        var installedOk = false
        try {
            current.value = "Downloading ${t.repository}"
            val complete = File(stage,"complete.part")
            val session = AndroidVerifiedUpdateTransfer.open(c,VerifiedUpdateRequest(r.url,r.size,r.sha,stage,complete,r.size * 3 + 1024L*1024)) {
                allowed(c,t,remoteRequest)
            }
            transfer = session
            val outcome = try { session.use { it.execute { n -> current.value = "Downloading ${t.repository} · ${n*100/r.size}%" } } } finally { transfer = null }
            check(outcome == VerifiedUpdateOutcome.Complete) { "NetworkCore unavailable" }
            val apk = File(stage,"verified.apk")
            check(complete.renameTo(apk))
            val incoming = verify(c,t,r,apk)
            row.put("new_version",incoming.versionName ?: "").put("status","installing")
            record(c,row)
            current.value = "Installing ${t.repository}"
            val installedResult = shizuku.deployVerified(t.packageName,apk) { allowed(c,t,remoteRequest) }
            row.put("install_result",installedResult)
            // Read back the actual installed version, even if transport reported an error.
            val after = packageInfo(c,t.packageName)
            installedOk = version(after) == r.version && signers(after) == signers(incoming)
            if (installedOk) row.put("installed_at_ms",System.currentTimeMillis()).put("status","installed")
            else row.put("status",installedResult)
            record(c,row)
            if (installedOk || installedResult == "install_failed_after_stop") {
                val component = c.packageManager.getLaunchIntentForPackage(t.packageName)?.component?.flattenToString()
                if (component != null && component.matches(Regex("[A-Za-z0-9_.$/]+")) && allowed(c,t,remoteRequest)) {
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
                        row.put("diagnostics",diagnostics).put("status","installed_and_sampled")
                    }
                } else row.put("launch_result","deferred")
            }
            checkResult(c,t,row.optString("status"))
        } catch (e: CancellationException) {
            row.put("status",if(installedOk) "installed_diagnostics_interrupted" else "interrupted_verify_installed_version")
            throw e
        } catch (e: Exception) {
            row.put("status",if(installedOk) "installed_followup_failed" else "failed_verify_installed_version")
                .put("detail",e.message?.takeIf { it in SAFE_REASONS } ?: e.javaClass.simpleName)
            throw e
        } finally {
            row.put("finished_at_ms",System.currentTimeMillis())
            record(c,row)
            stage.deleteRecursively()
        }
    }
}
