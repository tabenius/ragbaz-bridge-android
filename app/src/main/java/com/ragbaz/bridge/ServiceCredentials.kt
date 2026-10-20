package com.ragbaz.bridge

import android.content.ContentValues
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
class ServiceCredentials(private val store: BridgeStore) {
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
        val rows = store.rows("SELECT url,type FROM services WHERE uuid=?", arrayOf(id))
        require(rows.length() == 1) { "unknown service uuid" }
        val row = rows.getJSONObject(0); val url = row.getString("url"); val type = row.getString("type")
        require(type == "falcon") { "login adapter not implemented for this service type" }
        val encrypted = store.readableDatabase.rawQuery("SELECT key_ciphertext FROM services WHERE uuid=?", arrayOf(id)).use {
            check(it.moveToFirst()); it.getBlob(0)
        }
        val clear = try { CredentialCrypto.open(masterKey(), encrypted, aad(url, type)) }
            catch (_: Exception) { return JSONObject().put("ok", false).put("error", "credential_unavailable") }
        return try { falconLogin(id, url, clear.toString(Charsets.UTF_8)) }
            finally { clear.fill(0) }
    }

    private fun falconLogin(id: String, url: String, key: String): JSONObject {
        var connection: HttpURLConnection? = null
        val result = JSONObject().put("uuid", id).put("type", "falcon")
        try {
            connection = URL("$url/api/v0/").openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false // Never forward the credential to redirects.
            connection.connectTimeout = 4000; connection.readTimeout = 2000
            connection.useCaches = false
            connection.setRequestProperty("Authorization", "Bearer $key")
            connection.setRequestProperty("Accept", "application/json")
            val started = android.os.SystemClock.elapsedRealtime()
            val status = connection.responseCode
            result.put("http_status", status)
            if (status != 200) return result.put("ok", false).put("authenticated", false)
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
            val isFalcon = JSONObject(output.toString("UTF-8")).optString("service") == "Falcon"
            return result.put("ok", isFalcon).put("authenticated", isFalcon)
                .put("error", if (isFalcon) JSONObject.NULL else "unexpected_service_response")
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
