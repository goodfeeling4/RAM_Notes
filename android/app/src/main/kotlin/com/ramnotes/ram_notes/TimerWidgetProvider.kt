package com.ramnotes.ram_notes

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import com.ramnotes.ram_notes.data.RamNotesRepository
import com.ramnotes.ram_notes.data.RunwayTimerState
import com.ramnotes.ram_notes.data.formatMinutesLabel

/**
 * Standalone home-screen time-setter widget.
 * Launches the scrollable no-AM/PM TimerSetterActivity overlay and displays
 * the 4 most frequently used durations. Active countdown feedback is shown
 * as a digit-free Full-Card Background Wash Android notification.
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
        TimerNotificationHelper.syncNotification(context, timer, nowMs)
        val views = buildTimerViews(context, timer, frequentPresets, nowMs)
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
        val repo = RamNotesRepository.getInstance(context)
        when (intent.action) {
            ACTION_TIMER_PLAY_PAUSE -> repo.toggleTimerRunning()
            ACTION_TIMER_RESET -> repo.resetTimer()
            ACTION_TIMER_EXTEND_5M -> repo.extendTimerMinutes(5)
            ACTION_TIMER_PRESET -> {
                val minutes = intent.getIntExtra(EXTRA_PRESET_MINUTES, 25)
                repo.startTimerWithDuration(minutes, recordUsage = true)
            }
            ACTION_TIMER_COMPLETE -> repo.completeTimerIfExpired()
            ACTION_TIMER_TICK -> {
                val (timer, nowMs) = resolveTimerState(repo)
                if (timer.isRunning && timer.isCompleted(nowMs)) {
                    repo.completeTimerIfExpired()
                } else {
                    TimerNotificationHelper.syncNotification(context, timer, nowMs)
                }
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

        const val EXTRA_PRESET_MINUTES = "extra_preset_minutes"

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
            TimerNotificationHelper.syncNotification(context, timer, nowMs)
            if (ids.isNotEmpty()) {
                val views = buildTimerViews(context, timer, frequentPresets, nowMs)
                for (id in ids) {
                    manager.updateAppWidget(id, views)
                }
            }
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
            frequentPresets: List<Int>,
            nowMs: Long
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_timer)

            views.setTextViewText(
                R.id.widget_timer_duration_label,
                formatMinutesLabel(timer.durationMinutes)
            )

            views.setImageViewResource(
                R.id.widget_btn_timer_play_pause,
                if (timer.isRunning) R.drawable.ic_pause else R.drawable.ic_play
            )

            when {
                timer.isCompleted(nowMs) -> {
                    views.setTextViewText(R.id.widget_timer_cue, "Done")
                    views.setViewVisibility(R.id.widget_timer_cue, View.VISIBLE)
                }
                timer.isRunning -> {
                    views.setTextViewText(R.id.widget_timer_cue, "Running")
                    views.setViewVisibility(R.id.widget_timer_cue, View.VISIBLE)
                }
                timer.hasStarted -> {
                    views.setTextViewText(R.id.widget_timer_cue, "Paused")
                    views.setViewVisibility(R.id.widget_timer_cue, View.VISIBLE)
                }
                else -> {
                    views.setViewVisibility(R.id.widget_timer_cue, View.INVISIBLE)
                }
            }

            val openSetterIntent = PendingIntent.getActivity(
                context,
                200,
                Intent(context, TimerSetterActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_timer_setter_btn, openSetterIntent)

            views.setOnClickPendingIntent(
                R.id.widget_btn_timer_play_pause,
                broadcastPendingIntent(context, 201, ACTION_TIMER_PLAY_PAUSE)
            )
            views.setOnClickPendingIntent(
                R.id.widget_btn_timer_reset,
                broadcastPendingIntent(context, 202, ACTION_TIMER_RESET)
            )

            for ((index, viewId) in PRESET_SLOT_IDS.withIndex()) {
                val minutes = frequentPresets.getOrNull(index)
                if (minutes == null) {
                    views.setViewVisibility(viewId, View.GONE)
                    continue
                }
                views.setViewVisibility(viewId, View.VISIBLE)
                views.setTextViewText(viewId, formatMinutesLabel(minutes))
                val selected = timer.durationMinutes == minutes
                views.setInt(
                    viewId,
                    "setBackgroundResource",
                    if (selected) R.drawable.widget_pill_accent else R.drawable.widget_pill_muted
                )
                views.setTextColor(
                    viewId,
                    context.getColor(
                        if (selected) R.color.widget_accent else R.color.widget_text_secondary
                    )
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

        private fun syncTimerAlarm(context: Context, timer: RunwayTimerState) {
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
