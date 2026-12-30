package com.ramnotes.ram_notes

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import com.ramnotes.ram_notes.data.HotState
import com.ramnotes.ram_notes.data.RamNotesRepository
import com.ramnotes.ram_notes.data.TaskBucket
import java.util.concurrent.Executors

private val notesWidgetExecutor = Executors.newSingleThreadExecutor { r ->
    Thread(r, "RamNotesWidgetBg").apply { isDaemon = true }
}

/**
 * Home-screen widget hosting a single task bucket.
 * Each widget instance binds to a specific bucket ID and displays its editable name at top center.
 */
class RamNotesWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        if (appWidgetIds.isEmpty()) return
        val state = RamNotesRepository.getInstance(context).loadState()
        for (appWidgetId in appWidgetIds) {
            updateSingleWidget(context, appWidgetManager, appWidgetId, state)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            notifyListDataChanged(appWidgetManager, appWidgetIds)
        }
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        super.onDeleted(context, appWidgetIds)
        if (appWidgetIds.isNotEmpty()) {
            RamNotesRepository.getInstance(context).unbindWidgets(appWidgetIds)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val appCtx = context.applicationContext
        when (intent.action) {
            ACTION_LIST_ITEM_CLICK -> {
                val bucketId = intent.getStringExtra(EXTRA_BUCKET_ID)
                when (intent.getStringExtra(EXTRA_SUB_ACTION)) {
                    SUB_ACTION_EDIT_TASK -> {
                        val taskId = intent.getStringExtra(EXTRA_TASK_ID).orEmpty()
                        val subTaskId = intent.getStringExtra(EXTRA_SUBTASK_ID)
                        if (taskId.isNotEmpty()) {
                            val editIntent = Intent(context, QuickCaptureActivity::class.java).apply {
                                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                data = Uri.parse(
                                    if (!subTaskId.isNullOrBlank()) {
                                        "ramnotes://widget/edit/$taskId/$subTaskId"
                                    } else {
                                        "ramnotes://widget/edit/$taskId"
                                    }
                                )
                                putExtra(QuickCaptureActivity.EXTRA_BUCKET_ID, bucketId)
                                putExtra(QuickCaptureActivity.EXTRA_EDIT_TASK_ID, taskId)
                                if (!subTaskId.isNullOrBlank()) {
                                    putExtra(QuickCaptureActivity.EXTRA_EDIT_SUBTASK_ID, subTaskId)
                                }
                            }
                            context.startActivity(editIntent)
                        }
                    }
                    SUB_ACTION_OPEN_MD -> {
                        val taskId = intent.getStringExtra(EXTRA_TASK_ID).orEmpty()
                        val subTaskId = intent.getStringExtra(EXTRA_SUBTASK_ID)
                        if (taskId.isNotEmpty()) {
                            val mdIntent = MarkdownEditorActivity.createIntent(
                                context = context,
                                bucketId = bucketId.orEmpty(),
                                taskId = taskId,
                                subTaskId = subTaskId
                            ).apply {
                                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                data = Uri.parse(
                                    if (!subTaskId.isNullOrBlank()) {
                                        "ramnotes://widget/md/$taskId/$subTaskId"
                                    } else {
                                        "ramnotes://widget/md/$taskId"
                                    }
                                )
                            }
                            context.startActivity(mdIntent)
                        }
                    }
                    SUB_ACTION_TOGGLE_SUBNOTES, SUB_ACTION_TOGGLE_PIN, SUB_ACTION_DELETE_TASK, SUB_ACTION_TOGGLE_SUBTASK -> {
                        val subAction = intent.getStringExtra(EXTRA_SUB_ACTION)
                        val taskId = intent.getStringExtra(EXTRA_TASK_ID).orEmpty()
                        val subTaskId = intent.getStringExtra(EXTRA_SUBTASK_ID).orEmpty()
                        if (taskId.isEmpty()) return
                        val pending = goAsync()
                        notesWidgetExecutor.execute {
                            try {
                                val repo = RamNotesRepository.getInstance(appCtx)
                                when (subAction) {
                                    SUB_ACTION_TOGGLE_SUBNOTES -> repo.toggleTaskSubNotes(taskId, bucketId = bucketId)
                                    SUB_ACTION_TOGGLE_PIN -> repo.toggleTaskPinned(taskId, bucketId = bucketId)
                                    SUB_ACTION_DELETE_TASK -> repo.deleteTask(taskId, bucketId = bucketId)
                                    SUB_ACTION_TOGGLE_SUBTASK -> if (subTaskId.isNotEmpty()) {
                                        repo.toggleSubTaskDone(taskId, subTaskId, bucketId = bucketId)
                                    }
                                }
                            } finally {
                                pending.finish()
                            }
                        }
                    }
                }
            }
            ACTION_WIDGET_PINNED -> {
                val appWidgetId = intent.getIntExtra(
                    AppWidgetManager.EXTRA_APPWIDGET_ID,
                    AppWidgetManager.INVALID_APPWIDGET_ID
                )
                val bucketId = intent.getStringExtra(EXTRA_BUCKET_ID).orEmpty()
                if (appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID && bucketId.isNotEmpty()) {
                    val pending = goAsync()
                    notesWidgetExecutor.execute {
                        try {
                            RamNotesRepository.getInstance(appCtx).bindWidgetToBucket(appWidgetId, bucketId)
                            updateWidgetsForIds(appCtx, intArrayOf(appWidgetId))
                        } finally {
                            pending.finish()
                        }
                    }
                }
            }
        }
    }

    companion object {
        const val ACTION_LIST_ITEM_CLICK = "com.ramnotes.ram_notes.ACTION_LIST_ITEM_CLICK"
        const val ACTION_WIDGET_PINNED = "com.ramnotes.ram_notes.ACTION_WIDGET_PINNED"

        const val EXTRA_SUB_ACTION = "extra_sub_action"
        const val EXTRA_BUCKET_ID = "extra_bucket_id"
        const val EXTRA_TASK_ID = "extra_task_id"
        const val EXTRA_SUBTASK_ID = "extra_subtask_id"

        const val SUB_ACTION_TOGGLE_SUBNOTES = "toggle_subnotes"
        const val SUB_ACTION_TOGGLE_PIN = "toggle_pin"
        const val SUB_ACTION_EDIT_TASK = "edit_task"
        const val SUB_ACTION_DELETE_TASK = "delete_task"
        const val SUB_ACTION_TOGGLE_SUBTASK = "toggle_subtask"
        const val SUB_ACTION_OPEN_MD = "open_md"

        fun updateTaskListWidgets(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, RamNotesWidgetProvider::class.java)
            val ids = manager.getAppWidgetIds(component)
            if (ids.isNotEmpty()) {
                val state = RamNotesRepository.getInstance(context).loadState()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    for (id in ids) {
                        updateSingleWidget(context, manager, id, state)
                    }
                } else {
                    for (id in ids) {
                        partiallyUpdateWidgetHeader(context, manager, id, state)
                    }
                    notifyListDataChanged(manager, ids)
                }
            }
        }

        fun updateWidgetsForIds(context: Context, appWidgetIds: IntArray) {
            if (appWidgetIds.isEmpty()) return
            val manager = AppWidgetManager.getInstance(context)
            val state = RamNotesRepository.getInstance(context).loadState()
            for (id in appWidgetIds) {
                updateSingleWidget(context, manager, id, state)
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                notifyListDataChanged(manager, appWidgetIds)
            }
        }

        private fun buildOpenAppPendingIntent(
            context: Context,
            appWidgetId: Int,
            bucketId: String
        ): PendingIntent {
            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                data = Uri.parse("ramnotes://widget/$appWidgetId/open")
                putExtra(MainActivity.EXTRA_BUCKET_ID, bucketId)
            }
            return PendingIntent.getActivity(
                context,
                appWidgetId * 10 + 1,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun buildQuickAddPendingIntent(
            context: Context,
            appWidgetId: Int,
            bucketId: String
        ): PendingIntent {
            val quickAddIntent = Intent(context, QuickCaptureActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                data = Uri.parse("ramnotes://widget/$appWidgetId/add")
                putExtra(QuickCaptureActivity.EXTRA_BUCKET_ID, bucketId)
            }
            return PendingIntent.getActivity(
                context,
                appWidgetId * 10 + 2,
                quickAddIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun buildTimerPendingIntent(
            context: Context,
            appWidgetId: Int
        ): PendingIntent {
            val timerIntent = Intent(context, TimerSetterActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                data = Uri.parse("ramnotes://widget/$appWidgetId/timer")
            }
            return PendingIntent.getActivity(
                context,
                appWidgetId * 10 + 4,
                timerIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun buildOverduePendingIntent(
            context: Context,
            appWidgetId: Int,
            bucketId: String
        ): PendingIntent {
            val overdueIntent = OverdueTasksActivity.createIntent(context, bucketId).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                data = Uri.parse("ramnotes://widget/$appWidgetId/overdue/$bucketId")
            }
            return PendingIntent.getActivity(
                context,
                appWidgetId * 10 + 5,
                overdueIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun bindOverdueButtonAndEmptyState(
            context: Context,
            views: RemoteViews,
            appWidgetId: Int,
            bucket: TaskBucket,
            nowMs: Long
        ) {
            val activeCount = bucket.activeTasks(nowMs).size
            val overdueCount = bucket.overdueTasks(nowMs).size
            if (overdueCount > 0) {
                views.setInt(R.id.widget_btn_overdue, "setBackgroundResource", R.drawable.widget_pill_danger)
                views.setImageViewResource(R.id.widget_btn_overdue_icon, R.drawable.ic_overdue_danger)
                views.setViewVisibility(R.id.widget_btn_overdue_count, View.VISIBLE)
                views.setTextViewText(R.id.widget_btn_overdue_count, overdueCount.toString())
                views.setContentDescription(
                    R.id.widget_btn_overdue,
                    "Show $overdueCount overdue tasks in ${bucket.name}"
                )
            } else {
                views.setInt(R.id.widget_btn_overdue, "setBackgroundResource", R.drawable.widget_pill_muted)
                views.setImageViewResource(R.id.widget_btn_overdue_icon, R.drawable.ic_overdue_muted)
                views.setViewVisibility(R.id.widget_btn_overdue_count, View.GONE)
                views.setContentDescription(
                    R.id.widget_btn_overdue,
                    "No overdue tasks in ${bucket.name}"
                )
            }
            views.setOnClickPendingIntent(
                R.id.widget_btn_overdue,
                buildOverduePendingIntent(context, appWidgetId, bucket.id)
            )
            views.setTextViewText(
                R.id.widget_empty_view,
                if (activeCount == 0 && overdueCount > 0) {
                    "No upcoming tasks.\n$overdueCount overdue — tap bottom-left to view."
                } else {
                    "No tasks yet. Tap + to add a note."
                }
            )
        }

        private fun partiallyUpdateWidgetHeader(
            context: Context,
            manager: AppWidgetManager,
            appWidgetId: Int,
            state: HotState
        ) {
            val bucket = state.bucketForWidget(appWidgetId)
            val nowMs = System.currentTimeMillis()
            val views = RemoteViews(context.packageName, R.layout.widget_ram_notes)
            views.setTextViewText(R.id.widget_bucket_title, bucket.name)

            views.setOnClickPendingIntent(
                R.id.widget_btn_timer,
                buildTimerPendingIntent(context, appWidgetId)
            )
            val openAppPending = buildOpenAppPendingIntent(context, appWidgetId, bucket.id)
            views.setOnClickPendingIntent(R.id.widget_btn_open_app, openAppPending)
            views.setOnClickPendingIntent(
                R.id.widget_btn_add_task,
                buildQuickAddPendingIntent(context, appWidgetId, bucket.id)
            )
            bindOverdueButtonAndEmptyState(context, views, appWidgetId, bucket, nowMs)

            manager.partiallyUpdateAppWidget(appWidgetId, views)
        }

        private fun updateSingleWidget(
            context: Context,
            manager: AppWidgetManager,
            appWidgetId: Int,
            state: HotState
        ) {
            val bucket = state.bucketForWidget(appWidgetId)
            val nowMs = System.currentTimeMillis()
            val views = RemoteViews(context.packageName, R.layout.widget_ram_notes)

            views.setTextViewText(R.id.widget_bucket_title, bucket.name)

            views.setOnClickPendingIntent(
                R.id.widget_btn_timer,
                buildTimerPendingIntent(context, appWidgetId)
            )
            val openAppPending = buildOpenAppPendingIntent(context, appWidgetId, bucket.id)
            views.setOnClickPendingIntent(R.id.widget_btn_open_app, openAppPending)

            views.setOnClickPendingIntent(
                R.id.widget_btn_add_task,
                buildQuickAddPendingIntent(context, appWidgetId, bucket.id)
            )
            bindOverdueButtonAndEmptyState(context, views, appWidgetId, bucket, nowMs)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val rows = WidgetTaskRowBuilder.buildRows(bucket, nowMs)
                val itemsBuilder = RemoteViews.RemoteCollectionItems.Builder()
                    .setHasStableIds(false)
                    .setViewTypeCount(2)
                for (row in rows) {
                    itemsBuilder.addItem(
                        WidgetTaskRowBuilder.rowId(row),
                        WidgetTaskRowBuilder.buildRowView(context, bucket.id, row, nowMs)
                    )
                }
                views.setRemoteAdapter(R.id.widget_notes_list, itemsBuilder.build())
            } else {
                val serviceIntent = Intent(context, RamNotesWidgetService::class.java).apply {
                    putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                    data = Uri.parse(toUri(Intent.URI_INTENT_SCHEME))
                }
                bindRemoteAdapter(views, serviceIntent)
            }
            views.setEmptyView(R.id.widget_notes_list, R.id.widget_empty_view)

            val listClickTemplateIntent = Intent(context, RamNotesWidgetProvider::class.java).apply {
                action = ACTION_LIST_ITEM_CLICK
                component = ComponentName(context, RamNotesWidgetProvider::class.java)
                data = Uri.parse("ramnotes://widget/$appWidgetId/list")
            }
            val mutableFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
            val listClickTemplatePending = PendingIntent.getBroadcast(
                context,
                appWidgetId * 10 + 3,
                listClickTemplateIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag
            )
            views.setPendingIntentTemplate(R.id.widget_notes_list, listClickTemplatePending)

            manager.updateAppWidget(appWidgetId, views)
        }

        // RemoteViewsService + notifyAppWidgetViewDataChanged remain required for minSdk 26..30.
        @Suppress("DEPRECATION")
        private fun notifyListDataChanged(manager: AppWidgetManager, appWidgetIds: IntArray) {
            manager.notifyAppWidgetViewDataChanged(appWidgetIds, R.id.widget_notes_list)
        }

        @Suppress("DEPRECATION")
        private fun bindRemoteAdapter(views: RemoteViews, serviceIntent: Intent) {
            views.setRemoteAdapter(R.id.widget_notes_list, serviceIntent)
        }
    }
}
