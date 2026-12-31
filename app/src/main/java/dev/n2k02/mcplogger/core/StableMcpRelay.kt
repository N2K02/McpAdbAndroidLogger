package dev.n2k02.mcplogger.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.InputStream
import dev.n2k02.networkcore.ArneHttp
import dev.n2k02.networkcore.ArneHttpDiagnostics
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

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
    /** How long the Worker keeps a route without a renewal. */
    @Volatile internal var routeTtlMs = RelayHeartbeat.DEFAULT_ROUTE_TTL_MS
        private set
    private val http = ArneHttp()
    private val registrationLock = Any()
    private var activeRegistration: ArneHttp.Cancellation? = null
    private val registrationLimits = ArneHttp.Limits(2048, 2048, 160, 8000, 8000, 16000, 0)

    internal fun clearConnectorStatus() {
        val old = synchronized(registrationLock) {
            val cancel = activeRegistration
            activeRegistration = null
            connectorStatus.value = McpConnectorStatus.unknown
            cancel
        }
        old?.cancelAsync()
    }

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

    // These exact strings are the deployed Worker's bounded, constant errors.
    // Never show arbitrary response text: it can contain secrets or HTML.
    internal fun registrationFailure(code: Int, response: String? = null): String = when (code) {
        400 -> when (response?.trim()) {
            "Invalid JSON" -> "HTTP 400 · Worker rejected registration JSON"
            "Unsupported tunnel URL", "Unsupported tunnel" -> "HTTP 400 · Worker rejected tunnel URL"
            "Invalid device identity" -> "HTTP 400 · Worker rejected device identity"
            else -> "HTTP 400 · registration rejected (unknown reason)"
        }
        401 -> "HTTP 401 · check server access key"
        403 -> "HTTP 403 · device registration rejected"
        409 -> when (response?.trim()) {
            "Device registry full" -> "HTTP 409 · device registry full"
            "Upgrade Android Logger for device registration", "Upgrade this phone before registering" ->
                "HTTP 409 · Worker requires device registration"
            else -> "HTTP 409 · registration conflict"
        }
        413 -> "HTTP 413 · registration too large"
        429 -> "HTTP 429 · retrying"
        else -> "HTTP $code · retrying"
    }

    internal fun boundedResponse(input: InputStream?): String? = input?.use { stream ->
        val bytes = ByteArray(161)
        var used = 0
        while (used < bytes.size) {
            val count = stream.read(bytes, used, bytes.size - used)
            if (count <= 0) break
            used += count
        }
        if (used > 160) null else String(bytes, 0, used, Charsets.UTF_8)
    }

    private val deviceIdPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val relayKeyPattern = Regex("[0-9a-f-]{72}")

    internal fun identityFailure(deviceId: String, relayKey: String): String? = when {
        !deviceIdPattern.matches(deviceId) -> "Stored device ID has invalid format"
        !relayKeyPattern.matches(relayKey) -> "Stored device relay key has invalid format"
        else -> null
    }

    internal fun registrationBytes(identity: JSONObject, quickUrl: String, relayKey: String): ByteArray {
        // Do not change the persistent ID or relay key to repair a failed request.
        check(identityFailure(identity.optString("device_id"), relayKey) == null)
        val bytes = identity.put("mcpUrl", quickUrl).put("relay_key", relayKey)
            .put("shared", true).toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= 2048)
        return bytes
    }

    internal fun registrationRequest(publicUrl: String, token: String, bytes: ByteArray): ArneHttp.Request {
        require(validPublicUrl(publicUrl) && token.length in 32..256 &&
            token.none { it.isWhitespace() || it.code < 33 || it.code > 126 })
        return ArneHttp.Request.post(publicUrl.trim().removeSuffix("/mcp") + "/register",
            ArneHttp.Hosts.exact(URI(publicUrl.trim()).host), ArneHttp.Operation.RELAY_REGISTER,
            mapOf("Authorization" to "Bearer $token", "Content-Type" to "application/json; charset=utf-8",
                "Accept" to "application/json, text/plain"), bytes, registrationLimits)
    }

    internal fun decodeRegistration(bytes: ByteArray): JSONObject {
        // Preserve the existing 512 UTF-16-unit cap, also reject malformed UTF-8.
        val response = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        require(response.length <= 512)
        return JSONObject(response)
    }

    /**
     * Fail closed if the Worker cannot be updated; never claim the stable URL
     * is online when it may point to an old tunnel on another device.
     */
    fun publish(context: Context, quickUrl: String, current: () -> Boolean = { true }): Boolean {
        if (!current()) return false
        val publicUrl = publicMcpUrl(context) ?: return false
        val quick = runCatching { URI(quickUrl) }.getOrNull() ?: return rejectLocal("Invalid tunnel URL", current)
        if (quick.scheme != "https" || quick.rawPath != "/mcp" ||
            quick.userInfo != null || quick.port != -1 ||
            quick.rawQuery != null || quick.rawFragment != null ||
            !QuickMcpTunnel.validHostname(quick.host ?: "")) return rejectLocal("Invalid tunnel URL", current)
        val identity = McpDeviceIdentity.details(context)
        val relayKey = McpDeviceIdentity.relayKey(context)
        identityFailure(identity.optString("device_id"), relayKey)?.let { return rejectLocal(it, current) }
        val bytes = registrationBytes(identity, quickUrl, relayKey)
        val request = runCatching { registrationRequest(publicUrl, savedKey(context), bytes) }
            .getOrElse { return rejectLocal("Invalid registration request", current) }
        val cancel = ArneHttp.Cancellation()
        val previous = synchronized(registrationLock) {
            val old = activeRegistration
            activeRegistration = cancel
            old
        }
        previous?.cancelAsync()
        // Don't call current() while holding registrationLock: QuickMcpTunnel
        // Stop holds its own lock when clearing connector status.
        fun stillCurrent(): Boolean = current() &&
            synchronized(registrationLock) { activeRegistration === cancel }
        return try {
            if (!stillCurrent()) return false
            val result = http.execute(request, cancel, ::stillCurrent, ArneHttpDiagnostics.sink())
            if (!stillCurrent()) return false
            val code = result.status
            val reason = if (code == 400 || code == 409)
                boundedResponse(result.body().inputStream()) else null
            val registration = if (code == 200 && result.successful())
                decodeRegistration(result.body()) else null
            if (!current()) return false
            synchronized(registrationLock) {
                if (activeRegistration !== cancel) return false
                if (code != 200 || !result.successful()) {
                    failureDetail = if (code != 0 && code != 200) registrationFailure(code, reason)
                        else "Registration transport: " + result.failure.name
                    MonitorState.error("Relay registration: " + failureDetail)
                    false
                } else {
                    val reply = checkNotNull(registration)
                    val ok = reply.optBoolean("ok", false)
                    if (ok) {
                        connectorStatus.value = McpConnectorStatus.from(reply)
                        routeTtlMs = RelayHeartbeat.routeTtlMs(reply.optLong("route_ttl_ms", 0L))
                    }
                    failureDetail = if (ok) "" else "Invalid registration response"
                    ok
                }
            }
        } catch (error: Exception) {
            if (current()) synchronized(registrationLock) {
                if (activeRegistration === cancel) {
                    failureDetail = error.javaClass.simpleName
                    MonitorState.error("Relay registration: " + failureDetail)
                }
            }
            false
        } finally {
            synchronized(registrationLock) {
                if (activeRegistration === cancel) activeRegistration = null
            }
            cancel.cancelAsync()
        }
    }
    private fun rejectLocal(reason: String, current: () -> Boolean): Boolean {
        if (current()) {
            failureDetail = reason
            MonitorState.error("Relay registration: " + reason)
        }
        return false
    }

}
