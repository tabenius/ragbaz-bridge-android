package com.ragbaz.bridge

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** One allowlisted registry drives MCP discovery/calls and the catalog published to Falcon. */
class BridgeTools(private val execute: (JSONObject) -> JSONObject) {
    constructor(context: Context) : this({ BridgeRuntime(context).call(it) })
    private data class Tool(val name: String, val op: String, val description: String,
                            val parameter: String? = null, val integer: Boolean = false,
                            val remote: Boolean = false, val readOnly: Boolean = true)
    private val tools = listOf(
        Tool("bridge_get_identity", "phone.identity", "Read this bridge installation's persistent opaque phone UUID."),
        Tool("bridge_get_status", "status", "Read bridge runtime status and local timezone."),
        Tool("bridge_list_information", "inventory.list", "Read up to 100 recent local information records; no credentials."),
        Tool("bridge_describe_information", "class.call", "Read one information UUID and its class metadata.", "uuid"),
        Tool("bridge_list_events", "event.list", "Read up to 100 durable events after an event ID (default zero).", "after", integer = true),
        Tool("bridge_list_schedules", "schedule.list", "Read up to 100 local schedule records."),
        Tool("bridge_list_services", "service.list", "Read configured service origins/types/UUIDs, never API keys."),
        Tool("falcon_get_services", "falcon.services", "Ask a stored Falcon service which services it offers this phone UUID.", "uuid", remote = true),
        Tool("falcon_publish_tools", "falcon.sync", "Publish only this phone's tool catalog/identity to a stored Falcon service.", "uuid", remote = true, readOnly = false),
        Tool("bridge_list_plugins", "plugins.list", "Read up to 100 cached active plugin UUIDs/slugs for a service. No plugin code is executed.", "uuid"),
        Tool("falcon_sync_plugins", "plugins.sync", "Sync one page of unlocked plugin/version metadata using the saved datetime/cursor; repeat while has_more is true.", "uuid", remote = true, readOnly = false),
        Tool("falcon_get_plugin_version", "plugins.version", "Fetch latest, latest-1, latest-2 or an exact retained plugin manifest. Declared dependencies/capabilities do not install code or grant permissions.", "uuid", remote = true),
        Tool("bridge_get_capabilities", "unit.capabilities", "Read unit capability availability and granted app permissions, including app-private storage scope (alias)."),
        Tool("bridge_get_unit_capabilities", "unit.capabilities", "Read unit capability availability and granted app permissions, including app-private storage scope.")
    )

    fun catalog(): JSONArray = JSONArray().also { result ->
        tools.forEach { tool ->
            val properties = JSONObject()
            tool.parameter?.let { parameter ->
                properties.put(parameter, if (tool.integer) JSONObject().put("type", "integer").put("minimum", 0)
                    else JSONObject().put("type", "string").put("format", "uuid"))
            }
            if (tool.op == "plugins.list") {
                properties.put("after_slug", JSONObject().put("type", "string").put("maxLength", 80))
                properties.put("limit", JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 100))
            }
            if (tool.op == "plugins.sync") properties.put("d", JSONObject().put("oneOf", JSONArray()
                .put(JSONObject().put("type", "integer").put("const", 0)).put(JSONObject().put("type", "string"))))
            if (tool.op == "plugins.version") {
                properties.put("plugin_uuid", JSONObject().put("type", "string").put("format", "uuid"))
                properties.put("selector", JSONObject().put("type", "string").put("maxLength", 100))
            }
            val schema = JSONObject().put("type", "object").put("properties", properties).put("additionalProperties", false)
            if (tool.parameter != null && !tool.integer) schema.put("required", JSONArray(listOf(tool.parameter)))
            if (tool.op == "plugins.version") schema.put("required", JSONArray(listOf("uuid", "plugin_uuid")))
            result.put(JSONObject().put("name", tool.name).put("description", tool.description).put("inputSchema", schema)
                .put("outputSchema", JSONObject().put("type", "object"))
                .put("annotations", JSONObject().put("readOnlyHint", tool.readOnly).put("destructiveHint", false)
                    .put("idempotentHint", tool.op !in setOf("plugins.sync", "falcon.sync")).put("openWorldHint", tool.remote)))
        }
    }

    fun call(name: String, arguments: JSONObject): JSONObject {
        val tool = tools.firstOrNull { it.name == name } ?: throw IllegalArgumentException("unknown tool")
        val extra = when (tool.op) { "plugins.list" -> setOf("after_slug", "limit"); "plugins.sync" -> setOf("d"); "plugins.version" -> setOf("plugin_uuid", "selector"); else -> emptySet() }
        require(arguments.keys().asSequence().all { it == tool.parameter || it in extra }) { "unknown argument" }
        val request = JSONObject().put("op", tool.op)
        tool.parameter?.let { parameter ->
            if (tool.integer) {
                val value = arguments.opt(parameter) ?: 0L
                require(value is Number && value !is Double && value !is Float && value.toLong() >= 0) { "after must be a nonnegative integer" }
                request.put(parameter, value.toLong())
            } else {
                val value = arguments.opt(parameter) as? String ?: throw IllegalArgumentException("UUID required")
                require(java.util.UUID.fromString(value).toString() == value) { "canonical UUID required" }
                request.put(parameter, value)
            }
        }
        if (arguments.has("after_slug")) {
            val after = arguments.opt("after_slug") as? String ?: throw IllegalArgumentException("slug string required")
            require(after.length <= 80); request.put("after_slug", after)
        }
        if (arguments.has("limit")) {
            val limit = arguments.opt("limit"); require(limit is Int && limit in 1..100)
            request.put("limit", limit)
        }
        if (arguments.has("d")) {
            val value = arguments.opt("d")
            val timestamp = when (value) {
                is String -> PluginCatalog.datetime(value)
                is Number -> { require(value !is Float && value !is Double && value.toLong() == 0L); PluginCatalog.EPOCH }
                else -> throw IllegalArgumentException("datetime or zero required")
            }
            request.put("d", timestamp)
        }
        if (tool.op == "plugins.version") {
            val id = arguments.opt("plugin_uuid") as? String ?: throw IllegalArgumentException("plugin UUID required")
            require(java.util.UUID.fromString(id).toString() == id); request.put("plugin_uuid", id)
            if (arguments.has("selector")) {
                val selector = arguments.opt("selector") as? String ?: throw IllegalArgumentException("selector string required")
                require(selector.length in 1..100); request.put("selector", selector)
            }
        }
        if (tool.op == "class.call") request.put("procedure", "describe")
        val data = try { execute(request) }
            catch (_: Exception) { JSONObject().put("ok", false).put("error", "tool_execution_failed") }
        return JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", data.toString())))
            .put("structuredContent", data).put("isError", data.optBoolean("ok", true).not())
    }
}
