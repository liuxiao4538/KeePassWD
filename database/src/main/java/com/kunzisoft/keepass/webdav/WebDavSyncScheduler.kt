package com.kunzisoft.keepass.webdav

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock

/**
 * Periodic background convergence for WebDAV local mirrors (Floccus-style
 * 15-minute schedule). Uses an inexact repeating alarm, which is exempt from
 * Android 12+ exact-alarm restrictions and needs no foreground service.
 */
object WebDavSyncScheduler {

    private const val REQUEST_CODE = 0x5EED
    const val PERIODIC_SYNC_INTERVAL_MS = 15 * 60 * 1000L

    fun schedulePeriodicSync(context: Context) {
        runCatching {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            val pending = PendingIntent.getBroadcast(
                context,
                REQUEST_CODE,
                Intent(context, WebDavSyncReceiver::class.java),
                flags
            )
            alarmManager.setInexactRepeating(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + PERIODIC_SYNC_INTERVAL_MS,
                PERIODIC_SYNC_INTERVAL_MS,
                pending
            )
        }
    }
}

class WebDavSyncReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        runCatching {
            val appContext = context.applicationContext
            WebDavSyncManager.initialize(appContext)
            WebDavSyncManager.requestBackgroundSyncForAll()
        }
    }
}
