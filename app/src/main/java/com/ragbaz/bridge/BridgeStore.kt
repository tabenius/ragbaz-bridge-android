package com.ragbaz.bridge

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

class BridgeStore(context: Context) : SQLiteOpenHelper(context, "bridge.db", null, 4) {
    override fun onConfigure(db: SQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE information(uuid TEXT PRIMARY KEY, registered_datetime TEXT NOT NULL, filename TEXT NOT NULL, class TEXT NOT NULL, title TEXT NOT NULL, description TEXT NOT NULL)")
        db.execSQL("CREATE TABLE class_data(uuid TEXT NOT NULL REFERENCES information(uuid) ON DELETE CASCADE, class TEXT NOT NULL, data TEXT NOT NULL, PRIMARY KEY(uuid,class))")
        db.execSQL("CREATE TABLE schedules(uuid TEXT PRIMARY KEY, expression TEXT NOT NULL, timezone TEXT NOT NULL, next_ms INTEGER NOT NULL, payload TEXT NOT NULL, state TEXT NOT NULL DEFAULT 'pending', download_id INTEGER, error TEXT)")
        db.execSQL("CREATE TABLE events(id INTEGER PRIMARY KEY AUTOINCREMENT, registered_datetime TEXT NOT NULL, kind TEXT NOT NULL, payload TEXT NOT NULL)")
        createServices(db)
        createPlugins(db)
        createPluginVersions(db)
    }
    // Keep v2–v4 databases from the feature branch upgrade-compatible. This
    // runtime does not access credentials or synchronize plugin catalogs.
    private fun createServices(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE services(uuid TEXT PRIMARY KEY, url TEXT NOT NULL, type TEXT NOT NULL, registered_datetime TEXT NOT NULL, updated_datetime TEXT NOT NULL, key_ciphertext BLOB NOT NULL, UNIQUE(url,type))")
    }
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        check(old in 1..3 && new == 4) { "unsupported schema migration" }
        if (old < 2) createServices(db)
        if (old < 3) createPlugins(db)
        createPluginVersions(db)
    }
    private fun createPlugins(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE plugins(service_uuid TEXT NOT NULL REFERENCES services(uuid) ON DELETE CASCADE, uuid TEXT NOT NULL, slug TEXT NOT NULL, updated_datetime TEXT NOT NULL, deleted INTEGER NOT NULL, PRIMARY KEY(service_uuid,uuid), UNIQUE(service_uuid,slug))")
        db.execSQL("CREATE TABLE plugin_sync(service_uuid TEXT PRIMARY KEY REFERENCES services(uuid) ON DELETE CASCADE, last_updated_datetime TEXT NOT NULL, pending_cursor TEXT)")
    }
    private fun createPluginVersions(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE plugins ADD COLUMN latest_version TEXT")
        db.execSQL("ALTER TABLE plugins ADD COLUMN last_version_updated_datetime TEXT")
        db.execSQL("CREATE TABLE plugin_versions(service_uuid TEXT NOT NULL REFERENCES services(uuid) ON DELETE CASCADE, plugin_uuid TEXT NOT NULL, version TEXT NOT NULL, published_datetime TEXT NOT NULL, manifest_json TEXT NOT NULL, PRIMARY KEY(service_uuid,plugin_uuid,version))")
    }
    fun utc(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date())

    fun rows(sql: String, args: Array<String> = emptyArray()): JSONArray {
        val result = JSONArray()
        readableDatabase.rawQuery(sql, args).use { cursor ->
            while (cursor.moveToNext()) {
                val row = JSONObject()
                cursor.columnNames.forEachIndexed { i, name ->
                    row.put(name, if (cursor.isNull(i)) JSONObject.NULL else cursor.getString(i))
                }
                result.put(row)
            }
        }
        return result
    }

    fun register(data: JSONObject): String {
        val id = data.optString("uuid").ifEmpty { UUID.randomUUID().toString() }
        require(UUID.fromString(id).toString() == id) { "canonical UUID required" }
        require(data.getString("class") in setOf("file", "model", "download")) { "unknown class" }
        val values = ContentValues().apply {
            put("uuid", id); put("registered_datetime", utc())
            listOf("filename", "class", "title", "description").forEach {
                val text = data.optString(it)
                require(text.length <= 4096)
                put(it, text)
            }
        }
        writableDatabase.insertOrThrow("information", null, values)
        return id
    }

    fun annotate(id: String, klass: String, data: JSONObject) {
        require(klass.matches(Regex("[a-z][a-z0-9_.-]{0,63}")))
        require(data.toString().length <= 16384)
        val inserted = writableDatabase.insertWithOnConflict("class_data", null, ContentValues().apply {
            put("uuid", id); put("class", klass); put("data", data.toString())
        }, SQLiteDatabase.CONFLICT_REPLACE)
        check(inserted != -1L) { "class annotation failed" }
    }

    fun event(kind: String, data: JSONObject): JSONObject {
        val at = utc()
        val id = writableDatabase.insertOrThrow("events", null, ContentValues().apply {
            put("registered_datetime", at); put("kind", kind); put("payload", data.toString())
        })
        // Durable replay, bounded retention; consumers must notice gaps in event IDs.
        writableDatabase.execSQL("DELETE FROM events WHERE id <= ?", arrayOf(id - 10000))
        return JSONObject().put("id", id).put("kind", kind).put("registered_datetime", at).put("payload", data)
    }
}
