package dev.n2k02.mcplogger.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class McpDeviceIdentityTest {
    @Test fun resolvesAliasSystemNameThenModel() {
        assertEquals("My Pixel", McpDeviceIdentity.name(" My Pixel ", "Pixel", "Model"))
        assertEquals("Pixel", McpDeviceIdentity.name("", "Pixel", "Model"))
        assertEquals("Model", McpDeviceIdentity.name("", "", "Model"))
        assertEquals("Android phone", McpDeviceIdentity.name("", "", ""))
        assertEquals("ab", McpDeviceIdentity.clean("a\nb"))
        assertEquals(80, McpDeviceIdentity.clean("x".repeat(100)).length)
    }
    @Test fun tagsObjectsAndArraysWithoutLosingData() {
        val identity = JSONObject().put("device_id", "phone-a").put("device_name", "Pixel")
        val objectResult = LocalMcpProtocol.withDevice(JSONObject().put("status", "ok"), identity) as JSONObject
        assertEquals("phone-a", objectResult.getString("device_id"))
        assertEquals("ok", objectResult.getString("status"))
        val arrayResult = LocalMcpProtocol.withDevice(JSONArray().put("app"), identity) as JSONObject
        assertEquals("app", arrayResult.getJSONArray("data").getString(0))
        assertEquals("Pixel", arrayResult.getString("device_name"))
    }
    @Test fun wrongDeviceIdFailsBeforeDiagnostic() {
        val req = JSONObject("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"get_cpu_usage","arguments":{"device_id":"wrong"}}}""")
        var called = false
        val response = LocalMcpProtocol.execute(req, performanceReader = { _, _ -> called = true; JSONObject() },
            deviceIdentity = JSONObject().put("device_id", "right"))!!
        assertEquals(-32602, response.getJSONObject("error").getInt("code"))
        assertFalse(called)
    }
}
