package dev.n2k02.mcplogger.core

import org.junit.Assert.*
import org.json.JSONObject
import java.io.ByteArrayInputStream
import org.junit.Test

class StableMcpRelayTest {
    @Test fun allowsOnlySecureHostedWorkerMcpUrl() {
        assertTrue(StableMcpRelay.validPublicUrl(
            "https://n2k02-mcp-adb-logger.account.workers.dev/mcp"))
        listOf(
            "https://n2k02.github.io/McpAdbAndroidLogger/mcp",
            "http://mcp.account.workers.dev/mcp",
            "https://mcp.account.workers.dev/health",
            "https://mcp.account.workers.dev/mcp?token=secret",
            "https://mcp.account.workers.dev/mcp#secret",
            "https://x.workers.dev.evil.test/mcp",
            "https://name:password@x.workers.dev/mcp",
            "https://x.workers.dev:8080/mcp",
            "https://127.0.0.1/mcp",
            "not a url",
            "",
        ).forEach { assertFalse(it, StableMcpRelay.validPublicUrl(it)) }
    }
    @Test fun knownRegistrationErrorsAreSpecificAndUnknownBodiesAreNeverExposed() {
        assertEquals("HTTP 400 · Worker rejected registration JSON", StableMcpRelay.registrationFailure(400, "Invalid JSON"))
        assertEquals("HTTP 400 · Worker rejected tunnel URL", StableMcpRelay.registrationFailure(400, "Unsupported tunnel URL"))
        assertEquals("HTTP 400 · Worker rejected device identity", StableMcpRelay.registrationFailure(400, "Invalid device identity"))
        assertEquals("HTTP 400 · registration rejected (unknown reason)", StableMcpRelay.registrationFailure(400, "<html>private-key</html>"))
        assertNull(StableMcpRelay.boundedResponse(ByteArrayInputStream(ByteArray(161))))
        assertEquals("Invalid JSON", StableMcpRelay.boundedResponse(ByteArrayInputStream("Invalid JSON".toByteArray())))
        assertNull(StableMcpRelay.boundedResponse(null))
    }

    @Test fun registrationUsesExactUtf8LengthAndValidIdentity() {
        val id = "00000000-1111-2222-3333-444444444444"
        val key = id + id
        val url = "https://test-123.trycloudflare.com/mcp"
        val identity = JSONObject().put("device_id", id).put("device_name", "Téléphone 📱")
        val bytes = StableMcpRelay.registrationBytes(identity, url, key)
        val decoded = JSONObject(bytes.toString(Charsets.UTF_8))
        assertEquals(id, decoded.getString("device_id"))
        assertEquals(key, decoded.getString("relay_key"))
        assertEquals(url, decoded.getString("mcpUrl"))
        assertEquals("Téléphone 📱", decoded.getString("device_name"))
        assertTrue(decoded.getBoolean("shared"))
        val request = StableMcpRelay.registrationRequest(
            "https://fixture.account.workers.dev/mcp", key, bytes)
        assertFalse(request.toString().contains(key))
        assertFalse(request.toString().contains("fixture.account.workers.dev"))
        assertFalse(request.toString().contains("Téléphone"))
        assertNull(StableMcpRelay.identityFailure(id, key))
        assertNotNull(StableMcpRelay.identityFailure("invalid", key))
        assertNotNull(StableMcpRelay.identityFailure(id, "bad-secret"))
    }

    @Test fun typedRegistrationRequestAndReplyKeepExistingCaps() {
        val worker = "https://fixture.account.workers.dev/mcp"
        val key = "a".repeat(32)
        assertNotNull(StableMcpRelay.registrationRequest(worker, key, byteArrayOf()))
        for (bad in listOf("http://fixture.account.workers.dev/mcp",
            "https://fixture.account.workers.dev.evil.test/mcp")) {
            try {
                StableMcpRelay.registrationRequest(bad, key, byteArrayOf())
                fail("Untrusted endpoint accepted")
            } catch (_: IllegalArgumentException) { }
        }
        try {
            StableMcpRelay.registrationRequest(worker, key, ByteArray(2049))
            fail("Oversized request accepted")
        } catch (_: IllegalArgumentException) { }
        assertTrue(StableMcpRelay.decodeRegistration("{\"ok\":true}".toByteArray()).optBoolean("ok"))
        try {
            StableMcpRelay.decodeRegistration(("{\"x\":\"" + "a".repeat(512) + "\"}").toByteArray())
            fail("Oversize response accepted")
        } catch (_: IllegalArgumentException) { }
        try {
            StableMcpRelay.decodeRegistration(byteArrayOf(0xC3.toByte(), 0x28))
            fail("Malformed UTF-8 accepted")
        } catch (_: java.nio.charset.CharacterCodingException) { }
    }

    @Test fun tunnelHostnameMatchesWorkerContract() {
        assertTrue(QuickMcpTunnel.validHostname("foo-123.trycloudflare.com"))
        assertTrue(QuickMcpTunnel.validHostname("foo.bar.trycloudflare.com"))
        assertFalse(QuickMcpTunnel.validHostname("foo..bar.trycloudflare.com"))
        assertFalse(QuickMcpTunnel.validHostname("-foo.trycloudflare.com"))
        assertFalse(QuickMcpTunnel.validHostname("a".repeat(64) + ".trycloudflare.com"))
        assertFalse(QuickMcpTunnel.validHostname("foo.trycloudflare.com.evil.test"))
        assertFalse(QuickMcpTunnel.validHostname(".trycloudflare.com"))
        assertNotNull(QuickMcpTunnel.healthRequest("foo.bar.trycloudflare.com"))
        assertNull(QuickMcpTunnel.healthRequest("foo.trycloudflare.com.evil.test"))
    }

}
