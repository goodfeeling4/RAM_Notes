package com.ramnotes.ram_notes

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.ramnotes.ram_notes.data.LanSyncManager
import com.ramnotes.ram_notes.data.RamNotesRepository
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keeps ServerSocket(47474) passively listening in the kernel at ~0% idle CPU
 * so Linux --daemon pushes merge immediately even when MainActivity is closed.
 * Shares the unified timer graphics notification via [TimerNotificationHelper].
 */
class SyncForegroundService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        active.set(true)
        val notification = TimerNotificationHelper.prepareForegroundNotification(
            applicationContext,
            forceShowSyncEndpoint = true
        )
        promoteToForeground(notification)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            LanSyncManager.stopServer()
            val shouldRefresh = active.compareAndSet(true, false)
            stopForegroundAndSelf(shouldKeepNotification())
            if (shouldRefresh) {
                TimerNotificationHelper.onSyncServiceStopped(applicationContext)
            }
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_REBIND) {
            if (active.get()) {
                val notification = TimerNotificationHelper.prepareForegroundNotification(
                    applicationContext,
                    forceShowSyncEndpoint = true
                )
                promoteToForeground(notification)
            }
            return START_STICKY
        }

        active.set(true)
        val repo = RamNotesRepository.getInstance(applicationContext)
        LanSyncManager.startServer(
            repo = repo,
            context = applicationContext,
            onMerged = {
                RamNotesWidgetProvider.updateTaskListWidgets(applicationContext)
                TimerWidgetProvider.updateTimerWidgets(applicationContext)
            },
            onError = {
                mainHandler.post {
                    if (!LanSyncManager.isServerRunning() && active.compareAndSet(true, false)) {
                        stopForegroundAndSelf(shouldKeepNotification())
                        TimerNotificationHelper.onSyncServiceStopped(applicationContext)
                    }
                }
            }
        )
        TimerNotificationHelper.refresh(applicationContext)
        return START_STICKY
    }

    private fun promoteToForeground(notification: android.app.Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                TimerNotificationHelper.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(TimerNotificationHelper.NOTIFICATION_ID, notification)
        }
    }

    private fun shouldKeepNotification(): Boolean =
        TimerForegroundService.isActive() ||
            RamNotesRepository.getInstance(applicationContext).loadState().timer.hasStarted

    private fun stopForegroundAndSelf(keepNotification: Boolean) {
        stopForeground(if (keepNotification) STOP_FOREGROUND_DETACH else STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        LanSyncManager.stopServer()
        if (active.compareAndSet(true, false)) {
            TimerNotificationHelper.onSyncServiceStopped(applicationContext)
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.ramnotes.ram_notes.ACTION_SYNC_START"
        const val ACTION_STOP = "com.ramnotes.ram_notes.ACTION_SYNC_STOP"
        const val ACTION_REBIND = "com.ramnotes.ram_notes.ACTION_SYNC_REBIND"

        private val active = AtomicBoolean(false)

        fun isActive(): Boolean = active.get() || LanSyncManager.isServerRunning()

        fun start(context: Context) {
            val intent = Intent(context, SyncForegroundService::class.java).setAction(ACTION_START)
            context.startForegroundService(intent)
        }

        fun refreshForegroundBinding(context: Context) {
            if (!active.get()) return
            val intent = Intent(context, SyncForegroundService::class.java).setAction(ACTION_REBIND)
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, SyncForegroundService::class.java).setAction(ACTION_STOP)
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }
    }
}
