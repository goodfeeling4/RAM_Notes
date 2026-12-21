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
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import com.ramnotes.ram_notes.data.RunwayTimerState

/**
 * Renders the ADHD wave countdown notification (Concept B):
 * - Wavy area wash + glowing crest (1 wave = 2 min) draining right -> left
 *   with the percentage color spectrum anchored Red (0%) left to Blue (100%) right.
 * - Top-left compact digital remaining time (live Chronometer when running, static when stopped).
 * - Top-right compact timer state badge (Running / Stopped / Done) in distinct colors.
 */
object TimerNotificationHelper {

    private const val CHANNEL_ID = "ram_notes_timer"
    private const val CHANNEL_NAME = "Runway Focus Timer"
    private const val NOTIFICATION_ID = 4748
    private const val WAVE_BITMAP_WIDTH = 720
    private const val WAVE_BITMAP_HEIGHT = 128
    private const val WAVE_TICK_STEPS = 240
    private const val MIN_TICK_INTERVAL_MS = 5_000L
    private const val MAX_TICK_INTERVAL_MS = 15_000L

    // Distinct micro-badge colors (high contrast inside the translucent dark badge pill)
    private const val COLOR_REMAINING_TIME = 0xFF7DD3FC.toInt() // Sky cyan
    private const val COLOR_STATE_RUNNING = 0xFF4ADE80.toInt()  // Emerald green
    private const val COLOR_STATE_STOPPED = 0xFFFB923C.toInt()  // Warm orange
    private const val COLOR_STATE_DONE = 0xFFF87171.toInt()     // Coral red
    private const val COLOR_BTN_PAUSE_DARK = 0xFFF87171.toInt() // Red
    private const val COLOR_BTN_PAUSE_LIGHT = 0xFFDC2626.toInt()
    private const val COLOR_BTN_PLAY_DARK = 0xFF60A5FA.toInt()  // Blue
    private const val COLOR_BTN_PLAY_LIGHT = 0xFF2563EB.toInt()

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
        val edgeStep = (frac * WAVE_TICK_STEPS).toInt()
        val staticSecKey = if (timer.isRunning && !isDone) -1 else timer.effectiveRemainingSeconds(nowMs)
        val renderKey = "$zoneId:${timer.durationMinutes}:$edgeStep:${timer.isRunning}:$isDone:$isDark:$staticSecKey"

        if (renderKey != lastRenderKey) {
            lastRenderKey = renderKey
            val notification = buildNotification(
                context = context,
                timer = timer,
                nowMs = nowMs,
                frac = frac,
                isDone = isDone,
                isDark = isDark
            )
            nm.notify(NOTIFICATION_ID, notification)
        }

        if (timer.isRunning && !isDone) {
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

    /**
     * Immediately re-posts the running notification (e.g. if Android 14+ allows swiping it away).
     */
    fun forceRepost(context: Context, timer: RunwayTimerState, nowMs: Long) {
        lastRenderKey = null
        syncNotification(context, timer, nowMs)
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
                description = "Color-coded wave countdown controls with live remaining time and state."
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun computeFraction(timer: RunwayTimerState, nowMs: Long): Float {
        if (timer.totalSeconds <= 0) return 0f
        val remainingMs = computeRemainingMs(timer, nowMs)
        return (remainingMs.toFloat() / (timer.totalSeconds * 1000f)).coerceIn(0f, 1f)
    }

    private fun computeRemainingMs(timer: RunwayTimerState, nowMs: Long): Long =
        if (timer.isRunning && timer.endsAtMs != null) {
            (timer.endsAtMs - nowMs).coerceAtLeast(0L)
        } else {
            timer.effectiveRemainingSeconds(nowMs) * 1000L
        }

    private fun bindTopBadges(
        views: RemoteViews,
        timer: RunwayTimerState,
        nowMs: Long,
        isDone: Boolean
    ) {
        // Top-left: digital remaining time (distinct cyan color)
        views.setTextColor(R.id.notif_remaining_chronometer, COLOR_REMAINING_TIME)
        views.setTextColor(R.id.notif_remaining_static, COLOR_REMAINING_TIME)
        if (timer.isRunning && !isDone) {
            val remainingMs = computeRemainingMs(timer, nowMs)
            val baseElapsed = SystemClock.elapsedRealtime() + remainingMs
            views.setViewVisibility(R.id.notif_remaining_chronometer, View.VISIBLE)
            views.setViewVisibility(R.id.notif_remaining_static, View.GONE)
            views.setChronometerCountDown(R.id.notif_remaining_chronometer, true)
            views.setChronometer(R.id.notif_remaining_chronometer, baseElapsed, null, true)
        } else {
            views.setViewVisibility(R.id.notif_remaining_chronometer, View.GONE)
            views.setViewVisibility(R.id.notif_remaining_static, View.VISIBLE)
            views.setChronometer(R.id.notif_remaining_chronometer, SystemClock.elapsedRealtime(), null, false)
            views.setTextViewText(
                R.id.notif_remaining_static,
                if (isDone) "00:00" else timer.formattedRemaining(nowMs)
            )
        }

        // Top-right: timer state badge (distinct colors for Running / Stopped / Done)
        val (stateText, stateColor) = when {
            isDone -> "● Done" to COLOR_STATE_DONE
            timer.isRunning -> "● Running" to COLOR_STATE_RUNNING
            else -> "● Stopped" to COLOR_STATE_STOPPED
        }
        views.setTextViewText(R.id.notif_state_badge, stateText)
        views.setTextColor(R.id.notif_state_badge, stateColor)
    }

    private fun bindNotificationControls(
        views: RemoteViews,
        washBitmap: Bitmap,
        playPauseLabel: String,
        playPauseBgRes: Int,
        playPauseTextColor: Int,
        playPauseIntent: PendingIntent,
        resetIntent: PendingIntent,
        plus5Intent: PendingIntent,
        openSetterIntent: PendingIntent
    ) {
        views.setImageViewBitmap(R.id.notif_wash_bg, washBitmap)
        views.setTextViewText(R.id.notif_action_play_pause, playPauseLabel)
        views.setInt(R.id.notif_action_play_pause, "setBackgroundResource", playPauseBgRes)
        views.setTextColor(R.id.notif_action_play_pause, playPauseTextColor)
        views.setOnClickPendingIntent(R.id.notif_action_play_pause, playPauseIntent)
        views.setOnClickPendingIntent(R.id.notif_action_reset, resetIntent)
        views.setOnClickPendingIntent(R.id.notif_action_plus5, plus5Intent)
        views.setOnClickPendingIntent(R.id.notif_action_open_setter, openSetterIntent)
    }

    private fun buildNotification(
        context: Context,
        timer: RunwayTimerState,
        nowMs: Long,
        frac: Float,
        isDone: Boolean,
        isDark: Boolean
    ): Notification {
        val showPause = timer.isRunning && !isDone
        val playPauseLabel = when {
            isDone -> "Restart"
            timer.isRunning -> "Pause"
            else -> "Play"
        }

        val effectiveFrac = if (isDone) 0f else frac
        val accentColor = TimerColorWave.colorForRemainingFraction(effectiveFrac)
        val playPauseBgRes = if (showPause) R.drawable.notif_btn_pause else R.drawable.notif_btn_play
        val playPauseTextColor = if (showPause) {
            if (isDark) COLOR_BTN_PAUSE_DARK else COLOR_BTN_PAUSE_LIGHT
        } else {
            if (isDark) COLOR_BTN_PLAY_DARK else COLOR_BTN_PLAY_LIGHT
        }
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
        bindTopBadges(collapsedViews, timer, nowMs, isDone)
        bindNotificationControls(
            views = collapsedViews,
            washBitmap = waveBitmap,
            playPauseLabel = playPauseLabel,
            playPauseBgRes = playPauseBgRes,
            playPauseTextColor = playPauseTextColor,
            playPauseIntent = playPauseIntent,
            resetIntent = resetIntent,
            plus5Intent = plus5Intent,
            openSetterIntent = openSetterIntent
        )

        // Single fixed-height custom view (no setCustomBigContentView) so SystemUI hides the expand chevron.
        // Intentionally NO setContentIntent: only the dedicated "Set" button opens the popup.
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_dot)
            .setColor(accentColor)
            .setCustomContentView(collapsedViews)
            .setOngoing(showPause)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)

        if (showPause) {
            // Re-post instantly if swiped away on Android 14+ while the timer is running.
            builder.setDeleteIntent(
                timerBroadcastPendingIntent(context, 306, TimerWidgetProvider.ACTION_TIMER_REPOST)
            )
        }

        val notification = builder.build()
        if (showPause) {
            notification.flags = notification.flags or
                Notification.FLAG_NO_CLEAR or
                Notification.FLAG_ONGOING_EVENT
        }
        return notification
    }

    private fun scheduleNextTick(context: Context, timer: RunwayTimerState, nowMs: Long) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val endsAtMs = timer.endsAtMs ?: return
        val remainingMs = (endsAtMs - nowMs).coerceAtLeast(0L)
        if (remainingMs <= 0L) return

        // Schedule a non-wakeup ELAPSED_REALTIME alarm: it will not wake a sleeping screen,
        // fires cleanly on CPU/screen wake if overdue, and avoids Android 12+ inexact batching delays.
        val msPerStep = (timer.totalSeconds * 1000L) / WAVE_TICK_STEPS
        val intervalMs = msPerStep.coerceIn(MIN_TICK_INTERVAL_MS, MAX_TICK_INTERVAL_MS)
        val delayMs = minOf(intervalMs, remainingMs)
        val triggerAtElapsed = SystemClock.elapsedRealtime() + delayMs
        val pending = timerBroadcastPendingIntent(context, 305, TimerWidgetProvider.ACTION_TIMER_TICK)

        val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarmManager.canScheduleExactAlarms()
        } else {
            true
        }
        if (canExact) {
            alarmManager.setExact(AlarmManager.ELAPSED_REALTIME, triggerAtElapsed, pending)
        } else {
            alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME, triggerAtElapsed, pending)
        }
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
