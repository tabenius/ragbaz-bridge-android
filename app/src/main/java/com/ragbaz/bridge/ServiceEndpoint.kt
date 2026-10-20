package com.ragbaz.bridge

import java.net.URI
import java.util.Locale

object ServiceEndpoint {
    fun normalize(raw: String): String {
        require(raw.length in 1..2048 && raw == raw.trim() && raw.none { it.isWhitespace() }) { "invalid service URL" }
        val uri = try { URI(if ("://" in raw) raw else "https://$raw") }
            catch (_: Exception) { throw IllegalArgumentException("invalid service URL") }
        require(uri.scheme.equals("https", ignoreCase = true) && uri.userInfo == null &&
            uri.rawQuery == null && uri.rawFragment == null && uri.rawPath in listOf("", "/") &&
            uri.port in listOf(-1, 443) && !uri.host.isNullOrBlank()) { "HTTPS service origin required" }
        val host = uri.host.lowercase(Locale.ROOT)
        require(host.length <= 253 && host.split('.').all {
            it.matches(Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"))
        }) { "invalid service hostname" }
        return "https://$host"
    }
    fun validateType(type: String) {
        require(type.matches(Regex("[a-z][a-z0-9_.-]{0,63}"))) { "invalid service type" }
    }
    fun validateKey(key: String) {
        require(key.length in 1..4096 && key.all { it.code in 33..126 }) { "invalid service key" }
    }
}
