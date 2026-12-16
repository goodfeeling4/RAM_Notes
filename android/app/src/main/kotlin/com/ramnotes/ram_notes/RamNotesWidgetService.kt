package com.ramnotes.ram_notes

import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import com.ramnotes.ram_notes.data.RamNotesRepository
import com.ramnotes.ram_notes.data.TaskNote

class RamNotesWidgetService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory {
        return TaskBucketRemoteViewsFactory(applicationContext)
    }
}

private class TaskBucketRemoteViewsFactory(
    private val context: Context
) : RemoteViewsService.RemoteViewsFactory {

    private var tasks: List<TaskNote> = emptyList()

    override fun onCreate() {
        tasks = RamNotesRepository.getInstance(context).loadState().orderedTasks
    }

    override fun onDataSetChanged() {
        tasks = RamNotesRepository.getInstance(context).loadState().orderedTasks
    }

    override fun onDestroy() {
        tasks = emptyList()
    }

    override fun getCount(): Int = tasks.size

    override fun getViewAt(position: Int): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_task_item)
        if (position !in tasks.indices) return views

        val task = tasks[position]
        val nowMs = System.currentTimeMillis()
        val level = task.deadlineColorLevel(nowMs)
        val useLightText = task.usesLightTextOnCard(nowMs)

        views.setInt(R.id.widget_item_root, "setBackgroundResource", BLUE_BG_DRAWABLES[level])

        val primaryColor = context.getColor(
            if (useLightText) R.color.widget_on_blue_primary else R.color.widget_text_primary
        )
        val secondaryColor = context.getColor(
            if (useLightText) R.color.widget_on_blue_secondary else R.color.widget_text_secondary
        )
        val timeColor = context.getColor(
            if (useLightText) R.color.widget_on_blue_primary else R.color.widget_accent
        )

        views.setTextViewText(R.id.widget_item_title, task.title)
        views.setTextColor(R.id.widget_item_title, primaryColor)

        views.setTextViewText(R.id.widget_item_take_time, task.formattedTakeTime())
        views.setTextColor(R.id.widget_item_take_time, timeColor)

        views.setTextViewText(R.id.widget_item_deadline, "· ${task.formattedDeadline(nowMs)}")
        views.setTextColor(R.id.widget_item_deadline, secondaryColor)

        // Sub-notes / description: shown ONLY when toggled visible via the show icon button
        if (task.hasSubNotes) {
            views.setViewVisibility(R.id.widget_item_toggle_subnotes, View.VISIBLE)
            val iconRes = when {
                task.isSubNotesVisible && useLightText -> R.drawable.ic_hide_notes_white
                task.isSubNotesVisible -> R.drawable.ic_hide_notes
                useLightText -> R.drawable.ic_show_notes_white
                else -> R.drawable.ic_show_notes
            }
            views.setImageViewResource(R.id.widget_item_toggle_subnotes, iconRes)

            if (task.isSubNotesVisible) {
                views.setViewVisibility(R.id.widget_item_subnotes, View.VISIBLE)
                views.setTextViewText(R.id.widget_item_subnotes, task.description)
                views.setTextColor(R.id.widget_item_subnotes, secondaryColor)
            } else {
                views.setViewVisibility(R.id.widget_item_subnotes, View.GONE)
            }

            val toggleFillIn = Intent().apply {
                putExtra(RamNotesWidgetProvider.EXTRA_SUB_ACTION, RamNotesWidgetProvider.SUB_ACTION_TOGGLE_SUBNOTES)
                putExtra(RamNotesWidgetProvider.EXTRA_TASK_ID, task.id)
            }
            views.setOnClickFillInIntent(R.id.widget_item_toggle_subnotes, toggleFillIn)
        } else {
            views.setViewVisibility(R.id.widget_item_toggle_subnotes, View.GONE)
            views.setViewVisibility(R.id.widget_item_subnotes, View.GONE)
        }

        views.setImageViewResource(
            R.id.widget_item_done,
            if (useLightText) R.drawable.ic_done_white else R.drawable.ic_done_dark
        )
        val doneFillIn = Intent().apply {
            putExtra(RamNotesWidgetProvider.EXTRA_SUB_ACTION, RamNotesWidgetProvider.SUB_ACTION_DELETE_TASK)
            putExtra(RamNotesWidgetProvider.EXTRA_TASK_ID, task.id)
        }
        views.setOnClickFillInIntent(R.id.widget_item_done, doneFillIn)

        val takeTimeFillIn = Intent().apply {
            putExtra(RamNotesWidgetProvider.EXTRA_SUB_ACTION, RamNotesWidgetProvider.SUB_ACTION_START_TASK_TIMER)
            putExtra(RamNotesWidgetProvider.EXTRA_TAKE_MINUTES, task.takeTimeMinutes)
        }
        views.setOnClickFillInIntent(R.id.widget_item_take_time, takeTimeFillIn)

        val openFillIn = Intent().apply {
            putExtra(RamNotesWidgetProvider.EXTRA_SUB_ACTION, RamNotesWidgetProvider.SUB_ACTION_OPEN_TASK)
            putExtra(RamNotesWidgetProvider.EXTRA_TASK_ID, task.id)
        }
        views.setOnClickFillInIntent(R.id.widget_item_text_tap, openFillIn)

        return views
    }

    override fun getLoadingView(): RemoteViews? = null

    override fun getViewTypeCount(): Int = 1

    override fun getItemId(position: Int): Long {
        return if (position in tasks.indices) tasks[position].id.hashCode().toLong() else position.toLong()
    }

    override fun hasStableIds(): Boolean = true

    companion object {
        private val BLUE_BG_DRAWABLES = intArrayOf(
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
