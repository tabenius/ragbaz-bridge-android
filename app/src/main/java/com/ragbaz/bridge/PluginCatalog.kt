package com.ragbaz.bridge

import android.content.Context
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** Metadata-only catalog: nothing here downloads, installs, loads or executes plugin code. */
class PluginCatalog(private val context: Context, private val store: BridgeStore) {
    fun list(request: JSONObject): JSONObject {
        val id = request.getString("uuid")
        val after = request.optString("after_slug", "")
        val limit = request.optInt("limit", 100); require(limit in 1..100)
        val rows = store.rows("SELECT uuid,slug,updated_datetime,latest_version,last_version_updated_datetime FROM plugins WHERE service_uuid=? AND deleted=0 AND slug>? ORDER BY slug LIMIT ?",
            arrayOf(id, after, (limit + 1).toString()))
        val more = rows.length() > limit
        if (more) rows.remove(rows.length() - 1)
        return JSONObject().put("plugins", rows).put("has_more", more)
            .put("next_slug", if (more) rows.getJSONObject(rows.length() - 1).getString("slug") else JSONObject.NULL)
    }

    fun sync(request: JSONObject): JSONObject {
        if (!syncLock.tryAcquire()) return JSONObject().put("ok", false).put("error", "plugin_sync_in_progress")
        return try { syncPage(request) } finally { syncLock.release() }
    }

    private fun syncPage(request: JSONObject): JSONObject {
        val id = request.getString("uuid")
        val current = store.rows("SELECT last_updated_datetime,pending_cursor FROM plugin_sync WHERE service_uuid=?", arrayOf(id))
        val prior = if (current.length() == 1) current.getJSONObject(0) else JSONObject().put("last_updated_datetime", EPOCH)
        val explicit = request.has("d")
        val since = if (explicit) datetime(request.get("d").toString()) else prior.getString("last_updated_datetime")
        val cursor = if (!explicit && !prior.isNull("pending_cursor")) prior.optString("pending_cursor") else ""
        val uri = Uri.Builder().path("/api/v0/plugins").appendQueryParameter("d", since)
        if (cursor.isNotEmpty()) uri.appendQueryParameter("cursor", cursor)
        val result = ServiceCredentials(store, context).falconRequest(id, uri.build().toString())
        if (!result.optBoolean("ok")) return result
        val data = result.getJSONObject("response")
        val watermark = datetime(data.getString("last_updated_datetime"))
        require(watermark >= since)
        val plugins = data.getJSONArray("plugins"); require(plugins.length() <= 100)
        val next = if (data.isNull("next_cursor")) null else data.getString("next_cursor").also { require(it.length in 1..1024) }
        val seen = mutableSetOf<String>()
        for (i in 0 until plugins.length()) {
            val plugin = plugins.getJSONObject(i); val uuid = plugin.getString("uuid")
            require(java.util.UUID.fromString(uuid).toString() == uuid && seen.add(uuid))
            require(plugin.getString("slug").matches(Regex("[a-z0-9]+(?:-[a-z0-9]+)*")) && plugin.getString("slug").length <= 80)
            require(datetime(plugin.getString("updated_datetime")) > since && plugin.getString("updated_datetime") <= watermark)
            require(plugin.opt("deleted") is Boolean)
            if (!plugin.isNull("latest_version")) require(plugin.getString("latest_version").length in 1..100)
            if (!plugin.isNull("last_version_updated_datetime")) require(datetime(plugin.getString("last_version_updated_datetime")) <= plugin.getString("updated_datetime"))
        }
        val db = store.writableDatabase; db.beginTransaction()
        try {
            if (explicit && since == EPOCH) {
                db.delete("plugins", "service_uuid=?", arrayOf(id))
                db.delete("plugin_versions", "service_uuid=?", arrayOf(id))
            }
            for (i in 0 until plugins.length()) {
                val plugin = plugins.getJSONObject(i)
                db.insertWithOnConflict("plugins", null, ContentValues().apply {
                    put("service_uuid", id); put("uuid", plugin.getString("uuid")); put("slug", plugin.getString("slug"))
                    put("updated_datetime", plugin.getString("updated_datetime")); put("deleted", if (plugin.getBoolean("deleted")) 1 else 0)
                    if (plugin.isNull("latest_version")) putNull("latest_version") else put("latest_version", plugin.getString("latest_version"))
                    if (plugin.isNull("last_version_updated_datetime")) putNull("last_version_updated_datetime") else put("last_version_updated_datetime", plugin.getString("last_version_updated_datetime"))
                }, SQLiteDatabase.CONFLICT_REPLACE)
                if (plugin.getBoolean("deleted")) db.delete("plugin_versions", "service_uuid=? AND plugin_uuid=?", arrayOf(id, plugin.getString("uuid")))
            }
            val committed = if (next == null) watermark else if (explicit) since else prior.getString("last_updated_datetime")
            db.insertWithOnConflict("plugin_sync", null, ContentValues().apply {
                put("service_uuid", id); put("last_updated_datetime", committed)
                if (next == null) putNull("pending_cursor") else put("pending_cursor", next)
            }, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
            return JSONObject().put("ok", true).put("phone_id", PhoneIdentity.get(context)).put("received", plugins.length())
                .put("has_more", next != null).put("last_updated_datetime", committed).put("catalog_datetime", watermark)
        } finally { db.endTransaction() }
    }

    fun version(request: JSONObject): JSONObject {
        val service = request.getString("uuid")
        val plugin = request.getString("plugin_uuid")
        require(java.util.UUID.fromString(plugin).toString() == plugin)
        val selector = request.optString("selector", "latest")
        require(selector.length <= 100 && selector.matches(Regex("latest(?:-[12])?|[0-9]+\\.[0-9]+\\.[0-9]+(?:-[0-9A-Za-z.-]+)?(?:\\+[0-9A-Za-z.-]+)?"))) { "version selector required" }
        val path = Uri.Builder().path("/api/v0/plugins").appendPath(plugin).appendPath("versions").appendPath(selector).build().toString()
        val result = ServiceCredentials(store, context).falconRequest(service, path)
        if (!result.optBoolean("ok")) return result
        val data = result.getJSONObject("response")
        require(data.getString("uuid") == plugin)
        val published = datetime(data.getString("published_datetime"))
        require(data.getString("version").length in 1..100 && data.getJSONArray("dependencies").length() <= 64 && data.getJSONArray("capabilities").length() <= 32)
        val db = store.writableDatabase; db.beginTransaction()
        try {
            db.insertWithOnConflict("plugin_versions", null, ContentValues().apply {
                put("service_uuid", service); put("plugin_uuid", plugin); put("version", data.getString("version"))
                put("published_datetime", published); put("manifest_json", data.toString())
            }, SQLiteDatabase.CONFLICT_REPLACE)
            db.execSQL("DELETE FROM plugin_versions WHERE service_uuid=? AND plugin_uuid=? AND version NOT IN (SELECT version FROM plugin_versions WHERE service_uuid=? AND plugin_uuid=? ORDER BY published_datetime DESC LIMIT 3)", arrayOf(service, plugin, service, plugin))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return JSONObject().put("ok", true).put("phone_id", PhoneIdentity.get(context)).put("plugin", data)
    }

    companion object {
        private val syncLock = java.util.concurrent.Semaphore(1)
        const val EPOCH = "1970-01-01T00:00:00.000Z"
        fun datetime(value: String): String {
            if (value == "0") return EPOCH
            val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply { isLenient = false; timeZone = TimeZone.getTimeZone("UTC") }
            val parsed = try { format.parse(value) } catch (_: Exception) { null }
            require(parsed != null && format.format(parsed) == value) { "canonical UTC datetime required" }
            return value
        }
    }
}
