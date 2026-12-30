package com.ramnotes.ram_notes

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.graphics.Paint
import android.view.View
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import com.ramnotes.ram_notes.data.RamNotesRepository
import com.ramnotes.ram_notes.data.SubTask
import com.ramnotes.ram_notes.data.TaskBucket
import com.ramnotes.ram_notes.data.TaskNote

class RamNotesWidgetService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory {
        val appWidgetId = intent.getIntExtra(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID
        )
        return TaskBucketRemoteViewsFactory(applicationContext, appWidgetId)
    }

    companion object {
        val BLUE_BG_DRAWABLES = intArrayOf(
            R.drawable.widget_blue_00,
            R.drawable.widget_blue_01,
            R.drawable.widget_blue_02,
            R.drawable.widget_blue_03,
            R.drawable.widget_blue_04,
            R.drawable.widget_blue_05,
            R.drawable.widget_blue_06,
            R.drawable.widget_blue_07,
            R.drawable.widget_blue_08,
            R.drawable.widget_blue_09,
            R.drawable.widget_blue_10
        )
    }
}

internal sealed class WidgetBucketRow {
    data class MainTaskRow(val task: TaskNote) : WidgetBucketRow()
    data class SubTaskRow(val parent: TaskNote, val subTask: SubTask) : WidgetBucketRow()
}

/**
 * Shared builder for home-screen widget task and subtask rows used by both
 * [RamNotesWidgetProvider] (`RemoteCollectionItems` on API 31+) and [RamNotesWidgetService] (API 26..30).
 */
internal object WidgetTaskRowBuilder {

    fun buildRows(bucket: TaskBucket, nowMs: Long = System.currentTimeMillis()): List<WidgetBucketRow> {
        val rows = mutableListOf<WidgetBucketRow>()
        for (task in bucket.activeTasks(nowMs)) {
            rows.add(WidgetBucketRow.MainTaskRow(task))
            if (task.isSubNotesVisible) {
                for (sub in task.orderedSubTasks) {
                    rows.add(WidgetBucketRow.SubTaskRow(task, sub))
                }
            }
        }
        return rows
    }

    fun rowId(row: WidgetBucketRow): Long {
        return when (row) {
            is WidgetBucketRow.MainTaskRow -> row.task.id.hashCode().toLong()
            is WidgetBucketRow.SubTaskRow ->
                ("${row.parent.id}::${row.subTask.id}").hashCode().toLong() or (1L shl 32)
        }
    }

    fun buildRowView(
        context: Context,
        bucketId: String,
        row: WidgetBucketRow,
        nowMs: Long
    ): RemoteViews {
        return when (row) {
            is WidgetBucketRow.MainTaskRow -> buildMainTaskView(context, bucketId, row.task, nowMs)
            is WidgetBucketRow.SubTaskRow -> buildSubTaskView(context, bucketId, row.parent, row.subTask, nowMs)
        }
    }

    private fun buildMainTaskView(
        context: Context,
        currentBucketId: String,
        task: TaskNote,
        nowMs: Long
    ): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_task_item)
        val level = task.deadlineColorLevel(nowMs)
        val useDarkText = task.usesDarkTextOnCard(nowMs)

        views.setInt(
            R.id.widget_item_root,
            "setBackgroundResource",
            RamNotesWidgetService.BLUE_BG_DRAWABLES[level]
        )

        val titleColor = context.getColor(
            when {
                task.isImportant && useDarkText -> R.color.important_text_on_white
                task.isImportant -> R.color.important_text
                useDarkText -> R.color.widget_on_white_primary
                else -> R.color.widget_text_primary
            }
        )
        val secondaryColor = context.getColor(
            if (useDarkText) R.color.widget_on_white_secondary else R.color.widget_text_secondary
        )
        val timeColor = context.getColor(
            if (useDarkText) R.color.widget_on_white_accent else R.color.widget_accent
        )

        views.setTextViewText(R.id.widget_item_title, task.title)
        views.setTextColor(R.id.widget_item_title, titleColor)

        if (task.hasTakeTime) {
            views.setViewVisibility(R.id.widget_item_take_time, View.VISIBLE)
            views.setTextViewText(R.id.widget_item_take_time, task.formattedTakeTime())
            views.setTextColor(R.id.widget_item_take_time, timeColor)
        } else {
            views.setViewVisibility(R.id.widget_item_take_time, View.GONE)
        }

        if (task.hasDeadline) {
            views.setViewVisibility(R.id.widget_item_deadline, View.VISIBLE)
            views.setTextViewText(
                R.id.widget_item_deadline,
                if (task.hasTakeTime) "· ${task.formattedDeadline(nowMs)}" else task.formattedDeadline(nowMs)
            )
            views.setTextColor(R.id.widget_item_deadline, secondaryColor)
        } else {
            views.setViewVisibility(R.id.widget_item_deadline, View.GONE)
        }

        views.setViewVisibility(
            R.id.widget_item_meta_row,
            if (task.hasTakeTime || task.hasDeadline) View.VISIBLE else View.GONE
        )

        views.setViewVisibility(R.id.widget_item_edit, View.GONE)
        views.setViewVisibility(R.id.widget_item_md, View.VISIBLE)
        views.setImageViewResource(
            R.id.widget_item_md,
            when {
                task.hasMarkdown && useDarkText -> R.drawable.ic_markdown_linked_on_white
                task.hasMarkdown -> R.drawable.ic_markdown_linked
                useDarkText -> R.drawable.ic_markdown_on_white
                else -> R.drawable.ic_markdown
            }
        )
        val mdFillIn = Intent().apply {
            putExtra(RamNotesWidgetProvider.EXTRA_SUB_ACTION, RamNotesWidgetProvider.SUB_ACTION_OPEN_MD)
            putExtra(RamNotesWidgetProvider.EXTRA_BUCKET_ID, currentBucketId)
            putExtra(RamNotesWidgetProvider.EXTRA_TASK_ID, task.id)
        }
        views.setOnClickFillInIntent(R.id.widget_item_md, mdFillIn)

        views.setViewVisibility(R.id.widget_item_pin, View.VISIBLE)
        views.setImageViewResource(
            R.id.widget_item_pin,
            when {
                task.isPinned && useDarkText -> R.drawable.ic_pin_on_on_white
                task.isPinned -> R.drawable.ic_pin_on
                useDarkText -> R.drawable.ic_pin_off_on_white
                else -> R.drawable.ic_pin_off
            }
        )
        views.setContentDescription(
            R.id.widget_item_pin,
            if (task.isPinned) "Unpin task" else "Pin task"
        )
        val pinFillIn = Intent().apply {
            putExtra(RamNotesWidgetProvider.EXTRA_SUB_ACTION, RamNotesWidgetProvider.SUB_ACTION_TOGGLE_PIN)
            putExtra(RamNotesWidgetProvider.EXTRA_BUCKET_ID, currentBucketId)
            putExtra(RamNotesWidgetProvider.EXTRA_TASK_ID, task.id)
        }
        views.setOnClickFillInIntent(R.id.widget_item_pin, pinFillIn)

        val editFillIn = Intent().apply {
            putExtra(RamNotesWidgetProvider.EXTRA_SUB_ACTION, RamNotesWidgetProvider.SUB_ACTION_EDIT_TASK)
            putExtra(RamNotesWidgetProvider.EXTRA_BUCKET_ID, currentBucketId)
            putExtra(RamNotesWidgetProvider.EXTRA_TASK_ID, task.id)
        }
        views.setOnClickFillInIntent(R.id.widget_item_text_tap, editFillIn)

        if (task.hasSubNotes) {
            views.setViewVisibility(R.id.widget_item_toggle_subnotes, View.VISIBLE)
            val iconRes = when {
                task.isSubNotesVisible && useDarkText -> R.drawable.ic_hide_notes_on_white
                task.isSubNotesVisible -> R.drawable.ic_hide_notes
                useDarkText -> R.drawable.ic_show_notes_on_white
                else -> R.drawable.ic_show_notes
            }
            views.setImageViewResource(R.id.widget_item_toggle_subnotes, iconRes)

            if (task.isSubNotesVisible && task.description.isNotBlank()) {
                views.setViewVisibility(R.id.widget_item_subnotes, View.VISIBLE)
                views.setTextViewText(R.id.widget_item_subnotes, task.description)
                views.setTextColor(R.id.widget_item_subnotes, secondaryColor)
                views.setOnClickFillInIntent(R.id.widget_item_subnotes, editFillIn)
            } else {
                views.setViewVisibility(R.id.widget_item_subnotes, View.GONE)
            }

            val toggleFillIn = Intent().apply {
                putExtra(RamNotesWidgetProvider.EXTRA_SUB_ACTION, RamNotesWidgetProvider.SUB_ACTION_TOGGLE_SUBNOTES)
                putExtra(RamNotesWidgetProvider.EXTRA_BUCKET_ID, currentBucketId)
                putExtra(RamNotesWidgetProvider.EXTRA_TASK_ID, task.id)
            }
            views.setOnClickFillInIntent(R.id.widget_item_toggle_subnotes, toggleFillIn)
        } else {
            views.setViewVisibility(R.id.widget_item_toggle_subnotes, View.GONE)
            views.setViewVisibility(R.id.widget_item_subnotes, View.GONE)
        }

        if (task.isPinned) {
            views.setViewVisibility(R.id.widget_item_done, View.GONE)
        } else {
            views.setViewVisibility(R.id.widget_item_done, View.VISIBLE)
            views.setImageViewResource(
                R.id.widget_item_done,
                if (useDarkText) R.drawable.ic_done_on_white else R.drawable.ic_done_dark
            )
            val doneFillIn = Intent().apply {
                putExtra(RamNotesWidgetProvider.EXTRA_SUB_ACTION, RamNotesWidgetProvider.SUB_ACTION_DELETE_TASK)
                putExtra(RamNotesWidgetProvider.EXTRA_BUCKET_ID, currentBucketId)
                putExtra(RamNotesWidgetProvider.EXTRA_TASK_ID, task.id)
            }
            views.setOnClickFillInIntent(R.id.widget_item_done, doneFillIn)
        }

        return views
    }

    private fun buildSubTaskView(
        context: Context,
        currentBucketId: String,
        parent: TaskNote,
        subTask: SubTask,
        nowMs: Long
    ): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_subtask_item)
        val level = parent.deadlineColorLevel(nowMs)
        val useDarkText = parent.usesDarkTextOnCard(nowMs)

        // Subtask has no independent deadline; its white intensity depends on the main task.
        views.setInt(
            R.id.widget_subtask_row,
            "setBackgroundResource",
            RamNotesWidgetService.BLUE_BG_DRAWABLES[level]
        )

        val checkboxRes = when {
            subTask.done && useDarkText -> R.drawable.ic_checkbox_on_on_white
            subTask.done -> R.drawable.ic_checkbox_on
            useDarkText -> R.drawable.ic_checkbox_off_on_white
            else -> R.drawable.ic_checkbox_off
        }
        views.setImageViewResource(R.id.widget_subtask_checkbox, checkboxRes)

        val titleColor = context.getColor(
            when {
                subTask.done && useDarkText -> R.color.widget_checked_on_white
                subTask.done -> R.color.widget_checked_dim
                useDarkText -> R.color.widget_on_white_primary
                else -> R.color.widget_text_primary
            }
        )
        val timeColor = context.getColor(
            when {
                subTask.done && useDarkText -> R.color.widget_checked_on_white
                subTask.done -> R.color.widget_checked_dim
                useDarkText -> R.color.widget_on_white_accent
                else -> R.color.widget_accent
            }
        )

        views.setTextViewText(R.id.widget_subtask_title, subTask.title)
        views.setTextColor(R.id.widget_subtask_title, titleColor)
        views.setInt(
            R.id.widget_subtask_title,
            "setPaintFlags",
            if (subTask.done) {
                Paint.ANTI_ALIAS_FLAG or Paint.STRIKE_THRU_TEXT_FLAG
            } else {
                Paint.ANTI_ALIAS_FLAG
            }
        )

        if (subTask.hasTakeTime) {
            views.setViewVisibility(R.id.widget_subtask_time, View.VISIBLE)
            views.setTextViewText(R.id.widget_subtask_time, subTask.formattedTakeTime())
            views.setTextColor(R.id.widget_subtask_time, timeColor)
        } else {
            views.setViewVisibility(R.id.widget_subtask_time, View.GONE)
        }

        val toggleSubTaskFillIn = Intent().apply {
            putExtra(RamNotesWidgetProvider.EXTRA_SUB_ACTION, RamNotesWidgetProvider.SUB_ACTION_TOGGLE_SUBTASK)
            putExtra(RamNotesWidgetProvider.EXTRA_BUCKET_ID, currentBucketId)
            putExtra(RamNotesWidgetProvider.EXTRA_TASK_ID, parent.id)
            putExtra(RamNotesWidgetProvider.EXTRA_SUBTASK_ID, subTask.id)
        }
        views.setOnClickFillInIntent(R.id.widget_subtask_toggle_tap, toggleSubTaskFillIn)

        views.setViewVisibility(R.id.widget_subtask_md, View.VISIBLE)
        views.setImageViewResource(
            R.id.widget_subtask_md,
            when {
                subTask.hasMarkdown && useDarkText -> R.drawable.ic_markdown_linked_on_white
                subTask.hasMarkdown -> R.drawable.ic_markdown_linked
                useDarkText -> R.drawable.ic_markdown_on_white
                else -> R.drawable.ic_markdown
            }
        )
        val mdSubFillIn = Intent().apply {
            putExtra(RamNotesWidgetProvider.EXTRA_SUB_ACTION, RamNotesWidgetProvider.SUB_ACTION_OPEN_MD)
            putExtra(RamNotesWidgetProvider.EXTRA_BUCKET_ID, currentBucketId)
            putExtra(RamNotesWidgetProvider.EXTRA_TASK_ID, parent.id)
            putExtra(RamNotesWidgetProvider.EXTRA_SUBTASK_ID, subTask.id)
        }
        views.setOnClickFillInIntent(R.id.widget_subtask_md, mdSubFillIn)

        views.setViewVisibility(R.id.widget_subtask_edit, View.VISIBLE)
        views.setImageViewResource(
            R.id.widget_subtask_edit,
            if (useDarkText) R.drawable.ic_edit_on_white else R.drawable.ic_edit
        )
        val editSubTaskFillIn = Intent().apply {
            putExtra(RamNotesWidgetProvider.EXTRA_SUB_ACTION, RamNotesWidgetProvider.SUB_ACTION_EDIT_TASK)
            putExtra(RamNotesWidgetProvider.EXTRA_BUCKET_ID, currentBucketId)
            putExtra(RamNotesWidgetProvider.EXTRA_TASK_ID, parent.id)
            putExtra(RamNotesWidgetProvider.EXTRA_SUBTASK_ID, subTask.id)
        }
        views.setOnClickFillInIntent(R.id.widget_subtask_edit, editSubTaskFillIn)

        return views
    }
}

private class TaskBucketRemoteViewsFactory(
    private val context: Context,
    private val appWidgetId: Int
) : RemoteViewsService.RemoteViewsFactory {

    private var currentBucketId: String = ""
    private var rows: List<WidgetBucketRow> = emptyList()

    override fun onCreate() {
        reloadRows()
    }

    override fun onDataSetChanged() {
        reloadRows()
    }

    private fun reloadRows() {
        val state = RamNotesRepository.getInstance(context).loadState()
        val bucket = state.bucketForWidget(appWidgetId)
        currentBucketId = bucket.id
        rows = WidgetTaskRowBuilder.buildRows(bucket, System.currentTimeMillis())
    }

    override fun onDestroy() {
        rows = emptyList()
    }

    override fun getCount(): Int = rows.size

    override fun getViewAt(position: Int): RemoteViews {
        if (position !in rows.indices) {
            return RemoteViews(context.packageName, R.layout.widget_task_item)
        }
        return WidgetTaskRowBuilder.buildRowView(
            context = context,
            bucketId = currentBucketId,
            row = rows[position],
            nowMs = System.currentTimeMillis()
        )
    }

    override fun getLoadingView(): RemoteViews? = null

    override fun getViewTypeCount(): Int = 2

    override fun getItemId(position: Int): Long {
        if (position !in rows.indices) return position.toLong()
        return WidgetTaskRowBuilder.rowId(rows[position])
    }

    // Returning false prevents ListView/RemoteViewsAdapter from reusing stale item views
    // when pin or sub-notes visibility changes on an existing task.
    override fun hasStableIds(): Boolean = false
}
