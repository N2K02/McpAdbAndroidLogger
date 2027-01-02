package dev.n2k02.mcplogger.core

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject

/** Local Android consent; no arbitrary coordinates, input text, screenshot or remote shell. */
class UiAutomationService : AccessibilityService() {
    private val proof = UiObservationProof()
    @Volatile private var interrupted = false
    override fun onServiceConnected() {
        super.onServiceConnected()
        interrupted=false
        connected=this
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if(event?.eventType==AccessibilityEvent.TYPE_TOUCH_INTERACTION_START) {
            proof.clear()
            UiAutomationLane.queue.clear()
        }
    }
    override fun onInterrupt() {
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
    private class Capture(val entries: List<Entry>,val data: JSONArray,val fingerprint: String): AutoCloseable {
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
            var index=0
            while(index<entries.size) {
                val (id,node)=entries[index++]
                if(node.packageName?.toString()!=pkg || node.isPassword ||
                    (Build.VERSION.SDK_INT>=34 && node.isAccessibilityDataSensitive)) return null
                if(node.isVisibleToUser) {
                    val bounds=Rect().also { node.getBoundsInScreen(it) }
                    val actions=JSONArray()
                    if(node.isEnabled && !node.isEditable) for((name,code) in ACTIONS)
                        if(node.actionList.any { it.id==code }) actions.put(name)
                    val row=JSONObject().put("node_id",id)
                        .put("class",node.className?.toString()?.take(100).orEmpty())
                        .put("resource_id",node.viewIdResourceName?.take(180).orEmpty())
                        .put("enabled",node.isEnabled).put("checked",node.isChecked)
                        .put("checkable",node.isCheckable).put("selected",node.isSelected)
                        .put("editable",node.isEditable).put("actions",actions)
                        .put("bounds",JSONArray(listOf(bounds.left,bounds.top,bounds.right,bounds.bottom)))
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
            return Capture(entries,data,IncidentEvidence.digest(root.windowId.toString()+"|"+data.toString()))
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
    internal fun act(session: String,pkg: String,snapshot: String,nodeId: String,action: String,permitted: ()->Boolean): JSONObject {
        readiness(pkg)?.let { proof.clear(); return unavailable(it) }
        val code=ACTIONS[action] ?: return unavailable("unsupported_action")
        val accepted=capture(pkg)?.use { current ->
            if(!proof.consume(session,snapshot,current.fingerprint,SystemClock.elapsedRealtime())) return unavailable("stale_snapshot")
            val node=current.entries.singleOrNull { it.id==nodeId }?.node ?: return unavailable("component_not_found")
            if(!permitted() || !ready(pkg) || !node.refresh() || !node.isVisibleToUser ||
                node.packageName?.toString()!=pkg || node.isPassword || node.isEditable ||
                (Build.VERSION.SDK_INT>=34 && node.isAccessibilityDataSensitive) ||
                !node.isEnabled || node.actionList.none { it.id==code }) return unavailable("action_rejected")
            node.performAction(code)
        } ?: run { proof.clear(); return unavailable("target_not_ready_or_private") }
        val next=if(permitted()) observe(session,pkg) else unavailable("session_ended")
        return JSONObject().put("status",if(accepted) "action_accepted" else "action_rejected")
            .put("action_accepted",accepted).put("effect_verified",false)
            .put("observation",next).put("next","observe_ui").put("retry_after_ms",500)
    }
    companion object {
        @Volatile internal var connected: UiAutomationService?=null
            private set
        private val ACTIONS=mapOf("click" to AccessibilityNodeInfo.ACTION_CLICK,
            "long_click" to AccessibilityNodeInfo.ACTION_LONG_CLICK,
            "scroll_forward" to AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
            "scroll_backward" to AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
    }
}
