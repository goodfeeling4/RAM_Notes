package com.ramnotes.ram_notes

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.RemoteViews
import com.ramnotes.ram_notes.data.RamNotesRepository

/**
 * Home-screen widget hosting the ordered task-notes bucket.
 * Uses data-changed notifications for list rows and launches QuickCaptureActivity or MainActivity.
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
        if (intent.action != ACTION_LIST_ITEM_CLICK) return

        val repo = RamNotesRepository.getInstance(context)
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

    companion object {
        const val ACTION_LIST_ITEM_CLICK = "com.ramnotes.ram_notes.ACTION_LIST_ITEM_CLICK"

        const val EXTRA_SUB_ACTION = "extra_sub_action"
        const val EXTRA_TASK_ID = "extra_task_id"
        const val EXTRA_SUBTASK_ID = "extra_subtask_id"

        const val SUB_ACTION_TOGGLE_SUBNOTES = "toggle_subnotes"
        const val SUB_ACTION_DELETE_TASK = "delete_task"
        const val SUB_ACTION_TOGGLE_SUBTASK = "toggle_subtask"

        fun updateTaskListWidgets(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, RamNotesWidgetProvider::class.java)
            val ids = manager.getAppWidgetIds(component)
            if (ids.isNotEmpty()) {
                manager.notifyAppWidgetViewDataChanged(ids, R.id.widget_notes_list)
            }
        }

        private fun updateSingleWidget(
            context: Context,
            manager: AppWidgetManager,
            appWidgetId: Int
        ) {
            val views = RemoteViews(context.packageName, R.layout.widget_ram_notes)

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
    }
}
