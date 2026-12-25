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
import org.json.JSONObject
import java.util.TimeZone
import java.util.UUID

/** Typed operations only: inventory metadata cannot supply executable code or shell commands. */
class BridgeRuntime(private val context: Context) {
    private val store = BridgeStore(context)
    fun call(request: JSONObject, privateProvisioning: Boolean = false): JSONObject = store.use {
        when (request.getString("op")) {
            "service.put" -> {
                require(privateProvisioning) { "private provisioning required; use the stdin helper" }
                ServiceCredentials(store, context).put(request)
            }
            "service.list" -> ServiceCredentials(store, context).list()
            "service.remove" -> ServiceCredentials(store, context).remove(request.getString("uuid"))
            "service.login" -> ServiceCredentials(store, context).login(request.getString("uuid"))
            "phone.identity" -> JSONObject().put("phone_id", PhoneIdentity.get(context))
            "tools.list" -> JSONObject().put("phone_id", PhoneIdentity.get(context)).put("tools", BridgeTools(context).catalog())
            "falcon.sync" -> ServiceCredentials(store, context).falconRequest(request.getString("uuid"),
                "/api/v0/phones/register", JSONObject().put("phone_id", PhoneIdentity.get(context))
                    .put("tools", BridgeTools(context).catalog()))
            "falcon.services" -> ServiceCredentials(store, context).falconRequest(request.getString("uuid"), "/api/v0/phones/me/services")
            "plugins.list" -> PluginCatalog(context, store).list(request)
            "plugins.sync" -> PluginCatalog(context, store).sync(request)
            "plugins.version" -> PluginCatalog(context, store).version(request)
            "phone.capabilities", "unit.capabilities" -> {
                val pm = context.packageManager
                fun granted(permission: String) = pm.checkPermission(permission, context.packageName) == android.content.pm.PackageManager.PERMISSION_GRANTED
                JSONObject().put("phone_id", PhoneIdentity.get(context)).put("capabilities", JSONObject()
                    .put("MICROPHONE", JSONObject().put("available", pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_MICROPHONE)).put("granted", granted("android.permission.RECORD_AUDIO")))
                    .put("CAMERA", JSONObject().put("available", pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY)).put("granted", granted("android.permission.CAMERA")))
                    .put("STORAGE", JSONObject().put("available", true).put("granted", context.filesDir.canWrite()).put("scope", "app-private"))
                    .put("NETWORK", JSONObject().put("available", true).put("granted", granted("android.permission.INTERNET"))))
            }
            "status" -> JSONObject().put("ok", true).put("timezone", TimeZone.getDefault().id)
                .put("classes", org.json.JSONArray(listOf("file", "model", "download")))
            "schedule.add" -> {
                val payload = request.getJSONObject("command")
                require(payload.getString("op") == "download") { "only typed downloads supported" }
                val uri = Uri.parse(payload.getString("url"))
                require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null)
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
                arm(context)
                JSONObject().put("uuid", id).put("next_ms", due).put("timezone", zone)
            }
            "schedule.list" -> JSONObject().put("schedules", store.rows("SELECT * FROM schedules ORDER BY next_ms LIMIT 100"))
            "schedule.cancel" -> {
                val changed = store.writableDatabase.update("schedules", ContentValues().apply { put("state", "cancelled") },
                    "uuid=? AND state='pending'", arrayOf(request.getString("uuid")))
                arm(context); JSONObject().put("cancelled", changed == 1)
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
        fun arm(context: Context) {
            BridgeStore(context).use { store ->
                val rows = store.rows("SELECT MIN(next_ms) AS due FROM schedules WHERE state='pending'")
                val jobs = context.getSystemService(JobScheduler::class.java)
                if (rows.getJSONObject(0).isNull("due")) { jobs.cancel(JOB_ID); return }
                val delay = (rows.getJSONObject(0).getLong("due") - System.currentTimeMillis()).coerceAtLeast(0)
                check(jobs.schedule(JobInfo.Builder(JOB_ID, ComponentName(context, DownloadJob::class.java))
                    .setMinimumLatency(delay).setPersisted(true).build()) == JobScheduler.RESULT_SUCCESS)
            }
        }

        fun submitDue(context: Context) {
            BridgeStore(context).use { store ->
                val due = store.rows("SELECT * FROM schedules WHERE state='pending' AND next_ms<=? LIMIT 10",
                    arrayOf(System.currentTimeMillis().toString()))
                for (i in 0 until due.length()) {
                    val row = due.getJSONObject(i); val id = row.getString("uuid")
                    // A crash after enqueue but before receipt is ambiguous: never silently re-enqueue.
                    val claimed = store.writableDatabase.update("schedules", ContentValues().apply { put("state", "submitting") },
                        "uuid=? AND state='pending'", arrayOf(id))
                    if (claimed != 1) continue
                    try {
                        val payload = JSONObject(row.getString("payload"))
                        val filename = payload.getString("filename")
                        val recurring = row.getString("expression").trim().split(Regex("\\s+")).size == 5
                        val itemId = if (recurring) UUID.randomUUID().toString() else id
                        val destination = java.io.File(context.getExternalFilesDir(null), "downloads/$itemId/$filename")
                        check(destination.parentFile!!.mkdirs() || destination.parentFile!!.isDirectory)
                        val dm = context.getSystemService(DownloadManager::class.java)
                        val downloadId = dm.enqueue(DownloadManager.Request(Uri.parse(payload.getString("url")))
                            .setDestinationUri(Uri.fromFile(destination)).setTitle(filename)
                            .setAllowedOverMetered(payload.optBoolean("allow_metered", false))
                            .setAllowedOverRoaming(false))
                        val item = store.register(JSONObject().put("uuid", itemId).put("filename", destination.absolutePath)
                            .put("class", "download").put("title", filename).put("description", "Scheduled download; query download.status before use"))
                        store.annotate(item, "download", JSONObject().put("download_id", downloadId).put("url", payload.getString("url")))
                        store.writableDatabase.update("schedules", ContentValues().apply {
                            put("state", if (recurring) "pending" else "submitted"); put("download_id", downloadId)
                            if (recurring) put("next_ms", Schedule.next(row.getString("expression"), row.getString("timezone"), System.currentTimeMillis()))
                        }, "uuid=?", arrayOf(id))
                        store.event("download.submitted", JSONObject().put("uuid", item).put("download_id", downloadId))
                    } catch (e: Exception) {
                        store.writableDatabase.update("schedules", ContentValues().apply {
                            put("state", "error"); put("error", e.message ?: e.javaClass.simpleName)
                        }, "uuid=?", arrayOf(id))
                    }
                }
            }
        }
    }
}

class DownloadJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Thread {
            try { BridgeRuntime.submitDue(this) }
            finally { jobFinished(params, false); BridgeRuntime.arm(this) }
        }.start()
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean = true
}
