package dev.n2k02.mcplogger.core

import org.junit.Assert.*
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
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
        val connection = RecordingConnection()
        StableMcpRelay.writeRegistration(connection, bytes)
        assertEquals(bytes.size, connection.length)
        assertArrayEquals(bytes, connection.output.toByteArray())
        assertEquals("POST", connection.requestMethod)
        assertEquals("application/json; charset=utf-8", connection.getRequestProperty("Content-Type"))
        assertNull(StableMcpRelay.identityFailure(id, key))
        assertNotNull(StableMcpRelay.identityFailure("invalid", key))
        assertNotNull(StableMcpRelay.identityFailure(id, "bad-secret"))
    }

    private class RecordingConnection : HttpURLConnection(URL("https://unit-test.invalid/register")) {
        val output = ByteArrayOutputStream()
        var length = -1
        override fun setFixedLengthStreamingMode(contentLength: Int) { length = contentLength }
        override fun getOutputStream() = output
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
    }

    @Test fun tunnelHostnameMatchesWorkerContract() {
        assertTrue(QuickMcpTunnel.validHostname("foo-123.trycloudflare.com"))
        assertTrue(QuickMcpTunnel.validHostname("foo.bar.trycloudflare.com"))
        assertFalse(QuickMcpTunnel.validHostname("foo..bar.trycloudflare.com"))
        assertFalse(QuickMcpTunnel.validHostname("-foo.trycloudflare.com"))
        assertFalse(QuickMcpTunnel.validHostname("a".repeat(64) + ".trycloudflare.com"))
        assertFalse(QuickMcpTunnel.validHostname("foo.trycloudflare.com.evil.test"))
        assertFalse(QuickMcpTunnel.validHostname(".trycloudflare.com"))
    }

}
