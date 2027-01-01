package dev.n2k02.mcplogger.core

import android.content.Context
import android.util.AtomicFile
import java.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Provider-neutral OAuth authorization server for remote MCP clients.
 *
 * OAuth public clients use dynamic client registration and S256 PKCE. The
 * existing MCP key is used ONLY when approving a browser consent screen.
 * Access/refresh tokens and one-time codes are stored as SHA-256 hashes.
 */
internal object LocalMcpOAuth {
    private const val SCOPE = "logcat:read"
    private const val OFFLINE = "offline_access"
    private const val ACCESS_MS = 60L * 60 * 1000
    private const val REFRESH_MS = 30L * 24 * 60 * 60 * 1000
    private const val CODE_MS = 5L * 60 * 1000
    // Allow time to switch from browser to the Android app to retrieve the key.
    internal const val APPROVAL_MS = 20L * 60 * 1000
    private const val HISTORY_MS = 60L * 60 * 1000
    private const val FILE = "local-mcp-oauth.json"
    private val random = SecureRandom()
    private val lock = Any()
    /** Dates are on the successful OAuth authorization, not arbitrary DCR registration.
     * Older records without timestamps are displayed as unknown, never guessed.
     */
    data class ConnectedClient(
        val id: String, val name: String, val domain: String,
        val authorizedAtMillis: Long = 0L,
        val duplicateCount: Int = 1,
    )
    val connected = MutableStateFlow<List<ConnectedClient>>(emptyList())
    data class Reply(
        val status: Int, val body: String,
        val type: String = "application/json",
        val headers: Map<String, String> = emptyMap(),
        val auditCode: String = "",
        val auditReason: String = ""
    )
    private fun reply(code: Int, data: JSONObject) = Reply(code, data.toString())
    private fun failure(code: String, status: Int = 400, description: String = ""): Reply {
        val payload = JSONObject().put("error", code)
        if (description.isNotBlank()) payload.put("error_description", description)
        return reply(status, payload)
    }
    private fun nonce(): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
    private fun digest(v: String): String = MessageDigest.getInstance("SHA-256")
        .digest(v.toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun same(a: String, b: String) = MessageDigest.isEqual(
        a.toByteArray(StandardCharsets.UTF_8), b.toByteArray(StandardCharsets.UTF_8))
    private fun url(v: String) = URLEncoder.encode(v, "UTF-8")
    private fun redirect(location: String) =
        Reply(302, "", "text/plain", mapOf("Location" to location))
    private fun withParams(location: String, parameters: Map<String, String>): String =
        location + (if (location.contains("?")) "&" else "?") +
            parameters.entries.joinToString("&") { url(it.key) + "=" + url(it.value) }

    private fun stateFile(c: Context) = File(c.noBackupFilesDir, FILE)

    /** Explicit, local, user-confirmed recovery from corrupt OAuth state.
     * Revokes all OAuth grants without rotating the public URL or shared key.
     */
    fun resetAuthorizations(c: Context) = synchronized(lock) {
        AtomicFile(stateFile(c)).delete()
        connected.value = emptyList()
    }

    // Migrate the existing state JSON in place; never silently replace corrupt
    // or partially written authorization state with an empty database.
    private fun load(c: Context): JSONObject {
        val path = stateFile(c)
        if (!path.exists() && !File(path.path + ".bak").exists()) return JSONObject()
        return JSONObject(AtomicFile(path).openRead().bufferedReader(Charsets.UTF_8).use {
            it.readText()
        })
    }
    private fun save(c: Context, data: JSONObject) {
        val file = AtomicFile(stateFile(c))
        val stream = file.startWrite()
        try {
            stream.write(data.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }
    private fun table(s: JSONObject, name: String): JSONObject =
        s.optJSONObject(name) ?: JSONObject().also { s.put(name, it) }

    /** Store only a one-way ticket fingerprint, its outcome and a short retention TTL. */
    private fun retire(s: JSONObject, fingerprint: String, result: String, now: Long) {
        val history = table(s, "approval_history")
        history.put(fingerprint, JSONObject()
            .put("result", result).put("expiry", now + HISTORY_MS))
        if (history.length() > 128) {
            val oldest = history.keys().asSequence().toList().minByOrNull {
                history.optJSONObject(it)?.optLong("expiry") ?: 0L
            }
            if (oldest != null) history.remove(oldest)
        }
    }

    /** Pure state machine functions are exercised by JVM tests. */
    internal fun approvalStatus(s: JSONObject, fingerprint: String, now: Long): String {
        val pending = table(s, "pending").optJSONObject(fingerprint)
        if (pending != null) return if (pending.optLong("expiry") <= now) "expired" else "valid"
        val history = table(s, "approval_history").optJSONObject(fingerprint)
        return if (history != null && history.optLong("expiry") > now)
            history.optString("result") else "unknown"
    }

    internal fun expireState(s: JSONObject, now: Long): Boolean {
        var changed = false
        val pending = table(s, "pending")
        for (fingerprint in pending.keys().asSequence().toList()) {
            if ((pending.optJSONObject(fingerprint)?.optLong("expiry") ?: 0L) <= now) {
                retire(s, fingerprint, "expired", now)
                pending.remove(fingerprint)
                changed = true
            }
        }
        for (name in listOf("codes", "tokens", "approval_history")) {
            val entries = table(s, name)
            for (fingerprint in entries.keys().asSequence().toList()) {
                if ((entries.optJSONObject(fingerprint)?.optLong("expiry") ?: 0L) <= now) {
                    entries.remove(fingerprint)
                    changed = true
                }
            }
        }
        return changed
    }

    private fun invalidatePending(s: JSONObject, reason: String, now: Long) {
        val pending = table(s, "pending")
        for (fingerprint in pending.keys().asSequence().toList())
            retire(s, fingerprint, reason, now)
        s.put("pending", JSONObject())
        s.put("codes", JSONObject())
        s.put("tokens", JSONObject())
    }

    /** Never invalidate a valid consent during temporary tunnel reconnection. */
    internal fun reconcileState(s: JSONObject, keyFingerprint: String,
                                publicIssuer: String?, now: Long): Boolean {
        val oldMaster = s.optString("master")
        val oldIssuer = s.optString("issuer")
        val keyChanged = oldMaster.isNotBlank() && oldMaster != keyFingerprint
        val urlChanged = publicIssuer != null && oldIssuer.isNotBlank() &&
            oldIssuer != publicIssuer
        var changed = false
        if (keyChanged || urlChanged) {
            invalidatePending(s, if (keyChanged) "key_rotated" else "url_changed", now)
            changed = true
        }
        if (oldMaster != keyFingerprint) {
            s.put("master", keyFingerprint)
            changed = true
        }
        if (publicIssuer != null && oldIssuer != publicIssuer) {
            s.put("issuer", publicIssuer)
            changed = true
        }
        return changed
    }

    private fun current(c: Context): JSONObject {
        val s = load(c)
        val now = System.currentTimeMillis()
        val changed = reconcileState(s, digest(BridgeClient.clientToken(c)), issuer(), now)
        val expired = expireState(s, now)
        if (changed || expired) {
            save(c, s)
            if (changed) updateConnected(s)
        }
        return s
    }

    internal fun approvalFailureReason(status: String): String = when (status) {
        "expired" -> "Approval expired. Start a new connection from ChatGPT."
        "used" -> "Approval already completed. Return to ChatGPT or reconnect."
        "key_rotated" -> "MCP access key changed. Start authorization again."
        "url_changed" -> "Public MCP URL changed. Reconnect using the current URL."
        "locked" -> "Too many incorrect access keys. Start authorization again."
        "revoked" -> "Agent authorization was revoked. Start authorization again."
        else -> "Approval form missing or invalid. Start authorization again."
    }
    /** Same named agent AND the same callback domain and complete redirect URI set.
     * A display name alone is not enough to revoke an OAuth client.
     */
    internal fun sameRegistration(a: JSONObject, b: JSONObject): Boolean {
        val name = a.optString("name").trim()
        val domain = a.optString("domain").trim()
        val redirects = a.optJSONArray("redirects") ?: return false
        val otherRedirects = b.optJSONArray("redirects") ?: return false
        if (name.isBlank() || domain.isBlank() || redirects.length() == 0 ||
            otherRedirects.length() == 0) return false
        fun values(array: JSONArray) =
            (0 until array.length()).map { array.optString(it) }.sorted()
        return name.equals(b.optString("name").trim(), ignoreCase = true) &&
            domain.equals(b.optString("domain").trim(), ignoreCase = true) &&
            values(redirects) == values(otherRedirects)
    }

    /** A newly approved replacement supersedes older, exactly matching
     * registrations. Never revoke on DCR registration or a failed approval.
     * Tokens and pending consents for different callback registrations survive.
     */
    internal fun retireSupersededRegistrations(
        s: JSONObject, retainedId: String, now: Long
    ): Int {
        val clients = table(s, "clients")
        val newest = clients.optJSONObject(retainedId) ?: return 0
        val redundantIds = clients.keys().asSequence().toList()
            .filter { it != retainedId &&
                clients.optJSONObject(it)?.let { previous ->
                    sameRegistration(newest, previous)
                } == true }
        if (redundantIds.isEmpty()) return 0
        val ids = redundantIds.toSet()
        for (tableName in listOf("tokens", "codes", "pending")) {
            val entries = table(s, tableName)
            for (key in entries.keys().asSequence().toList()) {
                if (entries.optJSONObject(key)?.optString("client") in ids) {
                    if (tableName == "pending") retire(s, key, "revoked", now)
                    entries.remove(key)
                }
            }
        }
        redundantIds.forEach { clients.remove(it) }
        return redundantIds.size
    }

    private fun updateConnected(s: JSONObject) {
        val clientMap = table(s, "clients")
        val tokens = table(s, "tokens")
        val names = mutableSetOf<String>()
        for (key in tokens.keys()) {
            val t = tokens.optJSONObject(key) ?: continue
            if (t.optLong("expiry") > System.currentTimeMillis()) names += t.optString("client")
        }
        val activeClients = names.mapNotNull { id ->
            val entry = clientMap.optJSONObject(id) ?: return@mapNotNull null
            id to entry
        }
        connected.value = activeClients.map { (id, entry) ->
            ConnectedClient(id, entry.optString("name"), entry.optString("domain"),
                entry.optLong("authorized_at").coerceAtLeast(0L),
                activeClients.count { (otherId, otherEntry) ->
                    otherId == id || sameRegistration(entry, otherEntry)
                })
        }.sortedWith(compareBy<ConnectedClient> { it.name.lowercase(java.util.Locale.ROOT) }
            .thenByDescending { it.authorizedAtMillis })
    }
    fun refreshState(c: Context) = synchronized(lock) {
        runCatching {
            val s = current(c)
            updateConnected(s)
        }.onFailure {
            // A damaged state store must not crash the Settings screen or be reset.
            connected.value = emptyList()
            MonitorState.error("OAuth state unavailable: " + it.javaClass.simpleName)
        }
        Unit
    }
    private fun issuer(): String? {
        val uri = runCatching { URI(MonitorState.publicMcpUrl.value) }.getOrNull() ?: return null
        if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.path != "/mcp" ||
            uri.userInfo != null || uri.rawFragment != null || uri.rawQuery != null)
            return null
        return "https://" + uri.rawAuthority
    }
    fun resource(): String? = issuer()?.plus("/mcp")
    fun publicOrigin() = issuer()
    fun challenge() = issuer()?.let {
        "Bearer resource_metadata=\"" + it +
            "/.well-known/oauth-protected-resource\", scope=\"" + SCOPE + "\""
    }
    fun metadata(path: String): Reply {
        val origin = issuer() ?: return failure("temporarily_unavailable",503)
        return when (path) {
            "/.well-known/oauth-protected-resource",
            "/.well-known/oauth-protected-resource/mcp" -> reply(200,
                JSONObject().put("resource", origin + "/mcp")
                    .put("authorization_servers", JSONArray().put(origin))
                    .put("scopes_supported", JSONArray().put(SCOPE).put(OFFLINE)))
            "/.well-known/oauth-authorization-server" -> reply(200,
                JSONObject().put("issuer",origin)
                    .put("authorization_endpoint",origin + "/oauth/authorize")
                    .put("token_endpoint",origin + "/oauth/token")
                    .put("registration_endpoint",origin + "/oauth/register")
                    .put("revocation_endpoint",origin + "/oauth/revoke")
                    .put("response_types_supported",JSONArray().put("code"))
                    .put("grant_types_supported",JSONArray().put("authorization_code").put("refresh_token"))
                    .put("token_endpoint_auth_methods_supported",JSONArray().put("none"))
                    .put("code_challenge_methods_supported",JSONArray().put("S256"))
                    .put("authorization_response_iss_parameter_supported",true)
                    .put("scopes_supported",JSONArray().put(SCOPE).put(OFFLINE)))
            else -> failure("not_found",404)
        }
    }
    internal fun validScopes(requested: String): Boolean {
        val scopes = requested.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return scopes.isEmpty() ||
            (scopes.contains(SCOPE) && scopes.distinct().size == scopes.size &&
                scopes.all { it == SCOPE || it == OFFLINE })
    }

    /** Supports any OAuth-compatible vendor, without a hardcoded provider allowlist.
     * Never fetches arbitrary URLs: avoids SSRF while registering unknown agents.
     */
    internal fun validRedirect(s: String): Boolean = try {
        val u = URI(s)
        val host = u.host?.lowercase().orEmpty()
        val local = host == "127.0.0.1" || host == "localhost" || host == "[::1]"
        u.userInfo == null && u.fragment == null && u.rawQuery == null &&
            u.path.isNotBlank() && u.path.startsWith("/") &&
            u.port in -1..65535 && u.port != 0 &&
            if (u.scheme == "https") host.isNotBlank()
            else u.scheme == "http" && local && u.port in 1..65535
    } catch (_: Exception) { false }

    internal fun pkceMatches(verifier: String, challenge: String): Boolean {
        if (!Regex("[A-Za-z0-9._~-]{43,128}").matches(verifier) ||
            !Regex("[A-Za-z0-9_-]{43,128}").matches(challenge)) return false
        val hashed = MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(StandardCharsets.US_ASCII))
        val value = Base64.getUrlEncoder().withoutPadding().encodeToString(hashed)
        return same(value,challenge)
    }
    /** A provider-supplied name is never an identity assertion: show the redirect domain too. */
    private fun html(v: String): String = v.replace("&","&amp;").replace("<","&lt;")
        .replace(">","&gt;").replace("\"","&quot;").replace("'","&#39;")

    /** Same-origin static JavaScript. No external libraries or inline scripts.
     * Move focus only for an actual paste; never submit the private key automatically.
     * Guard repeated clicks/Enter while the browser navigates the OAuth callback.
     */
    internal const val CONSENT_SCRIPT = """(function () {
  'use strict';
  const form = document.getElementById('approval-form');
  const key = document.getElementById('access-key');
  const button = document.getElementById('approve-button');
  if (!form || !key || !button) return;
  let submitted = false;
  function focusApprove() {
    if (!key.value.trim()) return;
    key.blur();
    try { button.focus({ preventScroll: true }); }
    catch (_) { button.focus(); }
  }
  key.addEventListener('paste', function () {
    setTimeout(focusApprove, 0);
  });
  key.addEventListener('input', function (event) {
    if (event.inputType === 'insertFromPaste') focusApprove();
  });
  form.addEventListener('submit', function (event) {
    if (submitted) { event.preventDefault(); return; }
    if (!form.reportValidity()) { event.preventDefault(); return; }
    submitted = true;
    button.disabled = true;
    button.textContent = 'Approving…';
  });
})();"""

    /**
     * Chrome and Safari validate form-action against BOTH POST /oauth/approve and
     * its 302 redirect. Allow only the exact registered callback ORIGIN on the
     * consent page; never broaden the global policy or use an arbitrary URL.
     * The actual form still POSTS only to our own origin.
     */
    internal fun consentSecurityPolicy(registeredCallback: String): String {
        require(validRedirect(registeredCallback)) { "Untrusted OAuth callback" }
        val target = URI(registeredCallback)
        val host = target.host.lowercase(java.util.Locale.ROOT)
        require(host.matches(Regex("[A-Za-z0-9.\\[\\]:-]+"))) {
            "Unsafe OAuth callback host"
        }
        val callbackOrigin = target.scheme.lowercase(java.util.Locale.ROOT) +
            "://" + host + (if (target.port == -1) "" else ":" + target.port)
        return "default-src 'none'; script-src 'self'; style-src 'unsafe-inline'; " +
            "form-action 'self' $callbackOrigin; base-uri 'none'; frame-ancestors 'none'"
    }

    private fun consentForm(ticket: String, heading: String, description: String,
                            actionLabel: String): String =
        """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>MCP authorization</title><style>body{font-family:system-ui;background:#111827;color:#f9fafb;max-width:440px;margin:5vh auto;padding:24px}input,button{font-size:1rem;padding:12px;border-radius:8px;width:100%;box-sizing:border-box;margin-top:12px}button{background:#4f46e5;color:white;border:0}button:disabled{opacity:.65}p{line-height:1.5}</style><script src="/oauth/consent.js" defer></script></head><body><h2>$heading</h2><p>$description</p><form id="approval-form" method="post" action="/oauth/approve"><input type="hidden" name="ticket" value="$ticket"><input id="access-key" type="password" name="key" autocomplete="off" required aria-label="MCP access key"><button id="approve-button" type="submit">$actionLabel</button></form><p>Approval grants diagnostic reading, never shell commands.</p></body></html>"""

    /** A successful consent is one-time, even if Chrome resends the POST.
     * Never redirect twice or reissue an authorization code for a used ticket.
     */
    internal fun completedApprovalReply() = Reply(200,
        """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>MCP approval submitted</title></head><body><h2>Approval already submitted</h2><p>Your previous approval was accepted. Return to ChatGPT to finish connecting. If it did not connect, start a new connection from ChatGPT.</p><p>No new authorization code was issued.</p></body></html>""",
        "text/html", auditCode = "duplicate_approval",
        auditReason = "Repeat approval ignored; first submission already accepted")

    fun register(c: Context, obj: JSONObject): Reply = synchronized(lock) {
        if (issuer() == null) return@synchronized failure("temporarily_unavailable",503)
        val urls = obj.optJSONArray("redirect_uris")
            ?: return@synchronized failure("invalid_redirect_uri")
        if (urls.length() !in 1..5 ||
            obj.optString("token_endpoint_auth_method","none") != "none")
            return@synchronized failure("invalid_client_metadata")
        val redirects = (0 until urls.length()).map { urls.optString(it) }
        if (redirects.any { !validRedirect(it) } || redirects.distinct().size != redirects.size)
            return@synchronized failure("invalid_redirect_uri")
        val label = obj.optString("client_name").take(80).ifBlank { "MCP agent" }
        val s = current(c); val clients = table(s,"clients")
        if (clients.length() >= 80) return@synchronized failure("registration_capacity_reached",429)
        val id = nonce()
        clients.put(id, JSONObject().put("name",label)
            .put("domain",URI(redirects.first()).host)
            .put("registered_at",System.currentTimeMillis())
            .put("redirects",JSONArray(redirects)))
        save(c,s)
        reply(201,JSONObject().put("client_id",id).put("client_name",label)
            .put("redirect_uris",JSONArray(redirects))
            .put("token_endpoint_auth_method","none")
            .put("grant_types",JSONArray().put("authorization_code").put("refresh_token"))
            .put("response_types",JSONArray().put("code")))
    }
    /** Check only public OAuth parameters without persisting them. */
    internal fun authorizationRequestIssue(args: Map<String, String>, resource: String): String? =
        when {
            args["response_type"] != "code" -> "Only authorization code flow is supported"
            args["code_challenge_method"] != "S256" -> "PKCE S256 is required"
            !Regex("[A-Za-z0-9_-]{43,128}").matches(args["code_challenge"].orEmpty()) ->
                "Missing or invalid PKCE code_challenge"
            (args["state"]?.length ?: 0) > 2048 -> "OAuth state parameter too long"
            args["resource"] != null && args["resource"] != resource ->
                "OAuth resource does not match the advertised /mcp endpoint"
            !validScopes(args["scope"].orEmpty()) -> "Unsupported scope; logcat:read required"
            else -> null
        }

    fun authorize(c: Context, args: Map<String,String>): Reply = synchronized(lock) {
        val origin = issuer() ?: return@synchronized failure("temporarily_unavailable",503)
        val s = current(c)
        val client = table(s,"clients").optJSONObject(args["client_id"])
            ?: return@synchronized failure("invalid_client")
        val callback = args["redirect_uri"].orEmpty()
        if (!(0 until client.getJSONArray("redirects").length()).any {
                client.getJSONArray("redirects").optString(it) == callback
            }) return@synchronized failure("invalid_redirect_uri")
        val issue = authorizationRequestIssue(args, origin + "/mcp")
        if (issue != null) return@synchronized failure("invalid_request", description = issue)
        // current() already expires old state and persists it atomically.
        val pending = table(s,"pending")
        if (pending.length() >= 32) return@synchronized failure("too_many_requests",429)
        val ticket = nonce()
        pending.put(digest(ticket),JSONObject().put("client",args["client_id"])
            .put("redirect",callback).put("challenge",args["code_challenge"])
            .put("state",args["state"].orEmpty()).put("aud",origin + "/mcp")
            .put("scope",args["scope"].orEmpty().ifBlank { SCOPE })
            .put("expiry",System.currentTimeMillis()+APPROVAL_MS).put("attempts",0))
        save(c,s)
        val display = html(client.optString("name"))
        val domain = html(URI(callback).host.orEmpty())
        val page = consentForm(ticket, "Authorize $display",
            "Requesting callback domain: <b>$domain</b>. Grant this agent read-only Android diagnostics; if locally enabled, it can save selected structured incident reports and acknowledge fully read reports for delayed private cleanup. This never clears Android system logs. Check the callback domain before approving. The agent does not receive your existing key.",
            "Approve access")
        Reply(200, page, "text/html",
            mapOf("Content-Security-Policy" to consentSecurityPolicy(callback)))
    }
    internal fun validApprovalTicket(value: String): Boolean =
        Regex("[A-Za-z0-9_-]{43,128}").matches(value)

    /** One incorrect key never invalidates another pending browser consent. */
    internal fun rejectApprovalKey(s: JSONObject, fingerprint: String, now: Long): Int {
        val pending = table(s, "pending")
        val record = pending.getJSONObject(fingerprint)
        val attempts = record.optInt("attempts") + 1
        if (attempts >= 5) {
            pending.remove(fingerprint)
            retire(s, fingerprint, "locked", now)
        } else record.put("attempts", attempts)
        return attempts
    }

    internal fun completeApproval(s: JSONObject, fingerprint: String, now: Long) {
        table(s, "pending").remove(fingerprint)
        retire(s, fingerprint, "used", now)
    }

    private fun retryForm(ticket: String, remaining: Int): String =
        consentForm(ticket, "Incorrect access key",
            "$remaining attempts remaining. Enter the current key shown in the Android app.",
            "Try again")

    fun approve(c: Context, form: Map<String,String>): Reply = synchronized(lock) {
        val rawTicket = form["ticket"].orEmpty()
        if (!validApprovalTicket(rawTicket))
            return@synchronized failure("invalid_request",
                description = approvalFailureReason("unknown"))
        val s = current(c)
        val now = System.currentTimeMillis()
        val fingerprint = digest(rawTicket)
        val status = approvalStatus(s, fingerprint, now)
        if (status == "used") return@synchronized completedApprovalReply()
        if (status != "valid") return@synchronized failure(
            if (status == "expired") "expired_request" else "invalid_request",
            description = approvalFailureReason(status))
        val currentIssuer = issuer()
            ?: return@synchronized failure("temporarily_unavailable", 503,
                "Public MCP tunnel unavailable; retry this approval when online")
        val pending = table(s, "pending")
        val record = pending.getJSONObject(fingerprint)
        if (record.optString("aud") != currentIssuer + "/mcp")
            return@synchronized failure("invalid_request",
                description = approvalFailureReason("url_changed"))
        val master = BridgeClient.clientToken(c)
        val key = form["key"].orEmpty()
        if (master.isBlank() || key.length > 256 || !same(master, key)) {
            val attempts = rejectApprovalKey(s, fingerprint, now)
            save(c, s)
            if (attempts >= 5) return@synchronized failure("access_denied", 403,
                approvalFailureReason("locked"))
            return@synchronized Reply(403, retryForm(rawTicket, 5 - attempts),
                "text/html",
                headers = mapOf("Content-Security-Policy" to
                    consentSecurityPolicy(record.getString("redirect"))),
                auditCode = "access_denied",
                auditReason = "Incorrect MCP access key; " + (5 - attempts) +
                    " attempts remaining")
        }
        val codes = table(s, "codes")
        if (codes.length() >= 128)
            return@synchronized failure("temporarily_unavailable", 503,
                "Too many pending authorization codes; retry later")
        val code = nonce()
        codes.put(digest(code), JSONObject()
            .put("client", record.getString("client"))
            .put("redirect", record.getString("redirect"))
            .put("challenge", record.getString("challenge"))
            .put("aud", record.getString("aud"))
            .put("scope", record.getString("scope"))
            .put("expiry", now + CODE_MS))
        completeApproval(s, fingerprint, now)
        save(c, s)
        val parameters = mutableMapOf("code" to code, "iss" to currentIssuer)
        if (record.optString("state").isNotEmpty())
            parameters["state"] = record.getString("state")
        redirect(withParams(record.getString("redirect"), parameters))
    }
    /** Validate the saved authorization code without storing or logging raw codes.
     * A failed verifier still consumes the code, preventing replay.
     */
    internal fun codeExchangeIssue(record: JSONObject, client: String, redirect: String,
                                   audience: String, verifier: String, now: Long): String? =
        when {
            record.optString("client") != client ->
                "Authorization code belongs to a different OAuth client"
            record.optString("redirect") != redirect ->
                "Token redirect_uri differs from the original authorization request"
            record.optString("aud") != audience ->
                "Authorization code was issued for a different MCP resource"
            record.optLong("expiry") <= now ->
                "Authorization code expired; restart the ChatGPT connection"
            !pkceMatches(verifier, record.optString("challenge")) ->
                "PKCE code_verifier did not match the authorization challenge"
            else -> null
        }

    internal fun refreshIssue(record: JSONObject, client: String,
                              audience: String, now: Long): String? = when {
        record.optString("kind") != "refresh" -> "Not a refresh token"
        record.optString("client") != client -> "Refresh token belongs to another client"
        record.optString("aud") != audience -> "Refresh token MCP audience changed"
        record.optLong("expiry") <= now -> "Refresh token expired; reconnect the agent"
        else -> null
    }

    private fun issue(s: JSONObject, client: String, audience: String, scopes: String): Reply {
        val now = System.currentTimeMillis()
        val access = nonce()
        val refresh = nonce()
        val tokens = table(s,"tokens")
        if (tokens.length() > 254) return failure("token_capacity_reached",429)
        tokens.put(digest(access), JSONObject().put("kind","access")
            .put("client",client).put("aud",audience).put("scope",scopes)
            .put("expiry",now+ACCESS_MS))
        tokens.put(digest(refresh), JSONObject().put("kind","refresh")
            .put("client",client).put("aud",audience).put("scope",scopes)
            .put("expiry",now+REFRESH_MS))
        return reply(200,JSONObject().put("access_token",access)
            .put("refresh_token",refresh).put("token_type","Bearer")
            .put("expires_in",ACCESS_MS/1000).put("scope",scopes))
    }
    fun token(c: Context, form: Map<String,String>): Reply = synchronized(lock) {
        val s = current(c)
        val id = form["client_id"].orEmpty()
        if (table(s,"clients").optJSONObject(id) == null)
            return@synchronized failure("invalid_client",401,
                "OAuth client not registered; reconnect and use dynamic client registration")
        val audience = resource() ?: return@synchronized failure("temporarily_unavailable",503,
            "Public MCP tunnel unavailable; retry token exchange when connected")
        if (form["resource"] != null && form["resource"] != audience)
            return@synchronized failure("invalid_target", description =
                "Requested token resource does not match the public MCP endpoint")
        when (form["grant_type"]) {
            "authorization_code" -> {
                val key = digest(form["code"].orEmpty())
                val codes = table(s,"codes")
                val record = codes.optJSONObject(key)
                    ?: return@synchronized failure("invalid_grant", description =
                        "Authorization code missing, expired or already exchanged; reconnect")
                if (table(s, "tokens").length() > 254)
                    return@synchronized failure("token_capacity_reached", 429)
                // One-time code remains consumed even if PKCE verification fails.
                codes.remove(key); save(c,s)
                val issue = codeExchangeIssue(record, id, form["redirect_uri"].orEmpty(),
                    audience, form["code_verifier"].orEmpty(), System.currentTimeMillis())
                if (issue != null)
                    return@synchronized failure("invalid_grant", description = issue)
                val response = issue(s,id,audience,record.optString("scope",SCOPE))
                if (response.status == 200) {
                    val now = System.currentTimeMillis()
                    val authorizedClient = table(s, "clients").optJSONObject(id)
                    if (authorizedClient != null && authorizedClient.optLong("authorized_at") <= 0L)
                        authorizedClient.put("authorized_at", now)
                    retireSupersededRegistrations(s, id, now)
                }
                save(c,s); updateConnected(s)
                response
            }
            "refresh_token" -> {
                val key = digest(form["refresh_token"].orEmpty())
                val tokens = table(s,"tokens")
                val record = tokens.optJSONObject(key)
                    ?: return@synchronized failure("invalid_grant", description =
                        "Refresh token missing, expired or already rotated; reconnect")
                if (tokens.length() > 254)
                    return@synchronized failure("token_capacity_reached", 429)
                tokens.remove(key)
                save(c,s)
                val issue = refreshIssue(record, id, audience, System.currentTimeMillis())
                if (issue != null)
                    return@synchronized failure("invalid_grant", description = issue)
                val response = issue(s,id,audience,record.optString("scope",SCOPE))
                save(c,s); updateConnected(s)
                response
            }
            else -> failure("unsupported_grant_type")
        }
    }
    /** Map an already-authenticated OAuth access token to its registered agent.
     * Master keys and revoked/expired tokens never resolve as OAuth clients.
     */
    fun clientForToken(c: Context, token: String): ConnectedClient? = synchronized(lock) {
        if (token.length !in 20..256) return@synchronized null
        val s = current(c)
        val record = table(s,"tokens").optJSONObject(digest(token))
            ?: return@synchronized null
        if (record.optString("kind") != "access" ||
            !record.optString("scope").split(Regex("\\s+")).contains(SCOPE) ||
            record.optString("aud") != resource() ||
            record.optLong("expiry") <= System.currentTimeMillis())
            return@synchronized null
        val id = record.optString("client")
        val client = table(s,"clients").optJSONObject(id) ?: return@synchronized null
        ConnectedClient(id,client.optString("name").ifBlank { "MCP agent" },
            client.optString("domain"), client.optLong("authorized_at").coerceAtLeast(0L))
    }

    fun validate(c: Context, token: String): Boolean = synchronized(lock) {
        if (token.length !in 20..256) return@synchronized false
        val s = current(c)
        val record = table(s,"tokens").optJSONObject(digest(token))
            ?: return@synchronized false
        record.optString("kind") == "access" &&
            record.optString("scope").split(Regex("\\s+")).contains(SCOPE) &&
            record.optString("aud") == resource() &&
            record.optLong("expiry") > System.currentTimeMillis() &&
            table(s,"clients").has(record.optString("client"))
    }
    fun revokeToken(c: Context, form: Map<String,String>): Reply = synchronized(lock) {
        val s = current(c)
        val client = form["client_id"].orEmpty()
        val token = form["token"].orEmpty()
        val item = table(s,"tokens").optJSONObject(digest(token))
        if (item != null && item.optString("client") == client)
            table(s,"tokens").remove(digest(token))
        save(c,s); updateConnected(s)
        reply(200,JSONObject())
    }
    fun revokeClient(c: Context, id: String) = synchronized(lock) {
        val s = current(c)
        val tokens = table(s,"tokens")
        for (key in tokens.keys().asSequence().toList()) {
            if (tokens.optJSONObject(key)?.optString("client") == id) tokens.remove(key)
        }
        // Also revoke outstanding approvals and authorization codes for this client.
        for (name in listOf("pending", "codes")) {
            val entries = table(s,name)
            for (key in entries.keys().asSequence().toList()) {
                if (entries.optJSONObject(key)?.optString("client") == id) {
                    if (name == "pending") retire(s, key, "revoked", System.currentTimeMillis())
                    entries.remove(key)
                }
            }
        }
        // Clients can reauthorize later only by entering the existing master key.
        save(c,s); updateConnected(s)
    }
}
