package com.mhtime.tvauto

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArraySet

/** 12-hour display patterns used everywhere in the UI/logs (display only; internal math stays epoch ms). */
const val LOG_TIME_PATTERN = "hh:mm:ss a"                 // e.g. 04:12:33 PM
const val STAMP_PATTERN = "yyyy-MM-dd hh:mm:ss a"         // e.g. 2026-11-29 04:12:33 PM

/**
 * Formats an epoch-millisecond instant for DISPLAY in the device's currently configured time zone.
 * Locale.US keeps the AM/PM markers and digits ASCII on every firmware locale; the zone is read at call
 * time so a timezone change on the TV is picked up immediately.
 */
fun formatLocalTime(pattern: String, epochMs: Long = System.currentTimeMillis()): String =
    SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getDefault() }.format(Date(epochMs))

/** SharedPreferences in device-protected storage: readable at LOCKED_BOOT_COMPLETED too. */
fun Context.dpPrefs(name: String): SharedPreferences {
    val c = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) createDeviceProtectedStorageContext() else this
    return c.getSharedPreferences(name, Context.MODE_PRIVATE)
}

/** In-process status + log shared between TimeSyncService and MainActivity. */
object SyncStatus {
    fun interface Listener { fun onSyncStatusChanged() }

    private const val TAG = "TvTimeSync"
    private const val PREFS = "sync_status"
    private const val MAX_LINES = 80

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val buffer = ArrayDeque<String>()

    @Volatile var state: String = "Idle"; private set
    @Volatile var busy: Boolean = false; private set

    val lines: List<String> get() = synchronized(buffer) { buffer.toList() }

    fun addListener(l: Listener) { listeners.add(l) }
    fun removeListener(l: Listener) { listeners.remove(l) }

    fun log(msg: String) {
        Log.i(TAG, msg)
        synchronized(buffer) {
            buffer.addLast("${formatLocalTime(LOG_TIME_PATTERN)}  $msg")
            while (buffer.size > MAX_LINES) buffer.removeFirst()
        }
        changed()
    }

    fun begin(msg: String) { busy = true; state = msg; log(msg) }
        /** Updates the status line; [alsoLog] = false avoids a log line per retry. */
    fun setState(s: String, alsoLog: Boolean = true) {
        state = s
        if (alsoLog) log(s) else changed()
    }

    fun finish(ctx: Context, ok: Boolean, msg: String) {
        busy = false
        state = if (ok) "OK: $msg" else "FAILED: $msg"
        val whenText = formatLocalTime(STAMP_PATTERN)
        ctx.dpPrefs(PREFS).edit().putString("last", "${if (ok) "Last success" else "Last failure"} ($whenText): $msg").apply()
        log(state)
    }

    fun lastResult(ctx: Context): String =
        ctx.dpPrefs(PREFS).getString("last", "No sync has run yet") ?: ""

    private fun changed() { main.post { listeners.forEach { it.onSyncStatusChanged() } } }
}
