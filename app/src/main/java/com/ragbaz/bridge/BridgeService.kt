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
    private val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val state = NetworkState<Network> { online, initial ->
        BridgeStore(this).use { store ->
            val event = store.event(if (online) "network.up" else "network.down",
                JSONObject().put("validated", online).put("initial", initial))
            server?.publish("event", event)
        }
    }

    private fun snapshot() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val network = cm.activeNetwork
        val caps = cm.getNetworkCapabilities(network)
        state.snapshot(network, caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = observe { state.available(network) }
        override fun onLost(network: Network) = observe { state.lost(network) }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = observe {
            state.capabilities(network, caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        }
    }

    private fun observe(update: () -> Unit) {
        try {
            executor.execute {
                // Older releases lack a default callback or guaranteed initial capabilities.
                if (android.os.Build.VERSION.SDK_INT < 26) snapshot() else update()
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { /* service stopped */ }
    }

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
        if (android.os.Build.VERSION.SDK_INT >= 24) cm.registerDefaultNetworkCallback(callback)
        else cm.registerNetworkCallback(android.net.NetworkRequest.Builder().build(), callback)
        executor.execute {
            if (!state.initialized) snapshot()
            BridgeRuntime.restore(this)
        }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(callback)
        executor.shutdown()
        server?.close()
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
            val pending = goAsync()
            Thread {
                try {
                    // Persisted jobs are independent of foreground service start restrictions.
                    BridgeRuntime.restore(context)
                    if (startServiceAtBoot(android.os.Build.VERSION.SDK_INT)) BridgeService.start(context)
                } catch (_: IllegalStateException) {
                    android.util.Log.w("RagbazBridge", "Background service start unavailable")
                } finally { pending.finish() }
            }.start()
        }
    }
}

/** Shell-only entry point. Ordinary apps cannot acquire android.permission.DUMP. */
class RuntimeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        Thread {
            try {
                val raw = intent.getStringExtra("request") ?: "{}"
                require(raw.length <= 32768)
                val request = JSONObject(raw)
                val requestId = request.getString("request_id")
                require(java.util.UUID.fromString(requestId).toString() == requestId)
                val result = try { BridgeRuntime(context).call(request) }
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
                android.util.Log.w("RagbazBridge", "Rejected malformed runtime request")
            } finally { pending.finish() }
        }.start()
    }
}
