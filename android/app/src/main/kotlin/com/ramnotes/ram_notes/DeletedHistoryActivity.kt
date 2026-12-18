package com.ramnotes.ram_notes

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Paint
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.WindowInsets
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.ramnotes.ram_notes.data.DeletedBucketGroup
import com.ramnotes.ram_notes.data.DeletedTaskEntry
import com.ramnotes.ram_notes.data.HotState
import com.ramnotes.ram_notes.data.RamNotesRepository
import com.ramnotes.ram_notes.data.SubTask
import com.ramnotes.ram_notes.data.TaskNote

/**
 * Displays 30-day deleted task history separated by bucket, reusing the exact
 * task bucket widget card and task row layouts for one-tap recovery.
 */
class DeletedHistoryActivity : Activity() {

    private lateinit var repo: RamNotesRepository
    private lateinit var currentState: HotState
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var emptyView: TextView
    private lateinit var scrollView: ScrollView
    private lateinit var bucketsContainer: LinearLayout
    private lateinit var clearAllBtn: TextView

    private val stateListener: (HotState) -> Unit = { newState ->
        mainHandler.post {
            if (!isDestroyed) {
                currentState = newState
                renderHistory(newState)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repo = RamNotesRepository.getInstance(applicationContext)
        currentState = repo.pruneExpiredDeletedHistory()

        setContentView(R.layout.activity_deleted_history)

        val root = findViewById<View>(R.id.history_root)
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(
                    insets.systemWindowInsetLeft,
                    insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight,
                    insets.systemWindowInsetBottom
                )
            }
            insets
        }

        emptyView = findViewById(R.id.history_empty_view)
        scrollView = findViewById(R.id.history_scroll_view)
        bucketsContainer = findViewById(R.id.history_buckets_container)
        clearAllBtn = findViewById(R.id.btn_clear_all_history)

        findViewById<View>(R.id.btn_history_back).setOnClickListener {
            finish()
        }

        clearAllBtn.setOnClickListener {
            confirmClearAllHistory()
        }

        renderHistory(currentState)
    }

    override fun onStart() {
        super.onStart()
        repo.addListener(stateListener)
        currentState = repo.pruneExpiredDeletedHistory()
        renderHistory(currentState)
    }

    override fun onStop() {
        super.onStop()
        repo.removeListener(stateListener)
    }

    private fun renderHistory(state: HotState) {
        val nowMs = System.currentTimeMillis()
        val groups = state.deletedBucketGroups(nowMs)

        bucketsContainer.removeAllViews()

        if (groups.isEmpty()) {
            emptyView.visibility = View.VISIBLE
            scrollView.visibility = View.GONE
            clearAllBtn.visibility = View.GONE
            return
        }

        emptyView.visibility = View.GONE
        scrollView.visibility = View.VISIBLE
        clearAllBtn.visibility = View.VISIBLE

        val inflater = LayoutInflater.from(this)
        val dp = resources.displayMetrics.density

        for (group in groups) {
            val card = buildHistoryBucketCard(inflater, group, nowMs, dp)
            bucketsContainer.addView(card)
        }
    }

    private fun buildHistoryBucketCard(
        inflater: LayoutInflater,
        group: DeletedBucketGroup,
        nowMs: Long,
        dp: Float
    ): View {
        val card = inflater.inflate(R.layout.item_task_bucket, bucketsContainer, false)

        val pinWidgetBtn = card.findViewById<ImageButton>(R.id.btn_bucket_pin_widget)
        val deleteBucketBtn = card.findViewById<ImageButton>(R.id.btn_bucket_delete)
        val titleText = card.findViewById<TextView>(R.id.bucket_title_text)
        val titleEditIcon = card.findViewById<View>(R.id.bucket_title_edit_icon)
        val emptyBucketView = card.findViewById<View>(R.id.bucket_empty_view)
        val tasksContainer = card.findViewById<LinearLayout>(R.id.bucket_tasks_container)
        val addTaskBtn = card.findViewById<View>(R.id.btn_bucket_add_task)

        pinWidgetBtn.visibility = View.GONE
        titleEditIcon.visibility = View.GONE
        addTaskBtn.visibility = View.GONE
        emptyBucketView.visibility = View.GONE

        titleText.text = group.bucketName

        deleteBucketBtn.visibility = View.VISIBLE
        deleteBucketBtn.contentDescription = "Clear deleted tasks in ${group.bucketName}"
        deleteBucketBtn.setOnClickListener {
            confirmClearBucketHistory(group)
        }

        tasksContainer.setPadding(0, 0, 0, (4 * dp).toInt())
        tasksContainer.removeAllViews()

        val rowSpacingPx = (6 * dp).toInt()
        for (entry in group.entries) {
            val taskRow = buildHistoryTaskRow(inflater, group, entry, nowMs, rowSpacingPx)
            tasksContainer.addView(taskRow)

            if (entry.task.isSubNotesVisible) {
                for (sub in entry.task.orderedSubTasks) {
                    val subRow = buildHistorySubTaskRow(inflater, entry.task, sub, nowMs, rowSpacingPx)
                    tasksContainer.addView(subRow)
                }
            }
        }

        return card
    }

    private fun buildHistoryTaskRow(
        inflater: LayoutInflater,
        group: DeletedBucketGroup,
        entry: DeletedTaskEntry,
        nowMs: Long,
        bottomMarginPx: Int
    ): View {
        val task = entry.task
        val row = inflater.inflate(R.layout.widget_task_item, bucketsContainer, false)
        val lp = (row.layoutParams as? LinearLayout.LayoutParams)
            ?: LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        lp.bottomMargin = bottomMarginPx
        row.layoutParams = lp

        val level = task.deadlineColorLevel(nowMs)
        val useLightText = task.usesLightTextOnCard(nowMs)
        row.setBackgroundResource(RamNotesWidgetService.BLUE_BG_DRAWABLES[level])

        val primaryColor = getColor(
            if (useLightText) R.color.widget_on_blue_primary else R.color.widget_text_primary
        )
        val secondaryColor = getColor(
            if (useLightText) R.color.widget_on_blue_secondary else R.color.widget_text_secondary
        )
        val timeColor = getColor(
            if (useLightText) R.color.widget_on_blue_primary else R.color.widget_accent
        )

        val textTapArea = row.findViewById<View>(R.id.widget_item_text_tap)
        val titleView = row.findViewById<TextView>(R.id.widget_item_title)
        val takeTimeView = row.findViewById<TextView>(R.id.widget_item_take_time)
        val deadlineView = row.findViewById<TextView>(R.id.widget_item_deadline)
        val toggleBtn = row.findViewById<ImageView>(R.id.widget_item_toggle_subnotes)
        val editBtn = row.findViewById<ImageView>(R.id.widget_item_edit)
        val restoreBtn = row.findViewById<ImageView>(R.id.widget_item_done)
        val subnotesView = row.findViewById<TextView>(R.id.widget_item_subnotes)
        val importantDot = row.findViewById<ImageView>(R.id.widget_item_important_dot)

        importantDot.visibility = if (task.isImportant) View.VISIBLE else View.GONE

        titleView.text = task.title
        titleView.setTextColor(primaryColor)

        takeTimeView.text = task.formattedTakeTime()
        takeTimeView.setTextColor(timeColor)

        deadlineView.text = "· ${entry.formattedDeletedMeta(nowMs)}"
        deadlineView.setTextColor(secondaryColor)

        if (task.hasSubNotes) {
            toggleBtn.visibility = View.VISIBLE
            toggleBtn.setImageResource(
                when {
                    task.isSubNotesVisible && useLightText -> R.drawable.ic_hide_notes_white
                    task.isSubNotesVisible -> R.drawable.ic_hide_notes
                    useLightText -> R.drawable.ic_show_notes_white
                    else -> R.drawable.ic_show_notes
                }
            )
            toggleBtn.setOnClickListener {
                currentState = repo.toggleDeletedTaskSubNotes(task.id)
                renderHistory(currentState)
            }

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

        editBtn.visibility = View.VISIBLE
        editBtn.setImageResource(R.drawable.ic_close)
        editBtn.setColorFilter(secondaryColor)
        editBtn.contentDescription = "Delete permanently"
        editBtn.setOnClickListener {
            confirmPermanentDelete(entry)
        }

        restoreBtn.setImageResource(R.drawable.ic_replay)
        restoreBtn.setColorFilter(primaryColor)
        restoreBtn.contentDescription = "Restore task"
        restoreBtn.setOnClickListener {
            restoreTask(group, entry)
        }

        textTapArea.setOnClickListener {
            showHistoryItemDialog(group, entry, nowMs)
        }

        return row
    }

    private fun buildHistorySubTaskRow(
        inflater: LayoutInflater,
        parentTask: TaskNote,
        subTask: SubTask,
        nowMs: Long,
        bottomMarginPx: Int
    ): View {
        val row = inflater.inflate(R.layout.widget_subtask_item, bucketsContainer, false)
        val lp = (row.layoutParams as? LinearLayout.LayoutParams)
            ?: LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        lp.bottomMargin = bottomMarginPx
        row.layoutParams = lp

        val level = parentTask.deadlineColorLevel(nowMs)
        val useLightText = parentTask.usesLightTextOnCard(nowMs)
        row.setBackgroundResource(RamNotesWidgetService.BLUE_BG_DRAWABLES[level])

        val checkbox = row.findViewById<ImageView>(R.id.widget_subtask_checkbox)
        val titleView = row.findViewById<TextView>(R.id.widget_subtask_title)
        val timeView = row.findViewById<TextView>(R.id.widget_subtask_time)

        val checkboxRes = when {
            subTask.done && useLightText -> R.drawable.ic_checkbox_on_white
            subTask.done -> R.drawable.ic_checkbox_on
            useLightText -> R.drawable.ic_checkbox_off_white
            else -> R.drawable.ic_checkbox_off
        }
        checkbox.setImageResource(checkboxRes)

        val titleColor = getColor(
            when {
                subTask.done && useLightText -> R.color.widget_checked_on_blue
                subTask.done -> R.color.widget_checked_dim
                useLightText -> R.color.widget_on_blue_primary
                else -> R.color.widget_text_primary
            }
        )
        val timeColor = getColor(
            when {
                subTask.done && useLightText -> R.color.widget_checked_on_blue
                subTask.done -> R.color.widget_checked_dim
                useLightText -> R.color.widget_on_blue_secondary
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

        timeView.text = subTask.formattedTakeTime()
        timeView.setTextColor(timeColor)

        return row
    }

    private fun confirmPermanentDelete(entry: DeletedTaskEntry) {
        AlertDialog.Builder(this)
            .setTitle("Delete permanently?")
            .setMessage("Remove \"${entry.task.title}\" forever? It will not be recoverable.")
            .setPositiveButton("Delete Forever") { _, _ ->
                currentState = repo.permanentlyDeleteHistoryTask(entry.task.id)
                renderHistory(currentState)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun restoreTask(group: DeletedBucketGroup, entry: DeletedTaskEntry) {
        currentState = repo.restoreDeletedTask(entry.task.id)
        renderHistory(currentState)
        Toast.makeText(
            this,
            "Restored \"${entry.task.title}\" to ${group.bucketName}",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showHistoryItemDialog(
        group: DeletedBucketGroup,
        entry: DeletedTaskEntry,
        nowMs: Long
    ) {
        val task = entry.task
        val details = buildString {
            append("Bucket: ${group.bucketName}\n")
            append("Duration: ${task.formattedTakeTime()}\n")
            append("${task.formattedDeadline(nowMs)}\n")
            append(entry.formattedDeletedMeta(nowMs))
            if (task.description.isNotBlank()) {
                append("\n\n${task.description}")
            }
        }
        AlertDialog.Builder(this)
            .setTitle(task.title)
            .setMessage(details)
            .setPositiveButton("Restore") { _, _ ->
                restoreTask(group, entry)
            }
            .setNeutralButton("Delete Forever") { _, _ ->
                currentState = repo.permanentlyDeleteHistoryTask(task.id)
                renderHistory(currentState)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmClearBucketHistory(group: DeletedBucketGroup) {
        val countText = if (group.entries.size == 1) "1 deleted task" else "${group.entries.size} deleted tasks"
        AlertDialog.Builder(this)
            .setTitle("Clear \"${group.bucketName}\" history?")
            .setMessage("Permanently remove $countText from history?")
            .setPositiveButton("Clear") { _, _ ->
                currentState = repo.clearDeletedHistory(group.bucketId)
                renderHistory(currentState)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmClearAllHistory() {
        AlertDialog.Builder(this)
            .setTitle("Clear all deleted history?")
            .setMessage("All deleted tasks across all buckets will be permanently removed.")
            .setPositiveButton("Clear All") { _, _ ->
                currentState = repo.clearDeletedHistory()
                renderHistory(currentState)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
