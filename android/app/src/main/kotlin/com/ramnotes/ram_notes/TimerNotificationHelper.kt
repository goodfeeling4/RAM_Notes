package com.ramnotes.ram_notes

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.widget.RemoteViews
import com.ramnotes.ram_notes.data.RunwayTimerState

/**
 * Renders the minimal, digit-free ADHD "Full-Card Background Wash" Android notification.
 * Contains only the draining graphic wash and tactile pill action buttons.
 * Uses a tiny 2.8KB strip bitmap, change-deduplication, and calm proportional ticks
 * so transitions look smooth and lag-free without spamming notifications.
 */
object TimerNotificationHelper {

    private const val CHANNEL_ID = "ram_notes_timer"
    private const val CHANNEL_NAME = "Runway Focus Timer"
    private const val NOTIFICATION_ID = 4748
    private const val WASH_BITMAP_WIDTH = 360
    private const val WASH_BITMAP_HEIGHT = 2
    private const val WASH_LINE_WIDTH_PX = 2.5f

    private const val COLOR_GREEN = 0xFF3CD97A.toInt()
    private const val COLOR_GREEN_WASH = 0x2E3CD97A
    private const val COLOR_AMBER = 0xFFF5B81F.toInt()
    private const val COLOR_AMBER_WASH = 0x2EF5B81F
    private const val COLOR_RED = 0xFFEF4444.toInt()
    private const val COLOR_RED_WASH = 0x2EEF4444

    @Volatile
    private var lastRenderKey: String? = null

    private data class ZoneStyle(
        val id: String,
        val accentColor: Int,
        val washColor: Int
    )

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
        val zone = resolveZone(frac)
        val edgeStep = (frac * WASH_BITMAP_WIDTH).toInt()
        val renderKey = "${zone.id}:$edgeStep:${timer.isRunning}:$isDone"

        val screenOn = (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
            ?.isInteractive ?: true

        if (renderKey != lastRenderKey) {
            lastRenderKey = renderKey
            val notification = buildNotification(context, timer, frac, zone, isDone)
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

    private fun ensureChannel(nm: NotificationManager) {
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Minimal full-card wash countdown controls for the focus timer."
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun resolveZone(frac: Float): ZoneStyle = when {
        frac <= 0.15f -> ZoneStyle("red", COLOR_RED, COLOR_RED_WASH)
        frac <= 0.50f -> ZoneStyle("amber", COLOR_AMBER, COLOR_AMBER_WASH)
        else -> ZoneStyle("green", COLOR_GREEN, COLOR_GREEN_WASH)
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

    private fun renderWashBitmap(frac: Float, zone: ZoneStyle): Bitmap {
        val bmp = Bitmap.createBitmap(WASH_BITMAP_WIDTH, WASH_BITMAP_HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.TRANSPARENT)

        val clamped = frac.coerceIn(0f, 1f)
        if (clamped > 0f) {
            val fillRight = WASH_BITMAP_WIDTH * clamped
            val washPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = zone.washColor
                style = Paint.Style.FILL
            }
            canvas.drawRect(0f, 0f, fillRight, WASH_BITMAP_HEIGHT.toFloat(), washPaint)

            // Subtle bright edge bar matching the active zone color.
            val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = zone.accentColor
                style = Paint.Style.FILL
            }
            val lineLeft = (fillRight - WASH_LINE_WIDTH_PX).coerceAtLeast(0f)
            canvas.drawRect(lineLeft, 0f, fillRight, WASH_BITMAP_HEIGHT.toFloat(), linePaint)
        }
        return bmp
    }

    private fun bindNotificationControls(
        views: RemoteViews,
        context: Context,
        washBitmap: Bitmap,
        playPauseLabel: String,
        playPauseIntent: PendingIntent,
        resetIntent: PendingIntent,
        plus5Intent: PendingIntent,
        openSetterIntent: PendingIntent
    ) {
        views.setImageViewBitmap(R.id.notif_wash_bg, washBitmap)
        views.setTextViewText(R.id.notif_action_play_pause, playPauseLabel)
        views.setOnClickPendingIntent(R.id.notif_action_play_pause, playPauseIntent)
        views.setOnClickPendingIntent(R.id.notif_action_reset, resetIntent)
        views.setOnClickPendingIntent(R.id.notif_action_plus5, plus5Intent)
        views.setOnClickPendingIntent(R.id.notif_action_open_setter, openSetterIntent)
    }

    private fun buildNotification(
        context: Context,
        timer: RunwayTimerState,
        frac: Float,
        zone: ZoneStyle,
        isDone: Boolean
    ): Notification {
        val playPauseLabel = when {
            isDone -> "Restart"
            timer.isRunning -> "Pause"
            else -> "Play"
        }

        val washBitmap = renderWashBitmap(frac, zone)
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
            collapsedViews, context, washBitmap, playPauseLabel,
            playPauseIntent, resetIntent, plus5Intent, openSetterIntent
        )

        // Single fixed-height custom view (no setCustomBigContentView) so SystemUI hides the expand chevron.
        // Intentionally NO setContentIntent: only the dedicated "Set" button opens the popup.
        return Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_dot)
            .setColor(zone.accentColor)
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
        val msPerPixel = (timer.totalSeconds * 1000L) / WASH_BITMAP_WIDTH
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
