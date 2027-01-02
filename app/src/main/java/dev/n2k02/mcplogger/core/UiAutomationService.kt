package dev.n2k02.mcplogger.core

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Rect
import android.graphics.Bitmap
import android.content.Intent
import android.os.Bundle
import android.util.Base64
import androidx.annotation.RequiresApi
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.Executor
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject

/** Local Android consent; bounded same-signer app actions and window-only images; no arbitrary coordinates or remote shell. */
class UiAutomationService : AccessibilityService() {
    private val proof = UiObservationProof()
    private val interactionEpoch = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var interrupted = false
    override fun onServiceConnected() {
        super.onServiceConnected()
        interrupted=false
        connected=this
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if(event?.eventType==AccessibilityEvent.TYPE_TOUCH_INTERACTION_START) {
            interactionEpoch.incrementAndGet()
            proof.clear()
            UiAutomationLane.queue.clear()
        }
    }
    override fun onInterrupt() {
        interactionEpoch.incrementAndGet()
        interrupted=true
        proof.clear()
        UiAutomationLane.queue.clear()
    }
    override fun onDestroy() {
        if(connected===this) connected=null
        onInterrupt()
        super.onDestroy()
    }
    internal fun available(): Boolean = connected === this && !interrupted &&
        MonitorState.foregroundServiceActive.value && !LogMonitorService.quitLifecycle.quitting

    internal fun targetAuthorized(pkg: String): Boolean = runCatching {
        val info=packageManager.getApplicationInfo(pkg,0)
        UiAutomationPolicy.permitted(pkg,packageManager.checkSignatures(packageName,pkg)==PackageManager.SIGNATURE_MATCH,
            info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)!=0,packageName)
    }.getOrDefault(false)

    private fun readiness(pkg: String): String? = when {
        !available() -> "local_authorization_required"
        !targetAuthorized(pkg) -> "target_not_authorized"
        getSystemService(PowerManager::class.java)?.isInteractive!=true ||
            getSystemService(KeyguardManager::class.java)?.isDeviceLocked!=false -> "screen_locked_or_off"
        else -> null
    }
    private fun ready(pkg: String) = readiness(pkg) == null
    private data class Entry(val id: String,val node: AccessibilityNodeInfo)
    private class Capture(val entries: List<Entry>,val data: JSONArray,val fingerprint: String,val windowId: Int,val editable: Boolean): AutoCloseable {
        @Suppress("DEPRECATION") // Required on API 26-32.
        override fun close() { entries.forEach { it.node.recycle() } }
    }
    private fun unavailable(reason: String)=JSONObject().put("status",reason)
        .put("next",when(reason) {
            "local_authorization_required","target_not_authorized","screen_locked_or_off","session_ended" -> "end_ui_session"
            else -> "observe_ui"
        }).put("retry_after_ms",750)

    @Suppress("DEPRECATION") // Recycle handles on API 26-32.
    private fun capture(pkg: String): Capture? {
        if(!ready(pkg)) return null
        val root=rootInActiveWindow ?: return null
        val entries=mutableListOf(Entry("0",root))
        var success=false
        try {
            if(root.packageName?.toString()!=pkg || !root.isVisibleToUser) return null
            val window=root.window ?: return null
            val allowed=try { window.type==AccessibilityWindowInfo.TYPE_APPLICATION && window.isActive && window.isFocused }
                finally { window.recycle() }
            if(!allowed) return null
            val data=JSONArray()
            var editable=false
            var index=0
            while(index<entries.size) {
                val (id,node)=entries[index++]
                if(node.packageName?.toString()!=pkg || node.isPassword ||
                    (Build.VERSION.SDK_INT>=34 && node.isAccessibilityDataSensitive)) return null
                if(node.isEditable) editable=true
                if(node.isVisibleToUser) {
                    val bounds=Rect().also { node.getBoundsInScreen(it) }
                    val actions=JSONArray()
                    if(node.isEnabled) for((name,code) in ACTIONS)
                        if(node.actionList.any { it.id==code } && (if(name=="set_text") node.isEditable && node.text.isNullOrBlank() else !node.isEditable)) actions.put(name)
                    val row=JSONObject().put("node_id",id)
                        .put("class",node.className?.toString()?.take(100).orEmpty())
                        .put("resource_id",node.viewIdResourceName?.take(180).orEmpty())
                        .put("enabled",node.isEnabled).put("checked",node.isChecked)
                        .put("checkable",node.isCheckable).put("selected",node.isSelected)
                        .put("editable",node.isEditable).put("actions",actions)
                        .put("bounds",JSONArray(listOf(bounds.left,bounds.top,bounds.right,bounds.bottom)))
                    if(node.isEditable) row.put("has_text",!node.text.isNullOrBlank())
                    if(!node.isEditable) row.put("text",node.text?.toString()?.take(160).orEmpty())
                        .put("description",node.contentDescription?.toString()?.take(160).orEmpty())
                    data.put(row)
                }
                if(node.childCount>250 || (id.count { it=='.' }>=24 && node.childCount>0)) return null
                for(i in 0 until node.childCount) {
                    val child=node.getChild(i) ?: return null
                    entries.add(Entry("$id.$i",child))
                    if(entries.size>250) return null
                }
            }
            if(!ready(pkg)) return null
            success=true
            return Capture(entries,data,IncidentEvidence.digest(root.windowId.toString()+"|"+data.toString()),root.windowId,editable)
        } finally { if(!success) entries.forEach { it.node.recycle() } }
    }
    private fun feedback(session: String,captured: Capture)=JSONObject().put("status","observed")
        .put("snapshot_id",proof.issue(session,captured.fingerprint,SystemClock.elapsedRealtime()))
        .put("snapshot_ttl_ms",15000).put("components",captured.data)
        .put("next","perform_ui_action").put("screen_content","accessibility_components_only")
    internal fun observe(session: String,pkg: String): JSONObject {
        proof.clear()
        readiness(pkg)?.let { return unavailable(it) }
        return capture(pkg)?.use { feedback(session,it) } ?: unavailable("target_not_ready_or_private")
    }
    internal fun act(session: String,pkg: String,snapshot: String,nodeId: String,action: String,text: String?,permitted: ()->Boolean): JSONObject {
        readiness(pkg)?.let { proof.clear(); return unavailable(it) }
        val code=ACTIONS[action] ?: return unavailable("unsupported_action")
        val accepted=capture(pkg)?.use { current ->
            if(!proof.consume(session,snapshot,current.fingerprint,SystemClock.elapsedRealtime())) return unavailable("stale_snapshot")
            val node=current.entries.singleOrNull { it.id==nodeId }?.node ?: return unavailable("component_not_found")
            if(!permitted() || !ready(pkg) || !node.refresh() || !node.isVisibleToUser ||
                node.packageName?.toString()!=pkg || node.isPassword || (if(action=="set_text") !node.isEditable || !node.text.isNullOrBlank() || !UiAutomationPolicy.testText(text.orEmpty()) else node.isEditable) ||
                (Build.VERSION.SDK_INT>=34 && node.isAccessibilityDataSensitive) ||
                !node.isEnabled || node.actionList.none { it.id==code }) return unavailable("action_rejected")
            if(action=="set_text") node.performAction(code,Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,text)
            }) else node.performAction(code)
        } ?: run { proof.clear(); return unavailable("target_not_ready_or_private") }
        val next=if(permitted()) observe(session,pkg) else unavailable("session_ended")
        return JSONObject().put("status",if(accepted) "action_accepted" else "action_rejected")
            .put("action_accepted",accepted).put("effect_verified",false)
            .put("observation",next).put("next","observe_ui").put("retry_after_ms",500)
    }
    internal fun launch(session: String,pkg: String,permitted: ()->Boolean): JSONObject {
        readiness(pkg)?.let { return unavailable(it) }
        if(!permitted()) return unavailable("session_ended")
        // Repeated launch requests do not relaunch an already observed target.
        capture(pkg)?.use { return feedback(session,it).put("launch_status","already_foreground") }
        // Never relaunch if the current target is present but its screen is private or incomplete.
        @Suppress("DEPRECATION")
        val foregroundTarget=rootInActiveWindow?.let { try { it.packageName?.toString()==pkg } finally { it.recycle() } }==true
        if(foregroundTarget) return unavailable("target_not_ready_or_private")
        val intent=packageManager.getLaunchIntentForPackage(pkg) ?: return unavailable("launch_unavailable")
        if(intent.component?.packageName!=pkg || !permitted() || !ready(pkg)) return unavailable("launch_rejected")
        proof.clear()
        return try {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            JSONObject().put("status","launch_requested").put("next","observe_ui").put("retry_after_ms",750)
        } catch (_: Exception) { unavailable("launch_rejected") }
    }

    /** A post-install smoke check stores counts only, not screen text or images. */
    internal fun smoke(pkg: String): JSONObject {
        readiness(pkg)?.let { return JSONObject().put("status","skipped").put("reason",it) }
        return capture(pkg)?.use {
            JSONObject().put("status",if(it.data.length()>0) "observed" else "empty")
                .put("visible_components",it.data.length()).put("assertion","foreground_accessibility_tree")
                .put("functional_test_verified",false)
        } ?: JSONObject().put("status","unavailable").put("reason","target_not_ready_or_private")
    }

    internal fun image(session: String,pkg: String,permitted: ()->Boolean): JSONObject {
        if(Build.VERSION.SDK_INT<34) return unavailable("window_image_unsupported")
        readiness(pkg)?.let { return unavailable(it) }
        if(!permitted()) return unavailable("session_ended")
        val before=capture(pkg)?.use {
            if(it.editable) return unavailable("window_has_editable_fields")
            it.windowId to it.fingerprint
        } ?: return unavailable("target_not_ready_or_private")
        val result=windowImage(before.first) ?: return unavailable("window_image_unavailable_or_secure")
        if(!permitted()) return unavailable("session_ended")
        return capture(pkg)?.use {
            if(it.editable || it.windowId!=before.first || it.fingerprint!=before.second || !permitted())
                return unavailable("stale_snapshot")
            feedback(session,it).put("image_available",true).put("_window_image",result)
        } ?: unavailable("target_not_ready_or_private")
    }

    @RequiresApi(34)
    private fun windowImage(windowId: Int): String? {
        // Callback owns and always closes the hardware buffer, even on timeout.
        val latch=CountDownLatch(1)
        val data=AtomicReference<String?>()
        val accepting=AtomicBoolean(true)
        val executor=Executor { command -> Thread(command,"ui-window-image").apply { isDaemon=true }.start() }
        takeScreenshotOfWindow(windowId, executor, object: TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                val buffer=result.hardwareBuffer
                try {
                    if(!accepting.get() || buffer.width.toLong()*buffer.height>12_000_000L) return
                    val hardware=Bitmap.wrapHardwareBuffer(buffer,result.colorSpace) ?: return
                    try {
                        val scale=minOf(1.0,960.0/maxOf(hardware.width,hardware.height))
                        val small=Bitmap.createScaledBitmap(hardware,maxOf(1,(hardware.width*scale).toInt()),maxOf(1,(hardware.height*scale).toInt()),true)
                        try {
                            val bytes=ByteArrayOutputStream()
                            if(accepting.get() && small.compress(Bitmap.CompressFormat.JPEG,65,bytes) && bytes.size()<=300_000)
                                data.set(Base64.encodeToString(bytes.toByteArray(),Base64.NO_WRAP))
                        } finally { if(small!==hardware) small.recycle() }
                    } finally { hardware.recycle() }
                } catch (_: Exception) { data.set(null) }
                finally { buffer.close(); latch.countDown() }
            }
            override fun onFailure(errorCode: Int) { latch.countDown() }
        })
        return try { if(latch.await(5,TimeUnit.SECONDS)) data.get() else null }
        finally { accepting.set(false) }
    }

    internal fun runTest(session: String,pkg: String,steps: List<UiTestPlan.Step>,permitted: ()->Boolean): JSONObject {
        val results=JSONArray()
        val deadline=SystemClock.elapsedRealtime()+25_000L
        val epoch=interactionEpoch.get()
        fun active()=permitted() && interactionEpoch.get()==epoch && ready(pkg) && SystemClock.elapsedRealtime()<deadline
        fun done(status: String,reason: String)=JSONObject().put("status",status)
            .put("reason",reason).put("steps",results).put("planned_steps",steps.size)
            .put("test_verified",status=="passed").put("next",if(status=="passed") "end_ui_session" else "observe_ui")
        for((index,step) in steps.withIndex()) {
            if(!active()) return done("stopped","session_ended_or_deadline")
            var observation=observe(session,pkg)
            var matches=UiTestPlan.matches(observation.optJSONArray("components"),step)
            // Bounded wait: never keep polling a private or unauthorized UI.
            if(step.operation=="wait_visible") repeat(3) {
                if(matches.isEmpty() && active() && observation.optString("status")=="observed") {
                    Thread.sleep(300)
                    observation=observe(session,pkg)
                    matches=UiTestPlan.matches(observation.optJSONArray("components"),step)
                }
            }
            val row=JSONObject().put("index",index).put("operation",step.operation)
            results.put(row)
            if(!active() || observation.optString("status")!="observed") {
                row.put("status","unavailable")
                return done("stopped","observation_unavailable")
            }
            if(matches.size!=1) {
                row.put("status",if(matches.isEmpty()) "not_found" else "ambiguous")
                return done("failed","selector_not_unique")
            }
            val target=matches.single()
            if(step.operation in UiTestPlan.mutations) {
                val reply=act(session,pkg,observation.optString("snapshot_id"),target.optString("node_id"),step.operation,null,::active)
                if(!reply.optBoolean("action_accepted")) {
                    row.put("status",reply.optString("status","action_rejected"))
                    return done("failed","action_not_accepted")
                }
                row.put("status","action_accepted").put("effect_verified",false)
                Thread.sleep(350)
            } else {
                val passed=UiTestPlan.assertion(target,step.operation)
                row.put("status",if(passed) "assertion_passed" else "assertion_failed")
                if(!passed) return done("failed","assertion_failed")
            }
        }
        return if(active()) done("passed","all_steps_and_assertions_completed") else done("stopped","session_ended_or_deadline")
    }

    companion object {
        @Volatile internal var connected: UiAutomationService?=null
            private set
        private val ACTIONS=mapOf("click" to AccessibilityNodeInfo.ACTION_CLICK,
            "long_click" to AccessibilityNodeInfo.ACTION_LONG_CLICK,
            "scroll_forward" to AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
            "scroll_backward" to AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD,
            "set_text" to AccessibilityNodeInfo.ACTION_SET_TEXT)
    }
}
