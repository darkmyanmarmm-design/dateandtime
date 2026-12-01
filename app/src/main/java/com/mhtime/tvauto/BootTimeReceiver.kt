// BootTimeReceiver.kt
package com.mhtime.tvauto

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlin.concurrent.thread

/**
 * Starts a clock sync after boot (LOCKED_BOOT_COMPLETED and BOOT_COMPLETED).
 *
 * It does NOT wait for Wi-Fi/Ethernet: the service is started right away and its first fetch runs at once.
 * If the network is not up yet, the service keeps retrying every 5-10 s (see TimeSyncService.performSync).
 * The second boot broadcast is ignored by the service while the first sync is still running.
 */
class BootTimeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in ACTIONS) return
        SyncStatus.log("Boot broadcast received: $action")

        try {
            TimeSyncService.start(context, reason = action, force = false, attempts = BOOT_ATTEMPTS)
        } catch (e: Exception) {
            // e.g. ForegroundServiceStartNotAllowedException on a strict firmware: one quick inline try.
            // (goAsync() only allows a few seconds, so this path makes a single attempt, no retry loop.)
            SyncStatus.log("Foreground service start refused (${e.javaClass.simpleName}); running inline")
            val pending = goAsync()
            val app = context.applicationContext
            thread(name = "tv-time-sync-inline") {
                try {
                    TimeSyncService.performSync(app, action, false, 1)
                } finally {
                    pending.finish()
                }
            }
        }
    }

    private companion object {
        /** Up to 30 tries: 6 x 5 s + 24 x 10 s of waiting, additionally capped at 4 minutes in the service. */
        const val BOOT_ATTEMPTS = 30
        val ACTIONS = setOf(
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
        )
    }
}
