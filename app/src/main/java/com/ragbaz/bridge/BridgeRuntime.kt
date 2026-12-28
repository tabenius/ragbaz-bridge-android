package com.ragbaz.bridge

import android.app.DownloadManager
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.app.job.JobParameters
import android.app.job.JobService
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import androidx.core.database.sqlite.transaction
import org.json.JSONObject
import java.util.TimeZone
import java.util.UUID

/** Typed operations only: inventory metadata cannot supply executable code or shell commands. */
class BridgeRuntime(private val context: Context) {
    private val store = BridgeStore(context)
    fun call(request: JSONObject): JSONObject = store.use {
        when (request.getString("op")) {
            "status" -> JSONObject().put("ok", true).put("timezone", TimeZone.getDefault().id)
                .put("classes", org.json.JSONArray(listOf("file", "model", "download")))
            "schedule.add" -> {
                val payload = request.getJSONObject("command")
                require(payload.getString("op") == "download") { "only typed downloads supported" }
                val uri = Uri.parse(payload.getString("url"))
                require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null)
                require(payload.toString().length <= 8192) { "download command too large" }
                require(!payload.has("allow_metered") || payload.get("allow_metered") is Boolean)
                val name = payload.getString("filename")
                require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,159}"))) { "unsafe filename" }
                val expression = request.optString("when", "now")
                val zone = request.optString("timezone", TimeZone.getDefault().id)
                val due = Schedule.next(expression, zone, System.currentTimeMillis())
                val id = UUID.randomUUID().toString()
                store.writableDatabase.insertOrThrow("schedules", null, ContentValues().apply {
                    put("uuid", id); put("expression", expression); put("timezone", zone)
                    put("next_ms", due); put("payload", payload.toString())
                })
                JSONObject().put("uuid", id).put("next_ms", due).put("timezone", zone)
                    .put("armed", restore(context))
            }
            "schedule.list" -> JSONObject().put("schedules", store.rows("SELECT * FROM schedules ORDER BY next_ms LIMIT 100"))
            "schedule.cancel" -> {
                val changed = store.writableDatabase.update("schedules", ContentValues().apply { put("state", "cancelled") },
                    "uuid=? AND state='pending'", arrayOf(request.getString("uuid")))
                JSONObject().put("cancelled", changed == 1).put("armed", restore(context))
            }
            "inventory.register" -> JSONObject().put("uuid", store.register(request.getJSONObject("information")))
            "inventory.list" -> JSONObject().put("information", store.rows("SELECT * FROM information ORDER BY registered_datetime DESC LIMIT 100"))
            "class.call" -> {
                val id = request.getString("uuid")
                require(store.rows("SELECT uuid FROM information WHERE uuid=?", arrayOf(id)).length() == 1) { "unknown uuid" }
                when (request.getString("procedure")) {
                    "describe" -> JSONObject().put("information", store.rows("SELECT * FROM information WHERE uuid=?", arrayOf(id)))
                        .put("classes", store.rows("SELECT class,data FROM class_data WHERE uuid=?", arrayOf(id)))
                    "annotate" -> {
                        require(request.getString("class") != "download") { "reserved class" }
                        store.annotate(id, request.getString("class"), request.getJSONObject("data"))
                        JSONObject().put("ok", true)
                    }
                    "download.status" -> {
                        val data = store.rows("SELECT data FROM class_data WHERE uuid=? AND class='download'", arrayOf(id))
                        require(data.length() == 1) { "uuid has no download class" }
                        val downloadId = JSONObject(data.getJSONObject(0).getString("data")).getLong("download_id")
                        val dm = context.getSystemService(DownloadManager::class.java)
                        dm.query(DownloadManager.Query().setFilterById(downloadId)).use { c ->
                            require(c.moveToFirst()) { "download no longer exists" }
                            JSONObject().put("status", c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)))
                                .put("reason", c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)))
                                .put("bytes", c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)))
                        }
                    }
                    else -> error("unknown class procedure")
                }
            }
            "event.receive" -> {
                val kind = request.getString("kind")
                require(kind.matches(Regex("external\\.[a-zA-Z0-9_.-]{1,64}"))) { "external event namespace required" }
                val payload = request.getJSONObject("payload")
                require(payload.toString().length <= 16384)
                store.event(kind, payload)
            }
            "event.list" -> JSONObject().put("events", store.rows("SELECT * FROM events WHERE id>? ORDER BY id LIMIT 100",
                arrayOf(request.optLong("after", 0).toString())))
            else -> error("unknown operation")
        }
    }

    companion object {
        private const val JOB_ID = 7401
        // Serialize scheduling and dispatch, including simultaneous boot and service starts.
        @Synchronized fun restore(context: Context): Boolean = try {
            BridgeStore(context).use { store ->
                val row = store.rows("SELECT MIN(next_ms) AS due FROM schedules WHERE state IN ('pending','submitting')")
                    .getJSONObject(0)
                val jobs = context.getSystemService(JobScheduler::class.java)
                if (row.isNull("due")) {
                    jobs.cancel(JOB_ID)
                    true
                } else {
                    val delay = (row.getLong("due") - System.currentTimeMillis()).coerceAtLeast(0)
                    jobs.schedule(JobInfo.Builder(JOB_ID, ComponentName(context, DownloadJob::class.java))
                        // Give Android a minute to batch ready work before requesting dispatch.
                        .setMinimumLatency(delay).setOverrideDeadline(delay + 60_000)
                        .setPersisted(true).build()) == JobScheduler.RESULT_SUCCESS
                }
            }
        } catch (_: RuntimeException) {
            android.util.Log.w("RagbazBridge", "Could not arm persisted downloads")
            false
        }

        // A pending DownloadManager row may not yet have a local URI. Its description
        // identifies the occurrence even if the process died immediately after enqueue.
        private fun recover(dm: DownloadManager, url: String, destination: Uri, marker: String): Long {
            var match: Long? = null
            dm.query(DownloadManager.Query()).use { cursor ->
                while (cursor.moveToNext()) {
                    fun value(column: String) = cursor.getString(cursor.getColumnIndexOrThrow(column))
                    if (value(DownloadManager.COLUMN_URI) != url) continue
                    if (value(DownloadManager.COLUMN_DESCRIPTION) != marker &&
                        value(DownloadManager.COLUMN_LOCAL_URI) != destination.toString()) continue
                    check(match == null) { "ambiguous submission" }
                    match = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_ID))
                }
            }
            return checkNotNull(match) { "unconfirmed submission" }
        }

        @Synchronized fun submitDue(context: Context, active: () -> Boolean) {
            BridgeStore(context).use { store ->
                val due = store.rows("SELECT * FROM schedules WHERE state IN ('pending','submitting') AND next_ms<=? ORDER BY next_ms LIMIT 10",
                    arrayOf(System.currentTimeMillis().toString()))
                val db = store.writableDatabase
                val dm = context.getSystemService(DownloadManager::class.java)
                for (i in 0 until due.length()) {
                    if (!active()) return
                    val row = due.getJSONObject(i)
                    val id = row.getString("uuid")
                    val recovering = row.getString("state") == "submitting"
                    if (!recovering) {
                        val claimed = db.update("schedules", ContentValues().apply { put("state", "submitting") },
                            "uuid=? AND state='pending'", arrayOf(id))
                        if (claimed != 1) continue
                    }
                    try {
                        val payload = JSONObject(row.getString("payload"))
                        val filename = payload.getString("filename")
                        val url = payload.getString("url")
                        val expression = row.getString("expression")
                        val recurring = expression.trim().split(Regex("\\s+")).size == 5
                        val itemId = if (recurring) Schedule.occurrence(id, row.getLong("next_ms")) else id
                        val marker = "Ragbaz Bridge $itemId"
                        val root = checkNotNull(context.getExternalFilesDir(null))
                        val file = java.io.File(root, "downloads/$itemId/$filename")
                        val destination = Uri.fromFile(file)
                        val downloadId = if (recovering) {
                            recover(dm, url, destination, marker)
                        } else {
                            check(file.parentFile!!.mkdirs() || file.parentFile!!.isDirectory)
                            dm.enqueue(DownloadManager.Request(Uri.parse(url))
                                .setDestinationUri(destination).setTitle(filename).setDescription(marker)
                                .setAllowedOverMetered(payload.optBoolean("allow_metered", false))
                                .setAllowedOverRoaming(false))
                        }
                        val next = if (recurring) Schedule.next(expression, row.getString("timezone"),
                            System.currentTimeMillis()) else null
                        db.transaction {
                            store.register(JSONObject().put("uuid", itemId).put("filename", file.absolutePath)
                                .put("class", "download").put("title", filename)
                                .put("description", "Scheduled download. Query download.status before use."))
                            store.annotate(itemId, "download", JSONObject().put("download_id", downloadId).put("url", url))
                            update("schedules", ContentValues().apply {
                                put("state", if (recurring) "pending" else "submitted")
                                put("download_id", downloadId)
                                if (next != null) put("next_ms", next)
                            }, "uuid=?", arrayOf(id))
                            store.event("download.submitted", JSONObject().put("uuid", itemId)
                                .put("schedule_uuid", id).put("download_id", downloadId).put("recovered", recovering))
                        }
                    } catch (e: Exception) {
                        // Never enqueue again if Android cannot confirm the handoff.
                        db.update("schedules", ContentValues().apply {
                            put("state", "error")
                            put("error", if (recovering) "unconfirmed submission" else e.javaClass.simpleName)
                        }, "uuid=?", arrayOf(id))
                    }
                }
            }
        }
    }
}

class DownloadJob : JobService() {
    @Volatile private var running: JobParameters? = null

    override fun onStartJob(params: JobParameters): Boolean {
        running = params
        Thread {
            try {
                BridgeRuntime.submitDue(this) { running === params }
                if (running === params) jobFinished(params, !BridgeRuntime.restore(this))
            } catch (_: RuntimeException) {
                if (running === params) jobFinished(params, true)
            }
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        if (running === params) running = null
        return true
    }
}
