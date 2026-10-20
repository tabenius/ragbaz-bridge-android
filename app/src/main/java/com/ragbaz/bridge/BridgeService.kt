package com.ragbaz.bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.IBinder
import org.json.JSONObject

/** User-visible owner of the authenticated loopback bridge and validated-network events. */
class BridgeService : Service() {
    private var server: DebugServer? = null
    private var mcp: McpServer? = null
    private var up: Boolean? = null
    @Volatile private var observing = true
    private val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { observe() }
        override fun onLost(network: Network) { observe() }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { observe() }
    }
    private fun observe() {
        if (!observing) return
        try { executor.execute {
            val cm = getSystemService(ConnectivityManager::class.java)
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            val online = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            if (up != online) {
                up = online
                BridgeStore(this).use { store ->
                    val event = store.event(if (online) "network.up" else "network.down",
                        JSONObject().put("validated", online).put("initial", initial.also { initial = false }))
                    server?.publish("event", event)
                }
                if (online) BridgeStore(this).use { store ->
                    val services = store.rows("SELECT uuid FROM services WHERE type='falcon' LIMIT 10")
                    for (i in 0 until services.length()) {
                        val id = services.getJSONObject(i).getString("uuid")
                        val result = try { BridgeRuntime(this).call(JSONObject().put("op", "falcon.sync").put("uuid", id)) }
                            catch (_: Exception) { JSONObject().put("ok", false) }
                        store.event("falcon.catalog_sync", JSONObject().put("service_uuid", id)
                            .put("phone_id", PhoneIdentity.get(this)).put("ok", result.optBoolean("ok")))
                    }
                }
            }
        } } catch (_: java.util.concurrent.RejectedExecutionException) { /* service stopped */ }
    }
    private var initial = true

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        if (android.os.Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(
            NotificationChannel("bridge", "Bridge runtime", NotificationManager.IMPORTANCE_LOW))
        val builder = if (android.os.Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "bridge") else Notification.Builder(this)
        startForeground(7400, builder.setContentTitle("Ragbaz Bridge running")
            .setContentText("Authenticated local control and network events")
            .setSmallIcon(android.R.drawable.ic_dialog_info).build())
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            try {
                server = DebugServer(java.io.File(filesDir, "indra-debug.key"), handler = { request ->
                    BridgeRuntime(this).call(request)
                }).also { it.start() }
            } catch (e: java.io.IOException) { android.util.Log.e("RagbazBridge", "Listener unavailable", e) }
        }
        val cm = getSystemService(ConnectivityManager::class.java)
        try { mcp = McpServer(this).also { it.start() } }
        catch (_: Exception) { android.util.Log.e("RagbazBridge", "MCP listener unavailable") }
        if (android.os.Build.VERSION.SDK_INT >= 24) cm.registerDefaultNetworkCallback(callback)
        else cm.registerNetworkCallback(android.net.NetworkRequest.Builder().build(), callback)
        observe()
        BridgeRuntime.arm(this)
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        observing = false
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(callback)
        executor.shutdown()
        server?.close()
        mcp?.close()
        super.onDestroy()
    }
    companion object {
        fun start(context: Context) {
            val intent = Intent(context, BridgeService::class.java)
            if (android.os.Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            BridgeRuntime.arm(context)
            // Android 15+ forbids boot-starting dataSync foreground services.
            if (android.os.Build.VERSION.SDK_INT < 35) BridgeService.start(context)
        }
    }
}

/** Shell-only entry point. Ordinary apps cannot acquire android.permission.DUMP. */
class RuntimeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        Thread {
            try {
                val privateId = intent.getStringExtra("request_file")
                val raw = if (privateId != null) {
                    require(java.util.UUID.fromString(privateId).toString() == privateId)
                    val source = java.io.File(context.filesDir, "requests/$privateId.json")
                    try {
                        require(source.length() in 1..32768)
                        source.readText()
                    } finally { check(source.delete() || !source.exists()) { "private request cleanup failed" } }
                } else intent.getStringExtra("request") ?: "{}"
                require(raw.length <= 32768)
                val request = JSONObject(raw)
                val requestId = request.getString("request_id")
                require(java.util.UUID.fromString(requestId).toString() == requestId)
                if (privateId != null) require(requestId == privateId)
                val result = try { BridgeRuntime(context).call(request, privateProvisioning = privateId != null) }
                    catch (e: Exception) { JSONObject().put("ok", false).put("error", e.message) }
                result.put("request_id", request.optString("request_id"))
                val receipts = java.io.File(context.filesDir, "receipts").apply { mkdirs() }
                // Separate receipts prevent concurrent shell clients consuming each other's result.
                receipts.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 86400000 }
                    ?.forEach { it.delete() }
                val file = java.io.File(receipts, "$requestId.json")
                val atomic = android.util.AtomicFile(file)
                val output = atomic.startWrite()
                try { output.write(result.toString().toByteArray()); atomic.finishWrite(output) }
                catch (e: Exception) { atomic.failWrite(output); throw e }
            } catch (e: Exception) {
                // Parse errors can contain source JSON. Never log the exception/body.
                android.util.Log.w("RagbazBridge", "Rejected malformed runtime request")
            } finally { pending.finish() }
        }.start()
    }
}
