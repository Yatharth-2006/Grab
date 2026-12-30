package com.grab

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * Lightweight dataSync foreground service with a bounded PARTIAL_WAKE_LOCK so long
 * downloads survive Samsung One UI background throttling and screen-off events.
 */
class DownloadKeepService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "grab:download_keep")?.apply {
                setReferenceCounted(false)
                // Bounded 30-minute safety timeout prevents permanent battery drain on crash
                acquire(6L * 60L * 60L * 1000L)
            }
        } catch (_: Throwable) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val label = intent?.getStringExtra(EXTRA_LABEL)?.take(64).orEmpty().ifBlank { "Downloading media…" }
        val notif = buildNotification(label)
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Throwable) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Throwable) {}
        wakeLock = null
        super.onDestroy()
    }

    private fun ensureChannel() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(CHANNEL_ID, "Active Downloads", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Keeps long Grab downloads running in the background"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
        } catch (_: Throwable) {}
    }

    private fun buildNotification(text: String): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Grab")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    companion object {
        private const val CHANNEL_ID = "grab_downloads"
        private const val NOTIF_ID = 5201
        private const val EXTRA_LABEL = "label"

        fun start(context: Context, label: String) {
            try {
                val intent = Intent(context, DownloadKeepService::class.java).putExtra(EXTRA_LABEL, label)
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
                else context.startService(intent)
            } catch (_: Throwable) {}
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, DownloadKeepService::class.java))
            } catch (_: Throwable) {}
        }
    }
}
