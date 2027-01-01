package dev.n2k02.mcplogger.core

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import dev.n2k02.networkcore.ArneHttp
import dev.n2k02.networkcore.ArneHttpDiagnostics
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Cloudflare Quick Tunnel for Android ARM64. Phone stays behind NAT; cloudflared
 * connects outward to Cloudflare and forwards to the authenticated loopback MCP.
 *
 * The trycloudflare.com registration (tunnel ID, secret, hostname) is saved in
 * app-private no-backup storage and reused, so the public URL survives reconnects,
 * network changes, app restarts and reboots. A new URL is only issued when the
 * user rotates it, or when Cloudflare no longer accepts the saved tunnel.
 *
 * Do not claim a URL is live until cloudflared has confirmed an edge registration
 * for that tunnel at least once. No bundled binaries are downloaded at runtime.
 */
object QuickMcpTunnel {
    private const val REGISTER = "https://api.trycloudflare.com/tunnel"
    private const val SAVED = "mcp-quick-tunnel.json"
    private val lock = Any()
    @Volatile private var process: Process? = null
    @Volatile private var edgeConnected = false
    @Volatile private var starting = false
    @Volatile private var stopped = false
    @Volatile private var config: File? = null
    /** elapsedRealtime of the last route the Worker accepted; 0 while it may be missing or stale. */
    @Volatile internal var routeRenewedAt = 0L
        private set
    // Invalidate results from a request that was in flight during Stop/restart.
    private var edgeGeneration = 0L
    private val publicationLock = Any()
    private val healthHttp = ArneHttp()
    private var activeHealth: ArneHttp.Cancellation? = null
    private val healthLimits = ArneHttp.Limits(0, 1024, 0, 5000, 5000, 10000, 0)
    /** True only after cloudflared reports an active edge registration. */
    fun isEdgeConnected(): Boolean = edgeConnected

    internal enum class RelayHealth(val edgeHealthy: Boolean) {
        EDGE_UNAVAILABLE(false), RELAY_UNAVAILABLE(true), CONNECTED(true)
    }

    private fun setEdge(connected: Boolean) = synchronized(lock) {
        if (edgeConnected != connected) edgeGeneration++
        edgeConnected = connected && !stopped
        if (!edgeConnected) {
            activeHealth?.cancelAsync()
            activeHealth = null
        }
    }

    private fun setStatus(message: String) = synchronized(lock) {
        if (!stopped) MonitorState.tunnel.value = message
    }

    /**
     * Reuse the route heartbeat's once-per-minute check to recover a stalled
     * tunnel. Three consecutive offline observations are required; transient
     * network handoffs must not constantly restart the tunnel or rotate its URL.
     * Does not schedule background polling itself.
     */
    internal class OfflineHeartbeatGate(private val missesToRestart: Int = 3) {
        init { require(missesToRestart >= 2) }
        private var misses = 0
        fun onHeartbeat(edgeLive: Boolean): Boolean {
            if (edgeLive) { misses = 0; return false }
            misses++
            if (misses < missesToRestart) return false
            misses = 0
            return true
        }
    }


    /** Saved registration. [confirmed] once Cloudflare accepted a connection for it. */
    internal data class Registration(
        val id: String, val secret: String, val accountTag: String,
        val hostname: String, val confirmed: Boolean,
    ) {
        val mcpUrl get() = "https://" + hostname + "/mcp"
        fun toJson(): String = JSONObject().put("id", id).put("secret", secret)
            .put("account_tag", accountTag).put("hostname", hostname)
            .put("confirmed", confirmed).toString()
        companion object {
            fun fromJson(text: String): Registration? = runCatching {
                val o = JSONObject(text)
                Registration(o.getString("id"), o.getString("secret"),
                    o.getString("account_tag"), o.getString("hostname"),
                    o.optBoolean("confirmed", false)).takeIf { validHostname(it.hostname) }
            }.getOrNull()
        }
    }

    internal fun validHostname(hostname: String) =
        hostname.length <= 253 && hostname.matches(Regex(
            "(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+trycloudflare\\.com", RegexOption.IGNORE_CASE))

    /**
     * Tracks cloudflared's HA connections by connIndex. One failing connection must
     * not mark the tunnel as down while others still serve traffic.
     */
    internal class ConnectionTracker {
        private val live = mutableSetOf<String>()
        var everRegistered = false; private set
        var rejected = false; private set
        val connected get() = live.isNotEmpty()

        /** Returns true when the connected/disconnected state may have changed. */
        fun onLine(line: String): Boolean {
            val index = Regex("connIndex=(\\d+)").find(line)?.groupValues?.get(1) ?: "0"
            return when {
                line.contains("Unauthorized", true) ||
                    line.contains("Invalid tunnel secret", true) ||
                    line.contains("tunnel not found", true) ||
                    line.contains("TunnelNotFound", true) -> {
                    rejected = true; live.clear(); true
                }
                line.contains("Unregistered tunnel connection", true) ||
                    line.contains("Connection terminated", true) ||
                    line.contains("Serve tunnel error", true) ||
                    line.contains("Retrying connection", true) -> {
                    live.remove(index); true
                }
                line.contains("Registered tunnel connection", true) ||
                    line.contains("Connection registered", true) -> {
                    live.add(index); everRegistered = true; true
                }
                else -> false
            }
        }
    }

    private fun savedFile(context: Context) = File(context.noBackupFilesDir, SAVED)

    internal fun loadSaved(context: Context): Registration? =
        savedFile(context).takeIf { it.isFile }?.let { Registration.fromJson(it.readText()) }

    private fun save(context: Context, r: Registration) {
        val f = savedFile(context)
        val staged = File(f.parentFile, f.name + ".tmp")
        try {
            staged.writeText(r.toJson())
            ownerOnly(staged)
            check(staged.renameTo(f)) { "Could not save tunnel registration" }
        } finally { staged.delete() }
    }

    /** Forget the saved URL; the next start registers a new one. */
    fun forget(context: Context) {
        savedFile(context).delete()
        File(context.noBackupFilesDir, "mcp-quick-tunnel-credentials.json").delete()
    }

    private fun ownerOnly(f: File) {
        f.setReadable(false, false); f.setReadable(true, true)
        f.setWritable(false, false); f.setWritable(true, true)
    }

    /**
     * Supervises cloudflared until [stop]: restarts it with backoff after it exits
     * or loses all connections, reusing the saved registration each time.
     */
    suspend fun start(context: Context) = withContext(Dispatchers.IO) {
        // A stopped supervisor must finish closing its process before restart.
        while (starting && stopped) delay(100)
        synchronized(lock) {
            if (starting || process?.isAlive == true) return@withContext
            starting = true
            stopped = false
        }
        setEdge(false)
        setStatus("Starting secure tunnel...")
        synchronized(lock) {
            if (!stopped) MonitorState.publicMcpUrl.value = StableMcpRelay.publicMcpUrl(context).orEmpty()
        }
        var backoff = 2_000L
        var failuresWithoutRegistration = 0
        try {
            check(LocalMcpServer.PORT == 8765)
            val binary = File(context.applicationInfo.nativeLibraryDir, "libcloudflared.so")
            if (!binary.exists() || !binary.canExecute()) {
                setStatus("Tunnel binary unavailable on this CPU; local MCP works on localhost")
                return@withContext
            }
            while (!stopped && isActive) {
                setEdge(false)
                val tracker = ConnectionTracker()
                try {
                    var reg = loadSaved(context)
                    if (reg == null) {
                        setStatus("Requesting a new public URL...")
                        val r = register()
                        reg = Registration(r.getString("id"), r.getString("secret"),
                            r.getString("account_tag"), r.getString("hostname"), false)
                        require(validHostname(reg.hostname)) { "Invalid tunnel hostname" }
                        save(context, reg)
                    }
                    // A URL already confirmed earlier is stable: keep showing it while
                    // cloudflared reconnects so the connector settings stay valid.
                    synchronized(lock) {
                        if (!stopped && reg.confirmed) MonitorState.publicMcpUrl.value =
                            StableMcpRelay.publicMcpUrl(context).orEmpty()
                    }
                    runOnce(context, binary, reg, tracker)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    if (stopped) break
                    MonitorState.error("Tunnel attempt: " + e.javaClass.simpleName)
                }
                if (stopped) break
                if (tracker.rejected) {
                    // Cloudflare dropped the saved quick tunnel; issue a new URL.
                    forget(context)
                    synchronized(lock) {
                        if (!stopped) MonitorState.publicMcpUrl.value =
                            StableMcpRelay.publicMcpUrl(context).orEmpty()
                    }
                    setStatus("Saved URL expired; requesting a new one...")
                    backoff = 2_000L
                    continue
                }
                if (tracker.everRegistered) {
                    failuresWithoutRegistration = 0
                    backoff = 2_000L
                } else if (++failuresWithoutRegistration >= 4 && loadSaved(context)?.confirmed == false) {
                    // An unconfirmed registration that never connects is discarded.
                    forget(context)
                    failuresWithoutRegistration = 0
                }
                setStatus("Tunnel is reconnecting")
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(60_000L)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            synchronized(lock) {
                if (!stopped) {
                    MonitorState.publicMcpUrl.value = ""
                    MonitorState.tunnel.value = "Tunnel unavailable; local MCP still works"
                }
            }
        } finally {
            synchronized(lock) {
                runCatching { process?.destroyForcibly() }
                process = null
                edgeConnected = false
                edgeGeneration++
                config?.delete()
                config = null
                starting = false
            }
        }
    }

    /**
     * One edge connection, as cloudflared itself uses for Quick Tunnels. Started from saved
     * credentials it would default to four, and each sends its own keep-alive every 15 seconds.
     * All edge addresses stay listed: cloudflared moves to another one when a connection fails.
     */
    internal fun arguments(binary: String, config: String, edgeIps: List<String>, id: String): List<String> =
        listOf(binary, "tunnel", "--config", config, "--edge-ip-version", "4", "--no-autoupdate",
            "--ha-connections", "1") +
            edgeIps.flatMap { listOf("--edge", it) } + listOf("run", id)

    /** Runs cloudflared once; returns when it exits or [stop] is called. */
    private fun runOnce(context: Context, binary: File, reg: Registration,
        tracker: ConnectionTracker) {
        // Java/Android system DNS is required: Linux cloudflared cannot use
        // Android's resolver. Re-resolve every attempt so network changes recover.
        val edgeIps = listOf("region1.v2.argotunnel.com", "region2.v2.argotunnel.com")
            .flatMap { host ->
                runCatching {
                    InetAddress.getAllByName(host).filterIsInstance<Inet4Address>()
                        .mapNotNull { it.hostAddress?.let { addr -> addr + ":7844" } }
                        .take(2)
                }.getOrDefault(emptyList())
            }.distinct()
        check(edgeIps.isNotEmpty()) { "Cloudflare edge DNS unavailable" }
        val dir = context.noBackupFilesDir
        val secretFile = File(dir, "mcp-quick-tunnel-credentials.json")
        val yamlFile = File(context.cacheDir, "mcp-quick-tunnel-config.yml")
        secretFile.writeText(JSONObject()
            .put("AccountTag", reg.accountTag)
            .put("TunnelID", reg.id)
            .put("TunnelSecret", reg.secret).toString())
        ownerOnly(secretFile)
        yamlFile.writeText("tunnel: " + reg.id + "\n" +
            "credentials-file: " + secretFile.absolutePath + "\n" +
            "protocol: http2\n" +
            "ingress:\n  - hostname: " + reg.hostname + "\n" +
            "    service: http://127.0.0.1:" + LocalMcpServer.PORT +
            "\n  - service: http_status:404\n")
        config = yamlFile
        if (stopped) return
        val running = ProcessBuilder(
            arguments(binary.absolutePath, yamlFile.absolutePath, edgeIps, reg.id))
            .directory(context.cacheDir).redirectErrorStream(true).start()
        synchronized(lock) {
            if (stopped) running.destroyForcibly()
            else process = running
        }
        try {
            if (stopped) return
            setStatus("Connecting to Cloudflare...")
            var confirmed = reg.confirmed
            running.inputStream.bufferedReader().use { reader ->
            while (!stopped) {
                val line = reader.readLine() ?: break
                // No tokens or logs are forwarded into status text.
                if (!tracker.onLine(line)) continue
                if (tracker.connected) {
                    setEdge(true)
                    if (!confirmed) {
                        confirmed = true
                        save(context, reg.copy(confirmed = true))
                    }
                    val stable = StableMcpRelay.publicMcpUrl(context)
                    val published = stable != null && renew(context, reg) == RelayHealth.CONNECTED
                    // Do not expose a rotating Quick Tunnel URL as a second public
                    // endpoint. OAuth always uses the single configured Worker issuer.
                    synchronized(lock) {
                        if (!stopped && edgeConnected) {
                            MonitorState.publicMcpUrl.value = stable.orEmpty()
                            if (stable == null) MonitorState.tunnel.value = "Permanent endpoint not configured"
                            else if (published) MonitorState.tunnel.value = "Public MCP connected"
                        }
                    }
                } else if (tracker.rejected) {
                    setEdge(false)
                    running.destroyForcibly()
                    break
                } else {
                    setEdge(false)
                    setStatus("Tunnel is reconnecting")
                }
            }
            }
        } finally {
            // Exceptions during publication or reading must not leak cloudflared.
            setEdge(false)
            runCatching { running.destroyForcibly() }
            runCatching { running.waitFor(2, TimeUnit.SECONDS) }
            runCatching { running.outputStream.close() }
            runCatching { running.errorStream.close() }
            synchronized(lock) {
                if (process === running) process = null
            }
        }
    }

    private fun register(): JSONObject {
        val c = (URL(REGISTER).openConnection() as HttpURLConnection)
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 12000
            c.readTimeout = 12000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("User-Agent", "McpAdbAndroidLogger/1.0")
            c.outputStream.use { it.write(ByteArray(0)) }
            check(c.responseCode in 200..299) { "Tunnel registration rejected" }
            val data = c.inputStream.bufferedReader().use { it.readText().take(16000) }
            val reply = JSONObject(data)
            check(reply.optBoolean("success", false)) { "Cloudflare unavailable" }
            return reply.getJSONObject("result")
        } finally {
            c.disconnect()
        }
    }

    /** Check the actual Quick Tunnel, not just a historic log line. No credentials
     * or device data are sent to this public, constant-response health endpoint. */
    internal fun healthRequest(hostname: String): ArneHttp.Request? =
        hostname.takeIf(::validHostname)?.let {
            ArneHttp.Request.get("https://$it/health", ArneHttp.Hosts.exact(it),
                ArneHttp.Operation.RELAY_HEALTH, emptyMap(), healthLimits)
        }

    private fun originReachable(registration: Registration, current: () -> Boolean): Boolean {
        val request = healthRequest(registration.hostname) ?: return false
        val cancel = ArneHttp.Cancellation()
        synchronized(lock) {
            if (!current()) return false
            activeHealth?.cancelAsync()
            activeHealth = cancel
        }
        return try {
            val result = healthHttp.execute(request, cancel,
                { current() && synchronized(lock) { activeHealth === cancel } },
                ArneHttpDiagnostics.sink())
            if (!current() || !result.successful() || result.status != 200) false else {
                val body = Charsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(result.body())).toString()
                if (body.length > 256) false else {
                    val reply = JSONObject(body)
                    reply.optString("service") == "mcp-adb-logger" && reply.optString("status") == "ok"
                }
            }
        } catch (_: Exception) { false }
        finally {
            synchronized(lock) {
                if (activeHealth === cancel) activeHealth = null
            }
            cancel.cancelAsync()
        }
    }

    private fun currentGeneration(): Long? = synchronized(lock) {
        edgeGeneration.takeIf { !stopped && edgeConnected }
    }

    private fun renew(context: Context, registration: Registration,
                      generation: Long? = currentGeneration()): RelayHealth = synchronized(publicationLock) publish@ {
        fun current(): Boolean = synchronized(lock) { !stopped && edgeConnected && generation == edgeGeneration }
        if (!current()) return@publish RelayHealth.EDGE_UNAVAILABLE
        val reachable = runCatching { originReachable(registration, ::current) }.getOrDefault(false)
        val result = when {
            !current() || !reachable -> RelayHealth.EDGE_UNAVAILABLE
            runCatching { StableMcpRelay.publish(context, registration.mcpUrl, ::current) }.getOrDefault(false) -> RelayHealth.CONNECTED
            else -> RelayHealth.RELAY_UNAVAILABLE
        }
        synchronized(lock) status@ {
            if (!current()) return@status RelayHealth.EDGE_UNAVAILABLE
            routeRenewedAt = if (result == RelayHealth.CONNECTED) SystemClock.elapsedRealtime() else 0L
            MonitorState.tunnel.value = when (result) {
                RelayHealth.EDGE_UNAVAILABLE -> "Tunnel is reconnecting"
                RelayHealth.RELAY_UNAVAILABLE -> "Stable relay unavailable" +
                    StableMcpRelay.failureDetail.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                RelayHealth.CONNECTED -> "Public MCP connected"
            }
            result
        }
    }

    /** Refresh a short-lived Worker route only when the current origin responds. */
    internal fun refreshStableRelay(context: Context): RelayHealth {
        val generation = currentGeneration() ?: return RelayHealth.EDGE_UNAVAILABLE
        if (StableMcpRelay.publicMcpUrl(context) == null) return RelayHealth.EDGE_UNAVAILABLE
        val registration = loadSaved(context)?.takeIf { it.confirmed } ?: return RelayHealth.EDGE_UNAVAILABLE
        return renew(context, registration, generation)
    }

    fun stop() = synchronized(lock) {
        stopped = true
        edgeGeneration++
        edgeConnected = false
        activeHealth?.cancelAsync()
        activeHealth = null
        routeRenewedAt = 0L
        runCatching { process?.destroyForcibly() }
        process = null
        config?.delete()
        MonitorState.publicMcpUrl.value = ""
        MonitorState.tunnel.value = "Stopped"
        StableMcpRelay.clearConnectorStatus()
    }
}
