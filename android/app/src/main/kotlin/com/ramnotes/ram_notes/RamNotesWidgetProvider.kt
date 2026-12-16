package com.ramnotes.ram_notes

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import com.ramnotes.ram_notes.data.HotState
import com.ramnotes.ram_notes.data.RamNotesRepository
import com.ramnotes.ram_notes.data.RunwayTimerState

/**
 * Home-screen widget hosting the countdown timer and the ordered task-notes bucket.
 * Uses partial updates for timer controls and data-changed notifications for list rows.
 */
class RamNotesWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (appWidgetId in appWidgetIds) {
            updateSingleWidget(context, appWidgetManager, appWidgetId)
        }
        if (appWidgetIds.isNotEmpty()) {
            appWidgetManager.notifyAppWidgetViewDataChanged(appWidgetIds, R.id.widget_notes_list)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val repo = RamNotesRepository.getInstance(context)
        when (intent.action) {
            ACTION_TIMER_PLAY_PAUSE -> {
                repo.toggleTimerRunning()
            }
            ACTION_TIMER_RESET -> {
                repo.resetTimer()
            }
            ACTION_TIMER_PRESET -> {
                val minutes = intent.getIntExtra(EXTRA_PRESET_MINUTES, 25)
                repo.setTimerPreset(minutes)
            }
            ACTION_TIMER_COMPLETE -> {
                repo.completeTimerIfExpired()
            }
            ACTION_LIST_ITEM_CLICK -> {
                when (intent.getStringExtra(EXTRA_SUB_ACTION)) {
                    SUB_ACTION_TOGGLE_SUBNOTES -> {
                        val taskId = intent.getStringExtra(EXTRA_TASK_ID).orEmpty()
                        if (taskId.isNotEmpty()) {
                            repo.toggleTaskSubNotes(taskId)
                        }
                    }
                    SUB_ACTION_DELETE_TASK -> {
                        val taskId = intent.getStringExtra(EXTRA_TASK_ID).orEmpty()
                        if (taskId.isNotEmpty()) {
                            repo.deleteTask(taskId)
                        }
                    }
                    SUB_ACTION_TOGGLE_SUBTASK -> {
                        val taskId = intent.getStringExtra(EXTRA_TASK_ID).orEmpty()
                        val subTaskId = intent.getStringExtra(EXTRA_SUBTASK_ID).orEmpty()
                        if (taskId.isNotEmpty() && subTaskId.isNotEmpty()) {
                            repo.toggleSubTaskDone(taskId, subTaskId)
                        }
                    }
                }
            }
        }
    }

    companion object {
        const val ACTION_TIMER_PLAY_PAUSE = "com.ramnotes.ram_notes.ACTION_TIMER_PLAY_PAUSE"
        const val ACTION_TIMER_RESET = "com.ramnotes.ram_notes.ACTION_TIMER_RESET"
        const val ACTION_TIMER_PRESET = "com.ramnotes.ram_notes.ACTION_TIMER_PRESET"
        const val ACTION_TIMER_COMPLETE = "com.ramnotes.ram_notes.ACTION_TIMER_COMPLETE"
        const val ACTION_LIST_ITEM_CLICK = "com.ramnotes.ram_notes.ACTION_LIST_ITEM_CLICK"

        const val EXTRA_PRESET_MINUTES = "extra_preset_minutes"
        const val EXTRA_SUB_ACTION = "extra_sub_action"
        const val EXTRA_TASK_ID = "extra_task_id"
        const val EXTRA_SUBTASK_ID = "extra_subtask_id"

        const val SUB_ACTION_TOGGLE_SUBNOTES = "toggle_subnotes"
        const val SUB_ACTION_DELETE_TASK = "delete_task"
        const val SUB_ACTION_TOGGLE_SUBTASK = "toggle_subtask"

        private val PRESET_VIEW_IDS = mapOf(
            15 to R.id.widget_preset_15,
            25 to R.id.widget_preset_25,
            45 to R.id.widget_preset_45,
            60 to R.id.widget_preset_60
        )

        fun updateTaskListWidgets(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, RamNotesWidgetProvider::class.java)
            val ids = manager.getAppWidgetIds(component)
            if (ids.isNotEmpty()) {
                manager.notifyAppWidgetViewDataChanged(ids, R.id.widget_notes_list)
            }
        }

        fun updateTimerWidgets(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, RamNotesWidgetProvider::class.java)
            val ids = manager.getAppWidgetIds(component)
            var state = RamNotesRepository.getInstance(context).loadState()
            val nowMs = System.currentTimeMillis()
            if (state.timer.isRunning && state.timer.isCompleted(nowMs)) {
                state = state.copy(timer = state.timer.pause(nowMs))
            }
            syncTimerAlarm(context, state.timer)
            if (ids.isNotEmpty()) {
                val partialViews = RemoteViews(context.packageName, R.layout.widget_ram_notes)
                bindTimerBar(context, partialViews, state.timer, nowMs)
                for (id in ids) {
                    manager.partiallyUpdateAppWidget(id, partialViews)
                }
            }
        }

        private fun updateSingleWidget(
            context: Context,
            manager: AppWidgetManager,
            appWidgetId: Int
        ) {
            val views = RemoteViews(context.packageName, R.layout.widget_ram_notes)
            val repo = RamNotesRepository.getInstance(context)
            var state: HotState = repo.loadState()
            val nowMs = System.currentTimeMillis()

            if (state.timer.isRunning && state.timer.isCompleted(nowMs)) {
                state = state.copy(timer = state.timer.pause(nowMs))
            }

            bindTimerBar(context, views, state.timer, nowMs)
            syncTimerAlarm(context, state.timer)

            // Only the bottom-right corner button opens MainActivity
            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openAppPending = PendingIntent.getActivity(
                context,
                100,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_btn_open_app, openAppPending)

            // "+" button opens floating QuickCaptureActivity to add a new task
            val quickAddIntent = Intent(context, QuickCaptureActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val quickAddPending = PendingIntent.getActivity(
                context,
                101,
                quickAddIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_btn_add_task, quickAddPending)

            // Ordered notes bucket ListView
            val serviceIntent = Intent(context, RamNotesWidgetService::class.java).apply {
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                data = Uri.parse(toUri(Intent.URI_INTENT_SCHEME))
            }
            views.setRemoteAdapter(R.id.widget_notes_list, serviceIntent)
            views.setEmptyView(R.id.widget_notes_list, R.id.widget_empty_view)

            val listClickTemplateIntent = Intent(context, RamNotesWidgetProvider::class.java).apply {
                action = ACTION_LIST_ITEM_CLICK
                component = ComponentName(context, RamNotesWidgetProvider::class.java)
            }
            val mutableFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
            val listClickTemplatePending = PendingIntent.getBroadcast(
                context,
                500,
                listClickTemplateIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag
            )
            views.setPendingIntentTemplate(R.id.widget_notes_list, listClickTemplatePending)

            manager.updateAppWidget(appWidgetId, views)
        }

        private fun bindTimerBar(
            context: Context,
            views: RemoteViews,
            timer: RunwayTimerState,
            nowMs: Long
        ) {
            val remainingSeconds = timer.effectiveRemainingSeconds(nowMs)
            val remainingMs = if (timer.isRunning && timer.endsAtMs != null) {
                (timer.endsAtMs - nowMs).coerceAtLeast(0L)
            } else {
                remainingSeconds * 1000L
            }
            val baseElapsed = SystemClock.elapsedRealtime() + remainingMs

            views.setChronometerCountDown(R.id.widget_timer_chronometer, true)
            views.setChronometer(R.id.widget_timer_chronometer, baseElapsed, null, timer.isRunning)

            views.setImageViewResource(
                R.id.widget_btn_timer_play_pause,
                if (timer.isRunning) R.drawable.ic_pause else R.drawable.ic_play
            )

            when {
                timer.isCompleted(nowMs) -> {
                    views.setTextViewText(R.id.widget_timer_cue, "Done")
                    views.setViewVisibility(R.id.widget_timer_cue, View.VISIBLE)
                }
                timer.isFinalFiveMinutes(nowMs) -> {
                    views.setTextViewText(R.id.widget_timer_cue, "Final 5m")
                    views.setViewVisibility(R.id.widget_timer_cue, View.VISIBLE)
                }
                else -> {
                    views.setViewVisibility(R.id.widget_timer_cue, View.INVISIBLE)
                }
            }

            views.setOnClickPendingIntent(
                R.id.widget_btn_timer_play_pause,
                broadcastPendingIntent(context, 201, ACTION_TIMER_PLAY_PAUSE)
            )
            views.setOnClickPendingIntent(
                R.id.widget_btn_timer_reset,
                broadcastPendingIntent(context, 202, ACTION_TIMER_RESET)
            )

            for ((minutes, viewId) in PRESET_VIEW_IDS) {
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
                    broadcastPendingIntent(context, 210 + minutes, ACTION_TIMER_PRESET) {
                        putExtra(EXTRA_PRESET_MINUTES, minutes)
                    }
                )
            }
        }

        private fun broadcastPendingIntent(
            context: Context,
            requestCode: Int,
            actionName: String,
            configure: Intent.() -> Unit = {}
        ): PendingIntent {
            val intent = Intent(context, RamNotesWidgetProvider::class.java).apply {
                action = actionName
                component = ComponentName(context, RamNotesWidgetProvider::class.java)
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
