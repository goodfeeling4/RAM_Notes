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
import android.os.SystemClock
import android.widget.RemoteViews
import com.ramnotes.ram_notes.data.RunwayTimerState

/**
 * Renders the digit-free ADHD "Full-Card Background Wash" Android notification (Design #4).
 */
object TimerNotificationHelper {

    private const val CHANNEL_ID = "ram_notes_timer"
    private const val CHANNEL_NAME = "Runway Focus Timer"
    private const val NOTIFICATION_ID = 4748
    private const val WASH_BITMAP_WIDTH = 500
    private const val WASH_BITMAP_HEIGHT = 16
    private const val WASH_LINE_WIDTH_PX = 3f

    private const val COLOR_GREEN = 0xFF3CD97A.toInt()
    private const val COLOR_GREEN_WASH = 0x2E3CD97A
    private const val COLOR_AMBER = 0xFFF5B81F.toInt()
    private const val COLOR_AMBER_WASH = 0x2EF5B81F
    private const val COLOR_RED = 0xFFEF4444.toInt()
    private const val COLOR_RED_WASH = 0x2EEF4444

    private data class ZoneStyle(
        val accentColor: Int,
        val washColor: Int,
        val badgeBgRes: Int,
        val runningLabel: String,
        val subtitle: String
    )

    fun syncNotification(context: Context, timer: RunwayTimerState, nowMs: Long) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (!timer.hasStarted) {
            nm.cancel(NOTIFICATION_ID)
            cancelTickAlarm(context)
            return
        }

        ensureChannel(nm)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !nm.areNotificationsEnabled()) {
            cancelTickAlarm(context)
            return
        }

        val notification = buildNotification(context, timer, nowMs)
        nm.notify(NOTIFICATION_ID, notification)

        if (timer.isRunning && !timer.isCompleted(nowMs)) {
            scheduleNextTick(context, timer, nowMs)
        } else {
            cancelTickAlarm(context)
        }
    }

    fun cancel(context: Context) {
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
                description = "Full-card background wash countdown indicator for the focus timer."
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun resolveZone(frac: Float): ZoneStyle = when {
        frac <= 0.15f -> ZoneStyle(
            accentColor = COLOR_RED,
            washColor = COLOR_RED_WASH,
            badgeBgRes = R.drawable.notif_badge_red,
            runningLabel = "Low",
            subtitle = "Final stretch remaining"
        )
        frac <= 0.50f -> ZoneStyle(
            accentColor = COLOR_AMBER,
            washColor = COLOR_AMBER_WASH,
            badgeBgRes = R.drawable.notif_badge_amber,
            runningLabel = "Half",
            subtitle = "Entire notification card drains left-to-right"
        )
        else -> ZoneStyle(
            accentColor = COLOR_GREEN,
            washColor = COLOR_GREEN_WASH,
            badgeBgRes = R.drawable.notif_badge_green,
            runningLabel = "Running",
            subtitle = "Entire notification card drains left-to-right"
        )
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
            val washPaint = Paint().apply {
                color = zone.washColor
                style = Paint.Style.FILL
            }
            canvas.drawRect(0f, 0f, fillRight, WASH_BITMAP_HEIGHT.toFloat(), washPaint)

            val linePaint = Paint().apply {
                color = zone.accentColor
                style = Paint.Style.FILL
            }
            val lineLeft = (fillRight - WASH_LINE_WIDTH_PX).coerceAtLeast(0f)
            canvas.drawRect(lineLeft, 0f, fillRight, WASH_BITMAP_HEIGHT.toFloat(), linePaint)
        }
        return bmp
    }

    private fun buildNotification(
        context: Context,
        timer: RunwayTimerState,
        nowMs: Long
    ): Notification {
        val frac = computeFraction(timer, nowMs)
        val isDone = frac <= 0.002f || timer.isCompleted(nowMs)
        val zone = resolveZone(frac)
        val badgeText = when {
            isDone -> "Done"
            timer.isRunning -> zone.runningLabel
            else -> "Paused"
        }
        val subtitleText = when {
            isDone -> "Session complete · tap Reset or +5m"
            !timer.isRunning -> "Timer paused · tap Resume to continue"
            else -> zone.subtitle
        }
        val playPauseLabel = when {
            isDone -> "Restart"
            timer.isRunning -> "Pause"
            else -> "Resume"
        }

        val washBitmap = renderWashBitmap(frac, zone)

        val collapsedViews = RemoteViews(context.packageName, R.layout.notification_timer_wash_collapsed).apply {
            setImageViewBitmap(R.id.notif_wash_bg, washBitmap)
            setTextViewText(R.id.notif_timer_title, "RAM-Notes · Runway")
            setTextViewText(R.id.notif_timer_badge, badgeText)
            setTextColor(R.id.notif_timer_badge, zone.accentColor)
            setInt(R.id.notif_timer_badge, "setBackgroundResource", zone.badgeBgRes)
            setTextViewText(R.id.notif_timer_subtitle, subtitleText)
        }

        val expandedViews = RemoteViews(context.packageName, R.layout.notification_timer_wash).apply {
            setImageViewBitmap(R.id.notif_wash_bg, washBitmap)
            setTextViewText(R.id.notif_timer_title, "RAM-Notes · Runway")
            setTextViewText(R.id.notif_timer_badge, badgeText)
            setTextColor(R.id.notif_timer_badge, zone.accentColor)
            setInt(R.id.notif_timer_badge, "setBackgroundResource", zone.badgeBgRes)
            setTextViewText(R.id.notif_timer_subtitle, subtitleText)
            setTextViewText(R.id.notif_action_play_pause, playPauseLabel)
            setOnClickPendingIntent(
                R.id.notif_action_play_pause,
                timerBroadcastPendingIntent(context, 301, TimerWidgetProvider.ACTION_TIMER_PLAY_PAUSE)
            )
            setOnClickPendingIntent(
                R.id.notif_action_reset,
                timerBroadcastPendingIntent(context, 302, TimerWidgetProvider.ACTION_TIMER_RESET)
            )
            setOnClickPendingIntent(
                R.id.notif_action_plus5,
                timerBroadcastPendingIntent(context, 303, TimerWidgetProvider.ACTION_TIMER_EXTEND_5M)
            )
        }

        val openSetterIntent = PendingIntent.getActivity(
            context,
            304,
            Intent(context, TimerSetterActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_play)
            .setContentTitle("RAM-Notes · Runway")
            .setContentText(badgeText)
            .setColor(zone.accentColor)
            .setCustomContentView(collapsedViews)
            .setCustomBigContentView(expandedViews)
            .setContentIntent(openSetterIntent)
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

        // Update ~every 1-4 seconds proportionally to total duration so the wash drains smoothly.
        val intervalMs = (timer.totalSeconds * 10L).coerceIn(1_000L, 4_000L)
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
