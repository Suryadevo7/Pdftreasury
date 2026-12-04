package com.pdftreasury.scanpress

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Keeps ScanPress alive while a long job runs (a 1000-page book, a 500 MB PDF):
 * the screen can turn off or the user can switch apps, and the work goes on,
 * with its progress in a notification. Started and stopped by [ToolActivity.run].
 */
class WorkService : Service() {
    companion object {
        private const val CHANNEL = "work"
        private const val ID = 7
        private var jobs = 0
        private var lastUpdate = 0L
        @Volatile private var running = false

        fun start(ctx: Context, title: String) {
            synchronized(this) { jobs++ }
            runCatching {
                ContextCompat.startForegroundService(ctx, Intent(ctx, WorkService::class.java).putExtra("title", title))
            }
        }

        fun progress(ctx: Context, title: String, text: String, fraction: Double) {
            val now = System.currentTimeMillis()
            if (!running || now - lastUpdate < 700) return
            lastUpdate = now
            runCatching { ctx.getSystemService(NotificationManager::class.java).notify(ID, build(ctx, title, text, fraction)) }
        }

        fun stop(ctx: Context) {
            val last = synchronized(this) { jobs = maxOf(0, jobs - 1); jobs == 0 }
            if (last) runCatching { ctx.stopService(Intent(ctx, WorkService::class.java)) }
        }

        private fun build(ctx: Context, title: String, text: String, fraction: Double?): Notification {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null)
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "Work in progress", NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            return NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title).setContentText(text).setOnlyAlertOnce(true).setOngoing(true)
                .setContentIntent(open)
                .apply { if (fraction == null) setProgress(0, 0, true) else setProgress(1000, (fraction * 1000).toInt(), false) }
                .build()
        }
    }

    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val title = intent?.getStringExtra("title") ?: "ScanPress is working"
        val n = build(this, title, "Starting…", null)
        runCatching {
            ServiceCompat.startForeground(this, ID, n,
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
            running = true
        }.onFailure { stopSelf() }
        if (wake == null) wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ScanPress:work").apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        wake?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) { stopSelf() }      // Android 15 daily limit for data-sync work
}
