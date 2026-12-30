package com.ramnotes.ram_notes

import android.content.Context
import android.graphics.Paint
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.ramnotes.ram_notes.data.SubTask
import com.ramnotes.ram_notes.data.TaskNote

/**
 * Shared binder for in-app bucket task rows and subtask rows (`widget_task_item` and `widget_subtask_item`),
 * used by both [MainActivity] and [OverdueTasksActivity].
 */
internal object BucketTaskRowBinder {

    interface Callbacks {
        fun onToggleSubNotes(task: TaskNote)
        fun onOpenMarkdown(task: TaskNote, subTask: SubTask?)
        fun onTogglePin(task: TaskNote)
        fun onEditTask(task: TaskNote, subTask: SubTask?)
        fun onDeleteTask(task: TaskNote)
        fun onToggleSubTaskDone(parentTask: TaskNote, subTask: SubTask)
    }

    fun buildTaskRow(
        context: Context,
        inflater: LayoutInflater,
        parent: ViewGroup,
        task: TaskNote,
        nowMs: Long,
        bottomMarginPx: Int,
        callbacks: Callbacks
    ): View {
        val row = inflater.inflate(R.layout.widget_task_item, parent, false)
        val lp = (row.layoutParams as? LinearLayout.LayoutParams)
            ?: LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        lp.bottomMargin = bottomMarginPx
        row.layoutParams = lp

        val level = task.deadlineColorLevel(nowMs)
        val useDarkText = task.usesDarkTextOnCard(nowMs)
        row.setBackgroundResource(RamNotesWidgetService.BLUE_BG_DRAWABLES[level])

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

        val textTapArea = row.findViewById<View>(R.id.widget_item_text_tap)
        val titleView = row.findViewById<TextView>(R.id.widget_item_title)
        val metaRow = row.findViewById<View>(R.id.widget_item_meta_row)
        val takeTimeView = row.findViewById<TextView>(R.id.widget_item_take_time)
        val deadlineView = row.findViewById<TextView>(R.id.widget_item_deadline)
        val toggleBtn = row.findViewById<ImageView>(R.id.widget_item_toggle_subnotes)
        val mdBtn = row.findViewById<ImageView>(R.id.widget_item_md)
        val pinBtn = row.findViewById<ImageView>(R.id.widget_item_pin)
        val editBtn = row.findViewById<ImageView>(R.id.widget_item_edit)
        val doneBtn = row.findViewById<ImageView>(R.id.widget_item_done)
        val subnotesView = row.findViewById<TextView>(R.id.widget_item_subnotes)

        titleView.text = task.title
        titleView.setTextColor(titleColor)

        if (task.hasTakeTime) {
            takeTimeView.visibility = View.VISIBLE
            takeTimeView.text = task.formattedTakeTime()
            takeTimeView.setTextColor(timeColor)
        } else {
            takeTimeView.visibility = View.GONE
        }

        if (task.hasDeadline) {
            deadlineView.visibility = View.VISIBLE
            deadlineView.text = if (task.hasTakeTime) {
                "· ${task.formattedDeadline(nowMs)}"
            } else {
                task.formattedDeadline(nowMs)
            }
            deadlineView.setTextColor(secondaryColor)
        } else {
            deadlineView.visibility = View.GONE
        }

        metaRow.visibility = if (task.hasTakeTime || task.hasDeadline) View.VISIBLE else View.GONE

        if (task.hasSubNotes) {
            toggleBtn.visibility = View.VISIBLE
            toggleBtn.setImageResource(
                when {
                    task.isSubNotesVisible && useDarkText -> R.drawable.ic_hide_notes_on_white
                    task.isSubNotesVisible -> R.drawable.ic_hide_notes
                    useDarkText -> R.drawable.ic_show_notes_on_white
                    else -> R.drawable.ic_show_notes
                }
            )
            toggleBtn.setOnClickListener { callbacks.onToggleSubNotes(task) }

            if (task.isSubNotesVisible && task.description.isNotBlank()) {
                subnotesView.visibility = View.VISIBLE
                subnotesView.text = task.description
                subnotesView.setTextColor(secondaryColor)
            } else {
                subnotesView.visibility = View.GONE
            }
        } else {
            toggleBtn.visibility = View.GONE
            subnotesView.visibility = View.GONE
        }

        mdBtn.visibility = View.VISIBLE
        mdBtn.setImageResource(
            when {
                task.hasMarkdown && useDarkText -> R.drawable.ic_markdown_linked_on_white
                task.hasMarkdown -> R.drawable.ic_markdown_linked
                useDarkText -> R.drawable.ic_markdown_on_white
                else -> R.drawable.ic_markdown
            }
        )
        mdBtn.contentDescription = if (task.hasMarkdown) "Open linked .md note" else "Create or link .md note"
        mdBtn.setOnClickListener { callbacks.onOpenMarkdown(task, null) }

        pinBtn.visibility = View.VISIBLE
        pinBtn.setImageResource(
            when {
                task.isPinned && useDarkText -> R.drawable.ic_pin_on_on_white
                task.isPinned -> R.drawable.ic_pin_on
                useDarkText -> R.drawable.ic_pin_off_on_white
                else -> R.drawable.ic_pin_off
            }
        )
        pinBtn.contentDescription = if (task.isPinned) "Unpin task" else "Pin task"
        pinBtn.setOnClickListener { callbacks.onTogglePin(task) }

        editBtn.visibility = View.GONE
        editBtn.setOnClickListener(null)
        textTapArea.setOnClickListener { callbacks.onEditTask(task, null) }

        if (task.isPinned) {
            doneBtn.visibility = View.GONE
            doneBtn.setOnClickListener(null)
        } else {
            doneBtn.visibility = View.VISIBLE
            doneBtn.setImageResource(if (useDarkText) R.drawable.ic_done_on_white else R.drawable.ic_done_dark)
            doneBtn.setOnClickListener { callbacks.onDeleteTask(task) }
        }

        val dp = context.resources.displayMetrics.density
        val actionSizePx = (42 * dp).toInt()
        val actionPadPx = (9 * dp).toInt()
        for (btn in listOf(toggleBtn, mdBtn, pinBtn, doneBtn)) {
            val btnLp = btn.layoutParams
            if (btnLp != null) {
                btnLp.width = actionSizePx
                btnLp.height = actionSizePx
                btn.layoutParams = btnLp
            }
            btn.setPadding(actionPadPx, actionPadPx, actionPadPx, actionPadPx)
        }

        return row
    }

    fun buildSubTaskRow(
        context: Context,
        inflater: LayoutInflater,
        parent: ViewGroup,
        parentTask: TaskNote,
        subTask: SubTask,
        nowMs: Long,
        bottomMarginPx: Int,
        callbacks: Callbacks
    ): View {
        val row = inflater.inflate(R.layout.widget_subtask_item, parent, false)
        val lp = (row.layoutParams as? LinearLayout.LayoutParams)
            ?: LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        lp.bottomMargin = bottomMarginPx
        row.layoutParams = lp

        val level = parentTask.deadlineColorLevel(nowMs)
        val useDarkText = parentTask.usesDarkTextOnCard(nowMs)
        row.setBackgroundResource(RamNotesWidgetService.BLUE_BG_DRAWABLES[level])

        val toggleTap = row.findViewById<View>(R.id.widget_subtask_toggle_tap)
        val checkbox = row.findViewById<ImageView>(R.id.widget_subtask_checkbox)
        val titleView = row.findViewById<TextView>(R.id.widget_subtask_title)
        val timeView = row.findViewById<TextView>(R.id.widget_subtask_time)
        val mdBtn = row.findViewById<ImageView>(R.id.widget_subtask_md)
        val editBtn = row.findViewById<ImageView>(R.id.widget_subtask_edit)

        val checkboxRes = when {
            subTask.done && useDarkText -> R.drawable.ic_checkbox_on_on_white
            subTask.done -> R.drawable.ic_checkbox_on
            useDarkText -> R.drawable.ic_checkbox_off_on_white
            else -> R.drawable.ic_checkbox_off
        }
        checkbox.setImageResource(checkboxRes)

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

        titleView.text = subTask.title
        titleView.setTextColor(titleColor)
        titleView.paintFlags = if (subTask.done) {
            Paint.ANTI_ALIAS_FLAG or Paint.STRIKE_THRU_TEXT_FLAG
        } else {
            Paint.ANTI_ALIAS_FLAG
        }

        if (subTask.hasTakeTime) {
            timeView.visibility = View.VISIBLE
            timeView.text = subTask.formattedTakeTime()
            timeView.setTextColor(timeColor)
        } else {
            timeView.visibility = View.GONE
        }

        toggleTap.setOnClickListener { callbacks.onToggleSubTaskDone(parentTask, subTask) }

        mdBtn.visibility = View.VISIBLE
        mdBtn.setImageResource(
            when {
                subTask.hasMarkdown && useDarkText -> R.drawable.ic_markdown_linked_on_white
                subTask.hasMarkdown -> R.drawable.ic_markdown_linked
                useDarkText -> R.drawable.ic_markdown_on_white
                else -> R.drawable.ic_markdown
            }
        )
        mdBtn.contentDescription = if (subTask.hasMarkdown) "Open linked .md note" else "Create or link .md note"
        mdBtn.setOnClickListener { callbacks.onOpenMarkdown(parentTask, subTask) }

        editBtn.visibility = View.VISIBLE
        editBtn.setImageResource(if (useDarkText) R.drawable.ic_edit_on_white else R.drawable.ic_edit)
        editBtn.setOnClickListener { callbacks.onEditTask(parentTask, subTask) }

        val dp = context.resources.displayMetrics.density
        val subActionSizePx = (42 * dp).toInt()
        val subActionPadPx = (9 * dp).toInt()
        for (btn in listOf(mdBtn, editBtn)) {
            val btnLp = btn.layoutParams
            if (btnLp != null) {
                btnLp.width = subActionSizePx
                btnLp.height = subActionSizePx
                btn.layoutParams = btnLp
            }
            btn.setPadding(subActionPadPx, subActionPadPx, subActionPadPx, subActionPadPx)
        }

        return row
    }
}
