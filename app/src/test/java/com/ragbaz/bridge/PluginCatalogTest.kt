package com.ragbaz.bridge

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class PluginCatalogTest {
    @Test fun zeroAndCanonicalDatetime() {
        assertEquals(PluginCatalog.EPOCH, PluginCatalog.datetime("0"))
        assertEquals("2026-10-20T19:50:00.000Z", PluginCatalog.datetime("2026-10-20T19:50:00.000Z"))
    }
    @Test fun malformedDatetimeIsRefused() {
        listOf("yesterday", "2026-02-30T00:00:00.000Z", "2026-10-20", "2026-10-20T19:50:00Z").forEach {
            try { PluginCatalog.datetime(it); fail("invalid datetime accepted") } catch (_: IllegalArgumentException) { }
        }
    }
    @Test fun pluginToolsAreMetadataOnlyAndValidatePaging() {
        val tools = BridgeTools { req -> JSONObject().put("ok", true).put("request", req) }
        val id = "12345678-1234-1234-1234-123456789abc"
        val result = tools.call("falcon_sync_plugins", JSONObject().put("uuid", id).put("d", 0)).getJSONObject("structuredContent")
        assertEquals("plugins.sync", result.getJSONObject("request").getString("op"))
        assertEquals(PluginCatalog.EPOCH, result.getJSONObject("request").getString("d"))
        try { tools.call("bridge_list_plugins", JSONObject().put("uuid", id).put("limit", 101)); fail("limit accepted") }
        catch (_: IllegalArgumentException) { }
        try { tools.call("plugin_execute", JSONObject()); fail("execution exposed") }
        catch (_: IllegalArgumentException) { }
    }
}
