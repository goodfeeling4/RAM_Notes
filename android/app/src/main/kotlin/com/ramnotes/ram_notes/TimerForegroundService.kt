package com.ramnotes.ram_notes

import android.app.Notification
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.ramnotes.ram_notes.data.RamNotesRepository
import com.ramnotes.ram_notes.data.RunwayTimerState
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Keeps the active focus countdown timer alive in foreground state so OEMs such as HyperOS/MIUI
 * do not kill the process or strip the notification when the wave graph updates.
 * Shares the unified notification (ID 4748) via [TimerNotificationHelper].
 */
class TimerForegroundService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val latestStartId = AtomicInteger(0)
    private var screenReceiverRegistered = false

    private val tickRunnable = Runnable {
        if (active.get()) {
            triggerWorkerTick()
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!active.get()) return
            val action = intent?.action ?: return
            if (action == Intent.ACTION_SCREEN_ON || action == Intent.ACTION_USER_PRESENT) {
                triggerWorkerTick()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        active.set(true)
        instance = this
        promoteToForeground(TimerNotificationHelper.prepareForegroundNotification(applicationContext))
        TimerNotificationHelper.cancelTickAlarm(applicationContext)
        registerScreenWakeReceiver()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId.set(startId)
        val action = intent?.action

        if (action == ACTION_STOP) {
            mainHandler.removeCallbacks(tickRunnable)
            workerExecutor.execute {
                val (timer, nowMs) = resolveTimerState()
                mainHandler.post {
                    if (latestStartId.get() != startId) return@post
                    if (timer.isRunning && !timer.isCompleted(nowMs)) {
                        active.set(true)
                        triggerWorkerTick(expectedStartId = startId)
                    } else {
                        finishStop(startId, timer, nowMs)
                    }
                }
            }
            return START_NOT_STICKY
        }

        active.set(true)
        if (action == ACTION_REBIND) {
            promoteToForeground(TimerNotificationHelper.prepareForegroundNotification(applicationContext))
        }
        TimerNotificationHelper.cancelTickAlarm(applicationContext)
        triggerWorkerTick(expectedStartId = startId)
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val (timer, nowMs) = resolveTimerState()
        if (timer.isRunning && !timer.isCompleted(nowMs)) {
            TimerWidgetProvider.syncTimerAlarm(applicationContext, timer)
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(tickRunnable)
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            screenReceiverRegistered = false
        }
        if (instance === this) {
            instance = null
        }
        if (active.compareAndSet(true, false)) {
            val (timer, nowMs) = resolveTimerState()
            if (timer.hasStarted || SyncForegroundService.isActive()) {
                TimerNotificationHelper.forceRepost(
                    context = applicationContext,
                    timer = timer,
                    nowMs = nowMs,
                    allowTickAlarmFallback = true
                )
            }
        }
        super.onDestroy()
    }

    private fun registerScreenWakeReceiver() {
        if (screenReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(screenReceiver, filter)
        }
        screenReceiverRegistered = true
    }

    private fun promoteToForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                TimerNotificationHelper.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(TimerNotificationHelper.NOTIFICATION_ID, notification)
        }
    }

    private fun resolveTimerState(): Pair<RunwayTimerState, Long> {
        val state = RamNotesRepository.getInstance(applicationContext).loadState()
        val nowMs = System.currentTimeMillis()
        val timer = if (state.timer.isRunning && state.timer.isCompleted(nowMs)) {
            state.timer.pause(nowMs)
        } else {
            state.timer
        }
        return timer to nowMs
    }

    private fun triggerWorkerTick(expectedStartId: Int? = null) {
        mainHandler.removeCallbacks(tickRunnable)
        workerExecutor.execute {
            if (!active.get()) return@execute
            val appCtx = applicationContext
            val repo = RamNotesRepository.getInstance(appCtx)
            val nowMs = System.currentTimeMillis()
            val current = repo.loadState().timer

            if (current.isRunning && current.isCompleted(nowMs)) {
                repo.completeTimerIfExpired()
                return@execute
            }

            if (!current.isRunning) {
                mainHandler.post {
                    val targetStartId = expectedStartId ?: latestStartId.get()
                    if (latestStartId.get() == targetStartId) {
                        val (latestTimer, latestNow) = resolveTimerState()
                        if (!latestTimer.isRunning || latestTimer.isCompleted(latestNow)) {
                            finishStop(targetStartId, latestTimer, latestNow)
                        } else {
                            triggerWorkerTick(targetStartId)
                        }
                    }
                }
                return@execute
            }

            TimerNotificationHelper.syncNotification(
                context = appCtx,
                timer = current,
                nowMs = nowMs,
                allowTickAlarmFallback = false
            )
            TimerWidgetProvider.refreshWidgetsOnTick(appCtx, repo, current, nowMs)

            val delayMs = TimerNotificationHelper.computeNextTickDelayMs(current, nowMs)
            if (delayMs != null && active.get()) {
                scheduleTickAfter(delayMs)
            }
        }
    }

    private fun scheduleTickAfter(delayMs: Long) {
        mainHandler.removeCallbacks(tickRunnable)
        if (active.get()) {
            mainHandler.postDelayed(tickRunnable, delayMs)
        }
    }

    private fun finishStop(startId: Int, timer: RunwayTimerState, nowMs: Long) {
        mainHandler.removeCallbacks(tickRunnable)
        active.set(false)
        if (instance === this) {
            instance = null
        }
        val keepNotification = timer.hasStarted || SyncForegroundService.isActive()
        stopForeground(if (keepNotification) STOP_FOREGROUND_DETACH else STOP_FOREGROUND_REMOVE)
        stopSelfResult(startId)

        if (keepNotification) {
            TimerNotificationHelper.forceRepost(
                context = applicationContext,
                timer = timer,
                nowMs = nowMs,
                allowTickAlarmFallback = false
            )
            if (SyncForegroundService.isActive()) {
                SyncForegroundService.refreshForegroundBinding(applicationContext)
            }
        } else {
            TimerNotificationHelper.cancel(applicationContext)
        }
    }

    companion object {
        private const val TAG = "TimerForegroundService"
        const val ACTION_START = "com.ramnotes.ram_notes.ACTION_TIMER_FGS_START"
        const val ACTION_STOP = "com.ramnotes.ram_notes.ACTION_TIMER_FGS_STOP"
        const val ACTION_REBIND = "com.ramnotes.ram_notes.ACTION_TIMER_FGS_REBIND"
        const val ACTION_RESCHEDULE = "com.ramnotes.ram_notes.ACTION_TIMER_FGS_RESCHEDULE"

        private val active = AtomicBoolean(false)

        @Volatile
        private var instance: TimerForegroundService? = null

        private val workerExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "TimerFgsWorker").apply { isDaemon = true }
        }

        fun isActive(): Boolean = active.get()

        /**
         * Ensures [TimerForegroundService] matches the current [timer] state:
         * - Starts or reschedules it when [timer] is actively counting down.
         * - Stops it (detaching notification if paused/done or sync is active) otherwise.
         *
         * Returns `true` if the foreground service is active or was successfully requested,
         * or `false` if the OS denied background FGS start (caller should keep AlarmManager fallback).
         */
        fun syncWithTimer(context: Context, timer: RunwayTimerState, nowMs: Long): Boolean {
            val shouldRun = timer.isRunning && !timer.isCompleted(nowMs)
            if (shouldRun) {
                if (active.get()) {
                    val running = instance
                    if (running != null) {
                        val delayMs = TimerNotificationHelper.computeNextTickDelayMs(timer, nowMs)
                        if (delayMs != null) {
                            running.scheduleTickAfter(delayMs)
                        }
                    } else {
                        try {
                            context.startService(
                                Intent(context, TimerForegroundService::class.java).setAction(ACTION_RESCHEDULE)
                            )
                        } catch (_: Exception) {
                        }
                    }
                    return true
                }
                return tryStartForeground(context, ACTION_START)
            } else {
                if (active.get()) {
                    stop(context)
                }
                return false
            }
        }

        fun refreshForegroundBinding(context: Context) {
            if (!active.get()) return
            try {
                context.startService(
                    Intent(context, TimerForegroundService::class.java).setAction(ACTION_REBIND)
                )
            } catch (e: Exception) {
                Log.w(TAG, "Unable to rebind foreground notification: ${e.message}")
            }
        }

        fun stop(context: Context) {
            if (!active.get()) return
            try {
                context.startService(
                    Intent(context, TimerForegroundService::class.java).setAction(ACTION_STOP)
                )
            } catch (e: Exception) {
                Log.w(TAG, "Unable to stop TimerForegroundService cleanly: ${e.message}")
            }
        }

        private fun tryStartForeground(context: Context, action: String): Boolean {
            return try {
                val intent = Intent(context, TimerForegroundService::class.java).setAction(action)
                context.startForegroundService(intent)
                true
            } catch (e: Exception) {
                Log.w(TAG, "Background FGS start blocked; using alarm fallback: ${e.message}")
                false
            }
        }
    }
}
