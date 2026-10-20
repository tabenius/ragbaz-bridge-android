package com.ragbaz.bridge

import android.content.Context
import java.util.UUID

/** Opaque installation identity: persists across updates, never publishes IMEI/serial/Android ID. */
object PhoneIdentity {
    @Synchronized fun get(context: Context): String {
        val prefs = context.getSharedPreferences("phone-identity", Context.MODE_PRIVATE)
        prefs.getString("uuid", null)?.let { return it }
        return UUID.randomUUID().toString().also {
            check(prefs.edit().putString("uuid", it).commit()) { "phone identity persistence failed" }
        }
    }
}
