package dev.n2k02.mcplogger.core

internal object UiAutomationPolicy {
    val actions = setOf("click", "long_click", "scroll_forward", "scroll_backward", "set_text")
    fun testText(s: String) = s.length in 1..120 && s.isNotBlank() && s.none { it.isISOControl() }
    fun uuid(s: String) = s.matches(Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"))
    fun node(s: String) = s.length in 1..120 && s.matches(Regex("0(?:\\.[0-9]{1,3}){0,24}"))
    fun permitted(pkg: String, sameSigner: Boolean, system: Boolean, logger: String) =
        DeploymentPolicy.validPackage(pkg) && sameSigner && !system &&
        pkg !in setOf(logger,"dev.n2k02.localadb","moe.shizuku.privileged.api")
}
internal class UiObservationProof {
    private data class Proof(val session: String,val id: String,val fingerprint: String,val time: Long)
    private var latest: Proof? = null
    @Synchronized fun issue(session: String,fingerprint: String,now: Long): String =
        java.util.UUID.randomUUID().toString().also { latest=Proof(session,it,fingerprint,now) }
    @Synchronized fun consume(session: String,id: String,fingerprint: String,now: Long): Boolean {
        val p=latest ?: return false
        if(p.session!=session || p.id!=id) return false
        latest=null
        return p.fingerprint==fingerprint && now-p.time in 0..15000L
    }
    @Synchronized fun clear() { latest=null }
}
