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
import com.ramnotes.ram_notes.data.LanSyncManager
import com.ramnotes.ram_notes.data.RamNotesRepository
import com.ramnotes.ram_notes.data.RunwayTimerState

/**
 * Renders the unified ADHD wave countdown & foreground sync notification (Concept B):
 * - Wavy area wash + glowing crest (1 wave = 2 min) draining right -> left
 *   with the percentage color spectrum anchored Red (0%) left to Blue (100%) right.
 * - Top-left compact digital remaining time (live Chronometer when running, static when stopped),
 *   with compact `· Listening on ip:port` next to it while [SyncForegroundService] is active.
 * - Top-right compact timer state badge (Running / Stopped / Done / Ready) in distinct colors.
 */
object TimerNotificationHelper {

    private const val CHANNEL_ID = "ram_notes_timer"
    private const val CHANNEL_NAME = "Runway Focus Timer"
    private const val LEGACY_SYNC_CHANNEL_ID = "ram_notes_sync"
    const val NOTIFICATION_ID = 4748
    private const val LEGACY_SYNC_NOTIFICATION_ID = 4747
    private const val WAVE_BITMAP_WIDTH = 720
    private const val WAVE_BITMAP_HEIGHT = 128
    private const val WAVE_TICK_STEPS = 240
    private const val MIN_TICK_INTERVAL_MS = 5_000L
    private const val MAX_TICK_INTERVAL_MS = 15_000L

    // Distinct micro-badge colors (high contrast inside the translucent dark badge pill)
    private const val COLOR_REMAINING_TIME = 0xFF7DD3FC.toInt() // Sky cyan
    private const val COLOR_SYNC_LISTENING = 0xFFE2E8F0.toInt() // Crisp slate white
    private const val COLOR_STATE_RUNNING = 0xFF4ADE80.toInt()  // Emerald green
    private const val COLOR_STATE_STOPPED = 0xFFFB923C.toInt()  // Warm orange
    private const val COLOR_STATE_DONE = 0xFFF87171.toInt()     // Coral red
    private const val COLOR_STATE_READY = 0xFF60A5FA.toInt()    // Sky blue
    private const val COLOR_BTN_PAUSE_DARK = 0xFFF87171.toInt() // Red
    private const val COLOR_BTN_PAUSE_LIGHT = 0xFFDC2626.toInt()
    private const val COLOR_BTN_PLAY_DARK = 0xFF60A5FA.toInt()  // Blue
    private const val COLOR_BTN_PLAY_LIGHT = 0xFF2563EB.toInt()

    internal data class NotificationUiSpec(
        val shouldShow: Boolean,
        val isDone: Boolean,
        val showChronometer: Boolean,
        val staticTimeText: String,
        val stateText: String,
        val stateColor: Int,
        val playPauseLabel: String,
        val showPauseStyle: Boolean,
        val waveFraction: Float,
        val accentColor: Int,
        val isOngoing: Boolean,
        val syncBadgeText: String?,
        val renderKey: String
    )

    private val lock = Any()

    @Volatile
    private var lastRenderKey: String? = null

    fun syncNotification(
        context: Context,
        timer: RunwayTimerState,
        nowMs: Long,
        allowTickAlarmFallback: Boolean = !TimerForegroundService.isActive()
    ) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val syncEndpoint = currentSyncEndpoint()
        val isDark = isNightMode(context)
        val spec = computeNotificationUiSpec(timer, nowMs, isDark, syncEndpoint)

        synchronized(lock) {
            if (!spec.shouldShow) {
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

            if (spec.renderKey != lastRenderKey) {
                lastRenderKey = spec.renderKey
                val notification = buildNotification(
                    context = context,
                    timer = timer,
                    nowMs = nowMs,
                    spec = spec,
                    isDark = isDark
                )
                nm.notify(NOTIFICATION_ID, notification)
            }

            if (allowTickAlarmFallback && spec.showChronometer) {
                scheduleNextTick(context, timer, nowMs)
            } else {
                cancelTickAlarm(context)
            }
        }
    }

    /**
     * Builds the unified notification for [SyncForegroundService.startForeground] or
     * [TimerForegroundService.startForeground], syncing `lastRenderKey` and tick alarms
     * in the same atomic step.
     */
    fun prepareForegroundNotification(
        context: Context,
        forceShowSyncEndpoint: Boolean = SyncForegroundService.isActive()
    ): Notification {
        val (timer, nowMs) = resolveTimerState(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val syncEndpoint = if (forceShowSyncEndpoint) {
            "${LanSyncManager.detectLocalIpAddress()}:${LanSyncManager.DEFAULT_SYNC_PORT}"
        } else {
            null
        }
        val isDark = isNightMode(context)
        val spec = computeNotificationUiSpec(timer, nowMs, isDark, syncEndpoint)

        synchronized(lock) {
            if (nm != null) {
                ensureChannel(nm)
            }
            lastRenderKey = if (spec.shouldShow) spec.renderKey else null
            if (!TimerForegroundService.isActive() && spec.showChronometer) {
                scheduleNextTick(context, timer, nowMs)
            } else {
                cancelTickAlarm(context)
            }
            return buildNotification(
                context = context,
                timer = timer,
                nowMs = nowMs,
                spec = spec,
                isDark = isDark
            )
        }
    }

    fun refresh(context: Context) {
        val (timer, nowMs) = resolveTimerState(context)
        syncNotification(context, timer, nowMs)
    }

    fun onSyncServiceStopped(context: Context) {
        val (timer, nowMs) = resolveTimerState(context)
        if (timer.hasStarted || TimerForegroundService.isActive()) {
            forceRepost(context, timer, nowMs)
            if (TimerForegroundService.isActive()) {
                TimerForegroundService.refreshForegroundBinding(context)
            }
        } else {
            cancel(context)
        }
    }

    fun cancel(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        synchronized(lock) {
            lastRenderKey = null
            nm?.cancel(NOTIFICATION_ID)
            cancelTickAlarm(context)
        }
    }

    /**
     * Immediately re-posts the active notification (e.g. if Android 14+ allows swiping it away,
     * or after [SyncForegroundService] / [TimerForegroundService] detaches).
     */
    fun forceRepost(
        context: Context,
        timer: RunwayTimerState,
        nowMs: Long,
        allowTickAlarmFallback: Boolean = !TimerForegroundService.isActive()
    ) {
        synchronized(lock) {
            lastRenderKey = null
        }
        syncNotification(context, timer, nowMs, allowTickAlarmFallback)
    }

    internal fun computeNotificationUiSpec(
        timer: RunwayTimerState,
        nowMs: Long,
        isDark: Boolean,
        syncEndpoint: String?
    ): NotificationUiSpec {
        val cleanEndpoint = syncEndpoint?.trim()?.takeIf { it.isNotEmpty() }
        val syncActive = cleanEndpoint != null
        if (!timer.hasStarted && !syncActive) {
            return NotificationUiSpec(
                shouldShow = false,
                isDone = false,
                showChronometer = false,
                staticTimeText = timer.formattedRemaining(nowMs),
                stateText = "● Ready",
                stateColor = COLOR_STATE_READY,
                playPauseLabel = "Play",
                showPauseStyle = false,
                waveFraction = 0f,
                accentColor = TimerColorWave.COLOR_BLUE,
                isOngoing = false,
                syncBadgeText = null,
                renderKey = ""
            )
        }

        val frac = computeFraction(timer, nowMs)
        val isDone = timer.hasStarted && (frac <= 0.002f || timer.isCompleted(nowMs))
        val showChronometer = timer.hasStarted && timer.isRunning && !isDone
        val staticTimeText = if (isDone) "00:00" else timer.formattedRemaining(nowMs)
        val showPauseStyle = showChronometer
        val playPauseLabel = when {
            isDone -> "Restart"
            showChronometer -> "Pause"
            else -> "Play"
        }
        val (stateText, stateColor) = when {
            !timer.hasStarted -> "● Ready" to COLOR_STATE_READY
            isDone -> "● Done" to COLOR_STATE_DONE
            timer.isRunning -> "● Running" to COLOR_STATE_RUNNING
            else -> "● Stopped" to COLOR_STATE_STOPPED
        }
        val waveFraction = if (!timer.hasStarted || isDone) 0f else frac
        val accentColor = if (!timer.hasStarted) {
            TimerColorWave.COLOR_BLUE
        } else {
            TimerColorWave.colorForRemainingFraction(if (isDone) 0f else frac)
        }
        val isOngoing = showPauseStyle || syncActive
        val syncBadgeText = cleanEndpoint?.let { "· Listening on $it" }

        val zoneId = TimerColorWave.zoneIdForFraction(waveFraction)
        val edgeStep = (waveFraction * WAVE_TICK_STEPS).toInt()
        val staticSecKey = if (showChronometer) -1 else timer.effectiveRemainingSeconds(nowMs)
        val renderKey = "${timer.hasStarted}:$zoneId:${timer.durationMinutes}:$edgeStep:${timer.isRunning}:$isDone:$isDark:$staticSecKey:${syncBadgeText.orEmpty()}"

        return NotificationUiSpec(
            shouldShow = true,
            isDone = isDone,
            showChronometer = showChronometer,
            staticTimeText = staticTimeText,
            stateText = stateText,
            stateColor = stateColor,
            playPauseLabel = playPauseLabel,
            showPauseStyle = showPauseStyle,
            waveFraction = waveFraction,
            accentColor = accentColor,
            isOngoing = isOngoing,
            syncBadgeText = syncBadgeText,
            renderKey = renderKey
        )
    }

    private fun currentSyncEndpoint(): String? =
        if (SyncForegroundService.isActive()) {
            "${LanSyncManager.detectLocalIpAddress()}:${LanSyncManager.DEFAULT_SYNC_PORT}"
        } else {
            null
        }

    private fun resolveTimerState(context: Context): Pair<RunwayTimerState, Long> {
        var state = RamNotesRepository.getInstance(context).loadState()
        val nowMs = System.currentTimeMillis()
        if (state.timer.isRunning && state.timer.isCompleted(nowMs)) {
            state = state.copy(timer = state.timer.pause(nowMs))
        }
        return state.timer to nowMs
    }

    private fun isNightMode(context: Context): Boolean {
        val mode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mode != Configuration.UI_MODE_NIGHT_NO
    }

    private fun ensureChannel(nm: NotificationManager) {
        nm.cancel(LEGACY_SYNC_NOTIFICATION_ID)
        if (nm.getNotificationChannel(LEGACY_SYNC_CHANNEL_ID) != null) {
            nm.deleteNotificationChannel(LEGACY_SYNC_CHANNEL_ID)
        }
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Color-coded wave countdown controls with live remaining time and LAN sync status."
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
        spec: NotificationUiSpec
    ) {
        // Top-left: digital remaining time (distinct cyan color)
        views.setTextColor(R.id.notif_remaining_chronometer, COLOR_REMAINING_TIME)
        views.setTextColor(R.id.notif_remaining_static, COLOR_REMAINING_TIME)
        if (spec.showChronometer) {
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
            views.setTextViewText(R.id.notif_remaining_static, spec.staticTimeText)
        }

        // Next to digital timer: foreground network sync status when listening
        if (spec.syncBadgeText != null) {
            views.setViewVisibility(R.id.notif_sync_badge, View.VISIBLE)
            views.setTextViewText(R.id.notif_sync_badge, spec.syncBadgeText)
            views.setTextColor(R.id.notif_sync_badge, COLOR_SYNC_LISTENING)
        } else {
            views.setViewVisibility(R.id.notif_sync_badge, View.GONE)
        }

        // Top-right: timer state badge (distinct colors for Running / Stopped / Done / Ready)
        views.setTextViewText(R.id.notif_state_badge, spec.stateText)
        views.setTextColor(R.id.notif_state_badge, spec.stateColor)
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
        spec: NotificationUiSpec,
        isDark: Boolean
    ): Notification {
        val playPauseBgRes = if (spec.showPauseStyle) R.drawable.notif_btn_pause else R.drawable.notif_btn_play
        val playPauseTextColor = if (spec.showPauseStyle) {
            if (isDark) COLOR_BTN_PAUSE_DARK else COLOR_BTN_PAUSE_LIGHT
        } else {
            if (isDark) COLOR_BTN_PLAY_DARK else COLOR_BTN_PLAY_LIGHT
        }
        val waveBitmap = TimerColorWave.renderNotificationWaveWashBitmap(
            width = WAVE_BITMAP_WIDTH,
            height = WAVE_BITMAP_HEIGHT,
            remainingFraction = spec.waveFraction,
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
        bindTopBadges(collapsedViews, timer, nowMs, spec)
        bindNotificationControls(
            views = collapsedViews,
            washBitmap = waveBitmap,
            playPauseLabel = spec.playPauseLabel,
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
            .setColor(spec.accentColor)
            .setCustomContentView(collapsedViews)
            .setOngoing(spec.isOngoing)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)

        if (spec.isOngoing) {
            // Re-post instantly if swiped away on Android 14+ while the timer or sync service is active.
            builder.setDeleteIntent(
                timerBroadcastPendingIntent(context, 306, TimerWidgetProvider.ACTION_TIMER_REPOST)
            )
        }

        val notification = builder.build()
        if (spec.isOngoing) {
            notification.flags = notification.flags or
                Notification.FLAG_NO_CLEAR or
                Notification.FLAG_ONGOING_EVENT
        }
        return notification
    }

    internal fun computeNextTickDelayMs(timer: RunwayTimerState, nowMs: Long): Long? {
        if (!timer.isRunning) return null
        val endsAtMs = timer.endsAtMs ?: return null
        val remainingMs = (endsAtMs - nowMs).coerceAtLeast(0L)
        if (remainingMs <= 0L) return null
        val msPerStep = (timer.totalSeconds * 1000L) / WAVE_TICK_STEPS
        val intervalMs = msPerStep.coerceIn(MIN_TICK_INTERVAL_MS, MAX_TICK_INTERVAL_MS)
        return minOf(intervalMs, remainingMs)
    }

    private fun scheduleNextTick(context: Context, timer: RunwayTimerState, nowMs: Long) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val delayMs = computeNextTickDelayMs(timer, nowMs) ?: return

        // Fallback non-wakeup ELAPSED_REALTIME alarm when TimerForegroundService could not start from background.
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

    fun cancelTickAlarm(context: Context) {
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
