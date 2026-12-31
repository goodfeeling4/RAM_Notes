package com.ramnotes.ram_notes

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import com.ramnotes.ram_notes.data.RamNotesRepository
import com.ramnotes.ram_notes.data.RunwayTimerState
import com.ramnotes.ram_notes.data.formatMinutesLabel
import java.util.concurrent.Executors

private val timerWidgetExecutor = Executors.newSingleThreadExecutor { r ->
    Thread(r, "TimerWidgetBg").apply { isDaemon = true }
}

/**
 * Standalone compact 4x1 home-screen timer widget (Concept W1).
 * Renders the live right-to-left color wave backdrop behind 4 color-coded preset pills
 * and the Set button (which opens TimerSetterActivity). Active countdown feedback is
 * mirrored in the digit-free Concept B notification.
 */
class TimerWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        if (appWidgetIds.isEmpty()) return
        val repo = RamNotesRepository.getInstance(context)
        val (timer, nowMs) = resolveTimerState(repo)
        val frequentPresets = repo.getFrequentTimerPresets(PRESET_SLOT_IDS.size)
        syncTimerAlarm(context, timer)
        val fgsManaged = TimerForegroundService.syncWithTimer(context, timer, nowMs)
        TimerNotificationHelper.syncNotification(
            context = context,
            timer = timer,
            nowMs = nowMs,
            allowTickAlarmFallback = !fgsManaged
        )
        val views = buildTimerViews(context, timer, nowMs, frequentPresets)
        for (appWidgetId in appWidgetIds) {
            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        alarmManager.cancel(broadcastPendingIntent(context, 299, ACTION_TIMER_COMPLETE))
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val action = intent.action ?: return
        if (action !in setOf(
                ACTION_TIMER_PLAY_PAUSE,
                ACTION_TIMER_RESET,
                ACTION_TIMER_EXTEND_5M,
                ACTION_TIMER_PRESET,
                ACTION_TIMER_COMPLETE,
                ACTION_TIMER_TICK,
                ACTION_TIMER_REPOST
            )
        ) {
            return
        }
        val appCtx = context.applicationContext
        val presetMinutes = intent.getIntExtra(EXTRA_PRESET_MINUTES, 25)
        val pending = goAsync()
        timerWidgetExecutor.execute {
            try {
                val repo = RamNotesRepository.getInstance(appCtx)
                when (action) {
                    ACTION_TIMER_PLAY_PAUSE -> repo.toggleTimerRunning()
                    ACTION_TIMER_RESET -> repo.resetTimer()
                    ACTION_TIMER_EXTEND_5M -> repo.extendTimerMinutes(5)
                    ACTION_TIMER_PRESET -> repo.startTimerWithDuration(presetMinutes, recordUsage = true)
                    ACTION_TIMER_COMPLETE -> repo.completeTimerIfExpired()
                    ACTION_TIMER_TICK -> {
                        val (timer, nowMs) = resolveTimerState(repo)
                        if (timer.isRunning && timer.isCompleted(nowMs)) {
                            repo.completeTimerIfExpired()
                        } else if (!TimerForegroundService.isActive()) {
                            TimerNotificationHelper.syncNotification(appCtx, timer, nowMs)
                            refreshWidgetsOnTick(appCtx, repo, timer, nowMs)
                        }
                    }
                    ACTION_TIMER_REPOST -> {
                        val (timer, nowMs) = resolveTimerState(repo)
                        if ((timer.isRunning && !timer.isCompleted(nowMs)) || SyncForegroundService.isActive()) {
                            val fgsManaged = TimerForegroundService.syncWithTimer(appCtx, timer, nowMs)
                            TimerNotificationHelper.forceRepost(
                                context = appCtx,
                                timer = timer,
                                nowMs = nowMs,
                                allowTickAlarmFallback = !fgsManaged
                            )
                            if (TimerForegroundService.isActive()) {
                                TimerForegroundService.refreshForegroundBinding(appCtx)
                            }
                            if (SyncForegroundService.isActive()) {
                                SyncForegroundService.refreshForegroundBinding(appCtx)
                            }
                        }
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_TIMER_PLAY_PAUSE = "com.ramnotes.ram_notes.ACTION_TIMER_PLAY_PAUSE"
        const val ACTION_TIMER_RESET = "com.ramnotes.ram_notes.ACTION_TIMER_RESET"
        const val ACTION_TIMER_PRESET = "com.ramnotes.ram_notes.ACTION_TIMER_PRESET"
        const val ACTION_TIMER_EXTEND_5M = "com.ramnotes.ram_notes.ACTION_TIMER_EXTEND_5M"
        const val ACTION_TIMER_COMPLETE = "com.ramnotes.ram_notes.ACTION_TIMER_COMPLETE"
        const val ACTION_TIMER_TICK = "com.ramnotes.ram_notes.ACTION_TIMER_TICK"
        const val ACTION_TIMER_REPOST = "com.ramnotes.ram_notes.ACTION_TIMER_REPOST"

        const val EXTRA_PRESET_MINUTES = "extra_preset_minutes"

        private const val WIDGET_WAVE_WIDTH = 640
        private const val WIDGET_WAVE_HEIGHT = 112
        private const val WIDGET_WAVE_RADIUS = 30f
        private const val WIDGET_TICK_STEPS = 80
        private const val PILL_BMP_WIDTH = 104
        private const val PILL_BMP_HEIGHT = 46
        private const val PILL_RADIUS_PX = 16f

        @Volatile
        private var lastWidgetRenderKey: String? = null

        private val PRESET_WRAP_IDS = listOf(
            R.id.widget_preset_wrap_0,
            R.id.widget_preset_wrap_1,
            R.id.widget_preset_wrap_2,
            R.id.widget_preset_wrap_3
        )

        private val PRESET_BG_IDS = listOf(
            R.id.widget_preset_bg_0,
            R.id.widget_preset_bg_1,
            R.id.widget_preset_bg_2,
            R.id.widget_preset_bg_3
        )

        private val PRESET_SLOT_IDS = listOf(
            R.id.widget_preset_slot_0,
            R.id.widget_preset_slot_1,
            R.id.widget_preset_slot_2,
            R.id.widget_preset_slot_3
        )

        fun updateTimerWidgets(context: Context) {
            val repo = RamNotesRepository.getInstance(context)
            val manager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, TimerWidgetProvider::class.java)
            val ids = manager.getAppWidgetIds(component)
            val (timer, nowMs) = resolveTimerState(repo)
            val frequentPresets = repo.getFrequentTimerPresets(PRESET_SLOT_IDS.size)
            syncTimerAlarm(context, timer)
            val fgsManaged = TimerForegroundService.syncWithTimer(context, timer, nowMs)
            TimerNotificationHelper.syncNotification(
                context = context,
                timer = timer,
                nowMs = nowMs,
                allowTickAlarmFallback = !fgsManaged
            )
            if (ids.isNotEmpty()) {
                lastWidgetRenderKey = computeWidgetRenderKey(context, timer, nowMs, frequentPresets)
                val views = buildTimerViews(context, timer, nowMs, frequentPresets)
                for (id in ids) {
                    manager.updateAppWidget(id, views)
                }
            }
        }

        internal fun refreshWidgetsOnTick(
            context: Context,
            repo: RamNotesRepository,
            timer: RunwayTimerState,
            nowMs: Long
        ) {
            val manager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, TimerWidgetProvider::class.java)
            val ids = manager.getAppWidgetIds(component)
            if (ids.isEmpty()) return
            val frequentPresets = repo.getFrequentTimerPresets(PRESET_SLOT_IDS.size)
            val renderKey = computeWidgetRenderKey(context, timer, nowMs, frequentPresets)
            if (renderKey == lastWidgetRenderKey) return
            lastWidgetRenderKey = renderKey
            val views = buildTimerViews(context, timer, nowMs, frequentPresets)
            for (id in ids) {
                manager.updateAppWidget(id, views)
            }
        }

        private fun computeRemainingFraction(timer: RunwayTimerState, nowMs: Long): Float {
            if (timer.totalSeconds <= 0) return 0f
            val remainingMs = if (timer.isRunning && timer.endsAtMs != null) {
                (timer.endsAtMs - nowMs).coerceAtLeast(0L)
            } else {
                timer.effectiveRemainingSeconds(nowMs) * 1000L
            }
            return (remainingMs.toFloat() / (timer.totalSeconds * 1000f)).coerceIn(0f, 1f)
        }

        private fun isNightMode(context: Context): Boolean {
            val mode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            return mode != Configuration.UI_MODE_NIGHT_NO
        }

        private fun computeWidgetRenderKey(
            context: Context,
            timer: RunwayTimerState,
            nowMs: Long,
            frequentPresets: List<Int>
        ): String {
            val frac = computeRemainingFraction(timer, nowMs)
            val step = (frac * WIDGET_TICK_STEPS).toInt()
            val zone = TimerColorWave.zoneIdForFraction(frac)
            val isDark = isNightMode(context)
            return "${timer.hasStarted}:${timer.isRunning}:${timer.durationMinutes}:$step:$zone:$isDark:${frequentPresets.joinToString(",")}"
        }

        private fun resolveTimerState(repo: RamNotesRepository): Pair<RunwayTimerState, Long> {
            var state = repo.loadState()
            val nowMs = System.currentTimeMillis()
            if (state.timer.isRunning && state.timer.isCompleted(nowMs)) {
                state = state.copy(timer = state.timer.pause(nowMs))
            }
            return state.timer to nowMs
        }

        private fun buildTimerViews(
            context: Context,
            timer: RunwayTimerState,
            nowMs: Long,
            frequentPresets: List<Int>
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_timer)
            val isDark = isNightMode(context)
            val frac = computeRemainingFraction(timer, nowMs)
            val hasActiveCountdown = timer.hasStarted

            // W1 live right-to-left % color wave backdrop (1 wave = 2m, Red 0% left -> Blue 100% right)
            val waveBitmap = TimerColorWave.renderWidgetWaveBitmap(
                width = WIDGET_WAVE_WIDTH,
                height = WIDGET_WAVE_HEIGHT,
                cornerRadiusPx = WIDGET_WAVE_RADIUS,
                remainingFraction = if (hasActiveCountdown) frac else 0f,
                totalMinutes = timer.durationMinutes.coerceAtLeast(1).toFloat(),
                hasActiveCountdown = hasActiveCountdown,
                isDark = isDark
            )
            views.setImageViewBitmap(R.id.widget_timer_wave_bg, waveBitmap)

            // Set button tinted to the live remaining-% color (or calm blue when idle)
            val liveAccent = if (hasActiveCountdown) {
                TimerColorWave.colorForRemainingFraction(frac)
            } else {
                TimerColorWave.COLOR_BLUE
            }
            views.setImageViewBitmap(
                R.id.widget_timer_setter_bg,
                TimerColorWave.renderRoundedPillBitmap(
                    width = PILL_BMP_WIDTH,
                    height = PILL_BMP_HEIGHT,
                    cornerRadiusPx = PILL_RADIUS_PX,
                    fillColor = TimerColorWave.withAlpha(liveAccent, if (isDark) 0.28f else 0.18f),
                    strokeColor = TimerColorWave.withAlpha(liveAccent, 0.58f),
                    strokeWidthPx = 2f
                )
            )
            views.setTextColor(
                R.id.widget_timer_setter_btn,
                TimerColorWave.readableTextColor(liveAccent, isDark)
            )

            val openSetterIntent = PendingIntent.getActivity(
                context,
                200,
                Intent(context, TimerSetterActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_timer_setter_btn, openSetterIntent)

            val neutralPillBase = if (isDark) 0xFF0F172A.toInt() else 0xFFFFFFFF.toInt()
            val neutralStrokeBase = if (isDark) 0xFFFFFFFF.toInt() else 0xFF0F172A.toInt()
            for (index in PRESET_SLOT_IDS.indices) {
                val wrapId = PRESET_WRAP_IDS[index]
                val bgId = PRESET_BG_IDS[index]
                val viewId = PRESET_SLOT_IDS[index]
                val minutes = frequentPresets.getOrNull(index)
                if (minutes == null) {
                    views.setViewVisibility(wrapId, View.GONE)
                    continue
                }
                views.setViewVisibility(wrapId, View.VISIBLE)
                views.setTextViewText(viewId, formatMinutesLabel(minutes))

                val selected = timer.durationMinutes == minutes
                val pillFill = if (selected) {
                    TimerColorWave.withAlpha(liveAccent, if (isDark) 0.30f else 0.20f)
                } else {
                    TimerColorWave.withAlpha(neutralPillBase, if (isDark) 0.50f else 0.72f)
                }
                val pillStroke = if (selected) {
                    TimerColorWave.withAlpha(liveAccent, 0.85f)
                } else {
                    TimerColorWave.withAlpha(neutralStrokeBase, if (isDark) 0.18f else 0.14f)
                }
                views.setImageViewBitmap(
                    bgId,
                    TimerColorWave.renderRoundedPillBitmap(
                        width = PILL_BMP_WIDTH,
                        height = PILL_BMP_HEIGHT,
                        cornerRadiusPx = PILL_RADIUS_PX,
                        fillColor = pillFill,
                        strokeColor = pillStroke,
                        strokeWidthPx = if (selected) 2.6f else 1.8f
                    )
                )
                views.setTextColor(
                    viewId,
                    if (selected) {
                        TimerColorWave.readableTextColor(liveAccent, isDark)
                    } else {
                        context.getColor(R.color.widget_text_primary)
                    }
                )
                views.setOnClickPendingIntent(
                    viewId,
                    broadcastPendingIntent(context, 210 + index, ACTION_TIMER_PRESET) {
                        putExtra(EXTRA_PRESET_MINUTES, minutes)
                    }
                )
            }

            return views
        }

        private fun broadcastPendingIntent(
            context: Context,
            requestCode: Int,
            actionName: String,
            configure: Intent.() -> Unit = {}
        ): PendingIntent {
            val intent = Intent(context, TimerWidgetProvider::class.java).apply {
                action = actionName
                component = ComponentName(context, TimerWidgetProvider::class.java)
                configure()
            }
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        internal fun syncTimerAlarm(context: Context, timer: RunwayTimerState) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pending = broadcastPendingIntent(context, 299, ACTION_TIMER_COMPLETE)
            alarmManager.cancel(pending)

            val endsAtMs = timer.endsAtMs
            if (timer.isRunning && endsAtMs != null && endsAtMs > System.currentTimeMillis()) {
                val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    alarmManager.canScheduleExactAlarms()
                } else {
                    true
                }
                if (canExact) {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, endsAtMs, pending)
                } else {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, endsAtMs, pending)
                }
            }
        }
    }
}
