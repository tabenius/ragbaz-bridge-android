package com.ragbaz.bridge

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class McpTest {
    private val tools = BridgeTools { request -> JSONObject().put("ok", true).put("operation", request.getString("op")) }
    private val protocol = McpProtocol({ tools.catalog() }, { name, args -> tools.call(name, args) })
    private fun request(method: String, params: JSONObject = JSONObject()) = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method).put("params", params)

    @Test fun initializationAndNotifications() {
        val result = protocol.handle(request("initialize"))!!.getJSONObject("result")
        assertEquals("2025-06-18", result.getString("protocolVersion"))
        assertTrue(result.getJSONObject("capabilities").has("tools"))
        assertNull(protocol.handle(JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized")))
    }
    @Test fun catalogAndStructuredToolResult() {
        val catalog = protocol.handle(request("tools/list"))!!.getJSONObject("result").getJSONArray("tools")
        assertEquals(13, catalog.length())
        val result = protocol.handle(request("tools/call", JSONObject().put("name", "bridge_get_status")))!!.getJSONObject("result")
        assertEquals("status", result.getJSONObject("structuredContent").getString("operation"))
        assertFalse(result.getBoolean("isError")); assertTrue(result.getJSONArray("content").length() > 0)
    }
    @Test fun credentialsAndGenericDispatchNotExposed() {
        for (name in listOf("service.put", "service.remove", "device.shell", "schedule.add")) {
            val result = protocol.handle(request("tools/call", JSONObject().put("name", name)))!!
            assertEquals(-32602, result.getJSONObject("error").getInt("code"))
        }
    }
    @Test fun argumentsEnforceSchema() {
        val bad = listOf(
            JSONObject().put("name", "bridge_get_status").put("arguments", JSONObject().put("op", "service.put")),
            JSONObject().put("name", "bridge_describe_information").put("arguments", JSONObject().put("uuid", "invalid")),
            JSONObject().put("name", "bridge_list_events").put("arguments", JSONObject().put("after", -1)),
            JSONObject().put("name", "bridge_list_events").put("arguments", JSONObject().put("after", 1.2))
        )
        bad.forEach { assertEquals(-32602, protocol.handle(request("tools/call", it))!!.getJSONObject("error").getInt("code")) }
    }
    @Test fun executionErrorsDoNotLeakInputOrException() {
        val failing = BridgeTools { throw IllegalStateException("synthetic-secret-not-for-clients") }
        val result = failing.call("bridge_get_status", JSONObject())
        assertTrue(result.getBoolean("isError")); assertFalse(result.toString().contains("synthetic-secret"))
    }
    @Test fun catalogSchemasAndNamesAreUnique() {
        val catalog = tools.catalog(); val names = mutableSetOf<String>()
        for (i in 0 until catalog.length()) {
            val tool = catalog.getJSONObject(i)
            assertTrue(names.add(tool.getString("name")))
            assertEquals("object", tool.getJSONObject("inputSchema").getString("type"))
            assertFalse(tool.getJSONObject("inputSchema").getBoolean("additionalProperties"))
            assertTrue(tool.has("annotations")); assertTrue(tool.has("outputSchema"))
        }
    }
    @Test fun protocolErrorsAndPing() {
        assertEquals(-32600, protocol.handle(JSONObject().put("method", "ping"))!!.getJSONObject("error").getInt("code"))
        assertEquals(-32601, protocol.handle(request("unsupported"))!!.getJSONObject("error").getInt("code"))
        assertTrue(protocol.handle(request("ping"))!!.has("result"))
    }
}
