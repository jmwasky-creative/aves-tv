package com.avestv.tv

import android.content.Context
import android.os.Build
import java.util.UUID

class TvPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("avestv_prefs", Context.MODE_PRIVATE)

    @Volatile
    private var cachedDeviceId: String? = null

    @Volatile
    private var cachedDeviceName: String? = null

    @Volatile
    private var cachedAutoStart: Boolean? = null

    @Volatile
    private var cachedKeepAliveWakeLock: Boolean? = null

    val deviceId: String
        get() {
            cachedDeviceId?.let { return it }
            val existing = prefs.getString(KEY_DEVICE_ID, null)
            if (!existing.isNullOrBlank()) {
                cachedDeviceId = existing
                return existing
            }
            val created = UUID.randomUUID().toString()
            cachedDeviceId = created
            prefs.edit().putString(KEY_DEVICE_ID, created).apply()
            return created
        }

    var deviceName: String
        get() {
            cachedDeviceName?.let { return it }
            val saved = prefs.getString(KEY_DEVICE_NAME, null)
            val resolved = if (!saved.isNullOrBlank()) {
                saved
            } else {
                val model = Build.MODEL?.trim().orEmpty()
                if (model.isNotEmpty()) "客厅电视 ($model)" else "客厅电视"
            }
            cachedDeviceName = resolved
            return resolved
        }
        set(value) {
            val clean = value.trim().take(40).ifEmpty { "客厅电视" }
            cachedDeviceName = clean
            prefs.edit().putString(KEY_DEVICE_NAME, clean).apply()
        }

    var autoStartEnabled: Boolean
        get() {
            cachedAutoStart?.let { return it }
            val value = prefs.getBoolean(KEY_AUTO_START, true)
            cachedAutoStart = value
            return value
        }
        set(value) {
            cachedAutoStart = value
            prefs.edit().putBoolean(KEY_AUTO_START, value).apply()
        }

    var keepAliveWakeLockEnabled: Boolean
        get() {
            cachedKeepAliveWakeLock?.let { return it }
            val value = prefs.getBoolean(KEY_KEEP_ALIVE_WAKELOCK, true)
            cachedKeepAliveWakeLock = value
            return value
        }
        set(value) {
            cachedKeepAliveWakeLock = value
            prefs.edit().putBoolean(KEY_KEEP_ALIVE_WAKELOCK, value).apply()
        }

    companion object {
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_AUTO_START = "auto_start"
        private const val KEY_KEEP_ALIVE_WAKELOCK = "keep_alive_wakelock"
    }
}
