package com.ramnotes.ram_notes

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
import com.ramnotes.ram_notes.data.LanSyncManager
import com.ramnotes.ram_notes.data.RamNotesRepository

/**
 * Keeps ServerSocket(47474) passively listening in the kernel at ~0% idle CPU
 * so Linux --daemon pushes merge immediately even when MainActivity is closed.
 */
class SyncForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            LanSyncManager.stopServer()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val repo = RamNotesRepository.getInstance(applicationContext)
        LanSyncManager.startServer(
            repo = repo,
            onMerged = {
                RamNotesWidgetProvider.updateTaskListWidgets(applicationContext)
                TimerWidgetProvider.updateTimerWidgets(applicationContext)
            },
            onError = { }
        )
        return START_STICKY
    }

    override fun onDestroy() {
        LanSyncManager.stopServer()
        super.onDestroy()
    }

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Hotspot Sync Listener",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val ip = LanSyncManager.detectLocalIpAddress()
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("RAM-Notes Sync Ready")
            .setContentText("Listening on $ip:${LanSyncManager.DEFAULT_SYNC_PORT}")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "ram_notes_sync"
        private const val NOTIFICATION_ID = 4747
        const val ACTION_START = "com.ramnotes.ram_notes.ACTION_SYNC_START"
        const val ACTION_STOP = "com.ramnotes.ram_notes.ACTION_SYNC_STOP"

        fun start(context: Context) {
            val intent = Intent(context, SyncForegroundService::class.java).setAction(ACTION_START)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, SyncForegroundService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
