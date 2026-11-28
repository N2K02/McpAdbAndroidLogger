package dev.n2k02.mcplogger.core

import android.content.Context
import android.os.Build
import android.provider.Settings
import org.json.JSONObject
import java.util.UUID
import java.security.MessageDigest

/** Installation-scoped identity; no IMEI, serial number or hardware identifiers. */
internal object McpDeviceIdentity {
    private fun prefs(c: Context) = c.getSharedPreferences("mcp_device_identity", Context.MODE_PRIVATE)
    @Synchronized private fun persistent(c: Context, key: String, generate: () -> String): String {
        val p = prefs(c)
        p.getString(key, null)?.let { return it }
        return generate().also { check(p.edit().putString(key, it).commit()) }
    }
    fun id(c: Context) = persistent(c, "id") { UUID.randomUUID().toString() }
    fun relayKey(c: Context) = persistent(c, "relay_key") {
        UUID.randomUUID().toString() + UUID.randomUUID().toString()
    }
    fun alias(c: Context) = prefs(c).getString("alias", "").orEmpty()
    fun setAlias(c: Context, name: String) { prefs(c).edit().putString("alias", clean(name)).apply() }
    fun shared(c: Context) = prefs(c).getBoolean("shared", false)
    fun setShared(c: Context, enabled: Boolean) { prefs(c).edit().putBoolean("shared", enabled).apply() }
    fun claimPrimary(c: Context) = prefs(c).getBoolean("claim_primary", false)
    fun setClaimPrimary(c: Context, enabled: Boolean) { prefs(c).edit().putBoolean("claim_primary", enabled).apply() }
    internal fun clean(value: String) = value.filterNot { it.isISOControl() }.trim().take(80)
    internal fun name(alias: String, system: String, model: String): String =
        listOf(alias, system, model).map(::clean).firstOrNull { it.isNotBlank() } ?: "Android phone"
    fun details(c: Context): JSONObject {
        val system = runCatching { Settings.Global.getString(c.contentResolver, "device_name").orEmpty() }.getOrDefault("")
        return JSONObject().put("device_id", id(c))
            .put("device_name", name(alias(c), system, Build.MODEL))
            .put("manufacturer", clean(Build.MANUFACTURER))
            .put("model", clean(Build.MODEL))
            .put("android_version", clean(Build.VERSION.RELEASE))
    }
    fun acceptsRelay(c: Context, token: String): Boolean =
        shared(c) && token.length == 72 && MessageDigest.isEqual(
            token.toByteArray(Charsets.UTF_8), relayKey(c).toByteArray(Charsets.UTF_8))
}
