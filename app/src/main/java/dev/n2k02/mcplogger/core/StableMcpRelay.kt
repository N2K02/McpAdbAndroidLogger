package dev.n2k02.mcplogger.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * Optional stable Cloudflare Workers facade for the embedded Quick Tunnel.
 *
 * Workers stores per-installation tunnel routes and dedicated relay keys, never
 * Logcat or phone OAuth credentials. User-supplied DEVICE_TOKEN stays app-private.
 * Registration happens only after cloudflared confirms its edge connection.
 */
object StableMcpRelay {
    private const val PREFS = "mcp_logger"
    private const val ENDPOINT = "stable_relay_mcp_url"
    private const val DEVICE_KEY = "stable_relay_device_key"
    private val connectorStatus = MutableStateFlow(McpConnectorStatus.unknown)
    internal val connectors = connectorStatus.asStateFlow()
    @Volatile internal var failureDetail = ""
        private set
    internal fun clearConnectorStatus() { connectorStatus.value = McpConnectorStatus.unknown }

    /** A GitHub Pages website is NOT an MCP proxy. Only a deployed Worker works. */
    internal fun validPublicUrl(raw: String): Boolean = try {
        val uri = URI(raw.trim())
        uri.scheme == "https" &&
            uri.host != null && uri.host.lowercase().endsWith(".workers.dev") &&
            uri.host.length > ".workers.dev".length &&
            uri.rawPath == "/mcp" && uri.port == -1 &&
            uri.userInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
            uri.rawAuthority == uri.host
    } catch (_: Exception) { false }

    private fun preferences(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun savedUrl(context: Context): String =
        preferences(context).getString(ENDPOINT, "").orEmpty()

    fun savedKey(context: Context): String =
        preferences(context).getString(DEVICE_KEY, "").orEmpty()

    /** The app can use Quick Tunnel without configuring a permanent relay. */
    fun publicMcpUrl(context: Context): String? =
        savedUrl(context).takeIf { validPublicUrl(it) && savedKey(context).length >= 32 }

    /** No network calls or key rotation when the user saves settings. */
    fun save(context: Context, publicUrl: String, deviceKey: String): Boolean {
        val url = publicUrl.trim()
        val key = deviceKey.trim()
        if (url.isEmpty() && key.isEmpty()) {
            preferences(context).edit().remove(ENDPOINT).remove(DEVICE_KEY).apply()
            clearConnectorStatus()
            return true
        }
        if (!validPublicUrl(url) || key.length !in 32..256 ||
            key.any { it.isWhitespace() || it.code < 33 || it.code > 126 }) return false
        preferences(context).edit()
            .putString(ENDPOINT, url)
            .putString(DEVICE_KEY, key)
            .apply()
        clearConnectorStatus()
        return true
    }

    internal fun registrationFailure(code: Int): String = when (code) {
        401 -> "HTTP 401 · check server access key"
        403 -> "HTTP 403 · device registration rejected"
        429 -> "HTTP 429 · retrying"
        else -> "HTTP $code · retrying"
    }

    /**
     * Fail closed if the Worker cannot be updated; never claim the stable URL
     * is online when it may point to an old tunnel on another device.
     */
    fun publish(context: Context, quickUrl: String, current: () -> Boolean = { true }): Boolean {
        if (!current()) return false
        val publicUrl = publicMcpUrl(context) ?: return false
        val quick = runCatching { URI(quickUrl) }.getOrNull() ?: return false
        if (quick.scheme != "https" || quick.rawPath != "/mcp" ||
            quick.userInfo != null || quick.port != -1 ||
            quick.rawQuery != null || quick.rawFragment != null ||
            !QuickMcpTunnel.validHostname(quick.host ?: "")) return false
        val connection = (URL(publicUrl.removeSuffix("/mcp") + "/register")
            .openConnection() as HttpURLConnection)
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 8000
            connection.readTimeout = 8000
            connection.instanceFollowRedirects = false
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Authorization", "Bearer " + savedKey(context))
            val payload = McpDeviceIdentity.details(context).put("mcpUrl", quickUrl)
                .put("relay_key", McpDeviceIdentity.relayKey(context))
                // Retain the wire field for compatibility with earlier experimental Workers.
                .put("shared", true).toString()
            connection.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (!current()) return false
            if (code != 200) {
                failureDetail = registrationFailure(code)
                MonitorState.error("Relay registration: HTTP $code")
                false
            } else {
                val registration = JSONObject(connection.inputStream.bufferedReader().use { reader ->
                    val chars = CharArray(513)
                    var used = 0
                    while (used < chars.size) {
                        val read = reader.read(chars, used, chars.size - used)
                        if (read < 0) break
                        used += read
                    }
                    require(used <= 512)
                    String(chars, 0, used)
                })
                if (!current()) return false
                val ok = registration.optBoolean("ok", false)
                if (ok) connectorStatus.value = McpConnectorStatus.from(registration)
                failureDetail = if (ok) "" else "Invalid registration response"
                ok
            }
        } catch (error: Exception) {
            if (current()) {
                failureDetail = error.javaClass.simpleName
                MonitorState.error("Relay registration: " + failureDetail)
            }
            false
        }
        finally { connection.disconnect() }
    }
}
