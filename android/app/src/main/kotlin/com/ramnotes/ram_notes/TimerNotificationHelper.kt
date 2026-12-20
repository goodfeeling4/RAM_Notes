package com.ramnotes.ram_notes

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.widget.RemoteViews
import com.ramnotes.ram_notes.data.RunwayTimerState

/**
 * Renders the minimal, digit-free ADHD wave countdown notification (Concept B):
 * a wavy area wash + glowing crest draining right -> left with the color spectrum
 * anchored Red (0m) on the left to the active duration color on the right.
 */
object TimerNotificationHelper {

    private const val CHANNEL_ID = "ram_notes_timer"
    private const val CHANNEL_NAME = "Runway Focus Timer"
    private const val NOTIFICATION_ID = 4748
    private const val WAVE_BITMAP_WIDTH = 720
    private const val WAVE_BITMAP_HEIGHT = 128

    @Volatile
    private var lastRenderKey: String? = null

    fun syncNotification(context: Context, timer: RunwayTimerState, nowMs: Long) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (!timer.hasStarted) {
            lastRenderKey = null
            nm.cancel(NOTIFICATION_ID)
            cancelTickAlarm(context)
            return
        }

        ensureChannel(nm)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !nm.areNotificationsEnabled()) {
            cancelTickAlarm(context)
            return
        }

        val frac = computeFraction(timer, nowMs)
        val isDone = frac <= 0.002f || timer.isCompleted(nowMs)
        val isDark = isNightMode(context)
        val zoneId = TimerColorWave.zoneIdForFraction(if (isDone) 0f else frac)
        val edgeStep = (frac * WAVE_BITMAP_WIDTH).toInt()
        val renderKey = "$zoneId:${timer.durationMinutes}:$edgeStep:${timer.isRunning}:$isDone:$isDark"

        val screenOn = (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
            ?.isInteractive ?: true

        if (renderKey != lastRenderKey) {
            lastRenderKey = renderKey
            val notification = buildNotification(
                context = context,
                timer = timer,
                frac = frac,
                isDone = isDone,
                isDark = isDark
            )
            nm.notify(NOTIFICATION_ID, notification)
        }

        if (timer.isRunning && !isDone && screenOn) {
            scheduleNextTick(context, timer, nowMs)
        } else {
            cancelTickAlarm(context)
        }
    }

    fun cancel(context: Context) {
        lastRenderKey = null
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.cancel(NOTIFICATION_ID)
        cancelTickAlarm(context)
    }

    private fun isNightMode(context: Context): Boolean {
        val mode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mode != Configuration.UI_MODE_NIGHT_NO
    }

    private fun ensureChannel(nm: NotificationManager) {
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Minimal color-coded wave countdown controls for the focus timer."
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun computeFraction(timer: RunwayTimerState, nowMs: Long): Float {
        if (timer.totalSeconds <= 0) return 0f
        val remainingMs = if (timer.isRunning && timer.endsAtMs != null) {
            (timer.endsAtMs - nowMs).coerceAtLeast(0L)
        } else {
            timer.effectiveRemainingSeconds(nowMs) * 1000L
        }
        return (remainingMs.toFloat() / (timer.totalSeconds * 1000f)).coerceIn(0f, 1f)
    }

    private fun bindNotificationControls(
        views: RemoteViews,
        washBitmap: Bitmap,
        playPauseLabel: String,
        playPauseTextColor: Int,
        playPauseIntent: PendingIntent,
        resetIntent: PendingIntent,
        plus5Intent: PendingIntent,
        openSetterIntent: PendingIntent
    ) {
        views.setImageViewBitmap(R.id.notif_wash_bg, washBitmap)
        views.setTextViewText(R.id.notif_action_play_pause, playPauseLabel)
        views.setTextColor(R.id.notif_action_play_pause, playPauseTextColor)
        views.setOnClickPendingIntent(R.id.notif_action_play_pause, playPauseIntent)
        views.setOnClickPendingIntent(R.id.notif_action_reset, resetIntent)
        views.setOnClickPendingIntent(R.id.notif_action_plus5, plus5Intent)
        views.setOnClickPendingIntent(R.id.notif_action_open_setter, openSetterIntent)
    }

    private fun buildNotification(
        context: Context,
        timer: RunwayTimerState,
        frac: Float,
        isDone: Boolean,
        isDark: Boolean
    ): Notification {
        val playPauseLabel = when {
            isDone -> "Restart"
            timer.isRunning -> "Pause"
            else -> "Play"
        }

        val effectiveFrac = if (isDone) 0f else frac
        val accentColor = TimerColorWave.colorForRemainingFraction(effectiveFrac)
        val playPauseTextColor = TimerColorWave.readableTextColor(accentColor, isDark)
        val waveBitmap = TimerColorWave.renderNotificationWaveWashBitmap(
            width = WAVE_BITMAP_WIDTH,
            height = WAVE_BITMAP_HEIGHT,
            remainingFraction = effectiveFrac,
            totalMinutes = timer.durationMinutes.coerceAtLeast(1).toFloat(),
            isDark = isDark
        )

        val playPauseIntent = timerBroadcastPendingIntent(context, 301, TimerWidgetProvider.ACTION_TIMER_PLAY_PAUSE)
        val resetIntent = timerBroadcastPendingIntent(context, 302, TimerWidgetProvider.ACTION_TIMER_RESET)
        val plus5Intent = timerBroadcastPendingIntent(context, 303, TimerWidgetProvider.ACTION_TIMER_EXTEND_5M)
        val openSetterIntent = PendingIntent.getActivity(
            context,
            304,
            Intent(context, TimerSetterActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val collapsedViews = RemoteViews(context.packageName, R.layout.notification_timer_wash_collapsed)
        bindNotificationControls(
            views = collapsedViews,
            washBitmap = waveBitmap,
            playPauseLabel = playPauseLabel,
            playPauseTextColor = playPauseTextColor,
            playPauseIntent = playPauseIntent,
            resetIntent = resetIntent,
            plus5Intent = plus5Intent,
            openSetterIntent = openSetterIntent
        )

        // Single fixed-height custom view (no setCustomBigContentView) so SystemUI hides the expand chevron.
        // Intentionally NO setContentIntent: only the dedicated "Set" button opens the popup.
        return Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_dot)
            .setColor(accentColor)
            .setCustomContentView(collapsedViews)
            .setOngoing(timer.isRunning && !isDone)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .build()
    }

    private fun scheduleNextTick(context: Context, timer: RunwayTimerState, nowMs: Long) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val endsAtMs = timer.endsAtMs ?: return
        val remainingMs = (endsAtMs - nowMs).coerceAtLeast(0L)
        if (remainingMs <= 0L) return

        // Aim for ~1px movement per update, clamped to 1s–2.5s so motion is smooth and lag-free.
        val msPerPixel = (timer.totalSeconds * 1000L) / WAVE_BITMAP_WIDTH
        val intervalMs = msPerPixel.coerceIn(1_000L, 2_500L)
        val delayMs = minOf(intervalMs, remainingMs)
        val triggerAtElapsed = SystemClock.elapsedRealtime() + delayMs

        alarmManager.set(
            AlarmManager.ELAPSED_REALTIME,
            triggerAtElapsed,
            timerBroadcastPendingIntent(context, 305, TimerWidgetProvider.ACTION_TIMER_TICK)
        )
    }

    private fun cancelTickAlarm(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        alarmManager.cancel(timerBroadcastPendingIntent(context, 305, TimerWidgetProvider.ACTION_TIMER_TICK))
    }

    private fun timerBroadcastPendingIntent(
        context: Context,
        requestCode: Int,
        actionName: String
    ): PendingIntent {
        val intent = Intent(context, TimerWidgetProvider::class.java).apply {
            action = actionName
            component = ComponentName(context, TimerWidgetProvider::class.java)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
