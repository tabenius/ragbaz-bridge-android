package com.ragbaz.bridge

import org.json.JSONObject
import org.json.JSONArray

/** Stateless MCP JSON-RPC subset: tools only, no sessions, SSE, resources or prompts. */
class McpProtocol(private val catalog: () -> JSONArray, private val invoke: (String, JSONObject) -> JSONObject) {
    fun handle(request: JSONObject): JSONObject? {
        val id = request.opt("id") ?: JSONObject.NULL
        if (request.optString("jsonrpc") == "2.0" && !request.has("method") && request.has("id") &&
            (request.has("result") xor request.has("error"))) return null
        if (request.optString("jsonrpc") != "2.0" || request.opt("method") !is String ||
            (request.has("id") && id !is String && id !is Number)) return error(JSONObject.NULL, -32600, "Invalid request")
        if (!request.has("id")) return null
        val method = request.getString("method")
        val params = if (!request.has("params")) JSONObject() else request.optJSONObject("params")
            ?: return error(id, -32602, "Object parameters required")
        val result = try {
            when (method) {
                "initialize" -> JSONObject().put("protocolVersion", VERSION)
                    .put("serverInfo", JSONObject().put("name", "ragbaz-android-bridge").put("version", "0.1.0"))
                    .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
                "ping" -> JSONObject()
                "tools/list" -> {
                    require(params.keys().asSequence().all { it == "cursor" } && !params.has("cursor"))
                    JSONObject().put("tools", catalog()) // Small fixed registry fits one page.
                }
                "tools/call" -> {
                    require(params.keys().asSequence().all { it in setOf("name", "arguments") })
                    val name = params.opt("name") as? String ?: throw IllegalArgumentException()
                    val arguments = if (!params.has("arguments")) JSONObject() else params.optJSONObject("arguments")
                        ?: throw IllegalArgumentException()
                    invoke(name, arguments)
                }
                else -> return error(id, -32601, "Method not found")
            }
        } catch (_: Exception) { return error(id, -32602, "Invalid tool or arguments") }
        return JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result)
    }
    companion object {
        const val VERSION = "2025-06-18"
        fun error(id: Any, code: Int, message: String) = JSONObject().put("jsonrpc", "2.0").put("id", id)
            .put("error", JSONObject().put("code", code).put("message", message))
    }
}
