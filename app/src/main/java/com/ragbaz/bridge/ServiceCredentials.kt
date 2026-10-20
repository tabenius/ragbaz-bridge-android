package com.ragbaz.bridge

import android.content.ContentValues
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.util.UUID
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Never return/export plaintext credentials. Service metadata is public only to bridge-authorized callers. */
class ServiceCredentials(private val store: BridgeStore, private val context: Context) {
    private fun masterKey(): SecretKey = synchronized(keyLock) {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keys.getKey(ALIAS, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).setUserAuthenticationRequired(false).build())
        }.generateKey()
    }

    fun put(request: JSONObject): JSONObject {
        // Do not use JSONObject conversion errors that could include the secret value.
        val rawURL = request.opt("url") as? String ?: error("service URL required")
        val type = request.opt("type") as? String ?: error("service type required")
        val secret = request.opt("key") as? String ?: error("service key required")
        val url = ServiceEndpoint.normalize(rawURL)
        ServiceEndpoint.validateType(type); ServiceEndpoint.validateKey(secret)
        val clear = secret.toByteArray(Charsets.UTF_8)
        val encrypted = try { CredentialCrypto.seal(masterKey(), clear, aad(url, type)) }
            catch (_: Exception) { error("credential encryption unavailable") }
            finally { clear.fill(0) }
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val rows = store.rows("SELECT uuid FROM services WHERE url=? AND type=?", arrayOf(url, type))
            val exists = rows.length() == 1
            val id = if (exists) rows.getJSONObject(0).getString("uuid") else UUID.randomUUID().toString()
            val values = ContentValues().apply {
                put("url", url); put("type", type); put("updated_datetime", store.utc()); put("key_ciphertext", encrypted)
                if (!exists) { put("uuid", id); put("registered_datetime", store.utc()) }
            }
            if (exists) db.update("services", values, "uuid=?", arrayOf(id)) else db.insertOrThrow("services", null, values)
            if (exists) {
                // A replacement key may identify another registered client: never reuse its predecessor's plugin visibility/cache.
                db.delete("plugins", "service_uuid=?", arrayOf(id)); db.delete("plugin_sync", "service_uuid=?", arrayOf(id))
                db.delete("plugin_versions", "service_uuid=?", arrayOf(id))
            }
            db.setTransactionSuccessful()
            return JSONObject().put("ok", true).put("uuid", id).put("url", url).put("type", type)
                .put("key_stored", true).put("replaced", exists)
        } finally { db.endTransaction() }
    }

    fun list(): JSONObject = JSONObject().put("services", store.rows(
        "SELECT uuid,url,type,registered_datetime,updated_datetime FROM services ORDER BY url,type"))

    fun remove(id: String): JSONObject = JSONObject().put("ok", true)
        .put("removed", store.writableDatabase.delete("services", "uuid=?", arrayOf(id)) == 1)

    fun login(id: String): JSONObject {
        val response = falconRequest(id, "/api/v0/")
        val authenticated = response.optBoolean("ok") && response.optJSONObject("response")?.optString("service") == "Falcon"
        response.remove("response")
        return response.put("authenticated", authenticated).put("ok", authenticated)
    }

    fun falconRequest(id: String, path: String, body: JSONObject? = null): JSONObject {
        require(path in setOf("/api/v0/", "/api/v0/phones/register", "/api/v0/phones/me/services") ||
            path.startsWith("/api/v0/plugins?") || path.matches(Regex("/api/v0/plugins/[0-9a-f-]{36}/versions/[0-9A-Za-z.+%_-]+"))) { "unsupported Falcon operation" }
        val rows = store.rows("SELECT url,type FROM services WHERE uuid=?", arrayOf(id))
        require(rows.length() == 1) { "unknown service uuid" }
        val row = rows.getJSONObject(0); val url = row.getString("url"); val type = row.getString("type")
        require(type == "falcon") { "login adapter not implemented for this service type" }
        val encrypted = store.readableDatabase.rawQuery("SELECT key_ciphertext FROM services WHERE uuid=?", arrayOf(id)).use {
            check(it.moveToFirst()); it.getBlob(0)
        }
        val clear = try { CredentialCrypto.open(masterKey(), encrypted, aad(url, type)) }
            catch (_: Exception) { return JSONObject().put("ok", false).put("error", "credential_unavailable") }
        return try { requestFalcon(id, url, clear.toString(Charsets.UTF_8), path, body) }
            finally { clear.fill(0) }
    }

    private fun requestFalcon(id: String, url: String, key: String, path: String, body: JSONObject?): JSONObject {
        var connection: HttpURLConnection? = null
        val phoneId = PhoneIdentity.get(context)
        val result = JSONObject().put("uuid", id).put("type", "falcon").put("phone_id", phoneId)
        try {
            connection = URL("$url$path").openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false // Never forward the credential to redirects.
            connection.connectTimeout = 4000; connection.readTimeout = 2000
            connection.useCaches = false
            connection.setRequestProperty("Authorization", "Bearer $key")
            connection.setRequestProperty("X-Falcon-Phone-Id", phoneId)
            connection.setRequestProperty("Accept", "application/json")
            if (body != null) {
                connection.requestMethod = "POST"; connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val started = android.os.SystemClock.elapsedRealtime()
            val status = connection.responseCode
            result.put("http_status", status)
            if (status !in 200..201) return result.put("ok", false)
                .put("error", if (status in 300..399) "redirect_refused" else "authentication_check_failed")
            val output = java.io.ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(2048)
                while (true) {
                    check(android.os.SystemClock.elapsedRealtime() - started < 7000) { "response deadline" }
                    val size = input.read(buffer)
                    if (size < 0) break
                    check(output.size() + size <= 65536) { "response too large" }
                    output.write(buffer, 0, size)
                }
            }
            val response = JSONObject(output.toString("UTF-8"))
            if (response.has("phone_id")) check(response.getString("phone_id") == phoneId)
            return result.put("ok", true).put("response", response)
        } catch (_: Exception) {
            // Never return exception text, response bodies, headers or the key.
            return result.put("ok", false).put("authenticated", false).put("error", "service_connection_failed")
        } finally { connection?.disconnect() }
    }

    companion object {
        private const val ALIAS = "ragbaz.service-credentials.v1"
        private val keyLock = Any()
        private fun aad(url: String, type: String) = (url + "\u0000" + type).toByteArray(Charsets.UTF_8)
    }
}
