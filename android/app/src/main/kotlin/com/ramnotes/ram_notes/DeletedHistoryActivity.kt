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
import com.ramnotes.ram_notes.data.UnlinkedMdEntry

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
        currentState = repo.loadState()
        renderHistory(currentState)
    }

    override fun onStop() {
        super.onStop()
        repo.removeListener(stateListener)
    }

    private fun renderHistory(state: HotState) {
        val nowMs = System.currentTimeMillis()
        val unlinkedEntries = state.activeUnlinkedMdHistory(nowMs)
        val groups = state.deletedBucketGroups(nowMs)

        bucketsContainer.removeAllViews()

        emptyView.visibility = View.GONE
        scrollView.visibility = View.VISIBLE
        val hasUnpinned = groups.any { group -> group.entries.any { !it.task.isPinned } }
        clearAllBtn.visibility = if (hasUnpinned) View.VISIBLE else View.GONE

        val inflater = LayoutInflater.from(this)
        val dp = resources.displayMetrics.density

        // Permanent, non-removable Unlinked .md bucket always on top of other history buckets
        val unlinkedCard = buildUnlinkedMdBucketCard(inflater, unlinkedEntries, nowMs, dp)
        bucketsContainer.addView(unlinkedCard)

        if (groups.isEmpty()) {
            val noTasksView = TextView(this).apply {
                text = "No deleted tasks in the last 30 days."
                setTextColor(getColor(R.color.text_dimmed))
                textSize = 13f
                gravity = android.view.Gravity.CENTER
                setPadding((16 * dp).toInt(), (20 * dp).toInt(), (16 * dp).toInt(), (12 * dp).toInt())
            }
            bucketsContainer.addView(noTasksView)
        } else {
            for (group in groups) {
                val card = buildHistoryBucketCard(inflater, group, nowMs, dp)
                bucketsContainer.addView(card)
            }
        }
    }

    private fun buildUnlinkedMdBucketCard(
        inflater: LayoutInflater,
        entries: List<UnlinkedMdEntry>,
        nowMs: Long,
        dp: Float
    ): View {
        val card = inflater.inflate(R.layout.item_task_bucket, bucketsContainer, false)
        card.setBackgroundResource(R.drawable.bg_unlinked_md_bucket)

        card.findViewById<View>(R.id.btn_bucket_pin_widget).visibility = View.GONE
        card.findViewById<View>(R.id.btn_bucket_drag_handle).visibility = View.GONE
        card.findViewById<View>(R.id.btn_bucket_delete).visibility = View.GONE
        card.findViewById<View>(R.id.bucket_title_edit_icon).visibility = View.GONE
        card.findViewById<View>(R.id.btn_bucket_overdue).visibility = View.GONE
        card.findViewById<View>(R.id.btn_bucket_add_task).visibility = View.GONE

        val titleText = card.findViewById<TextView>(R.id.bucket_title_text)
        titleText.text = if (entries.isEmpty()) {
            "Unlinked .md Files"
        } else {
            "Unlinked .md Files (${entries.size})"
        }

        val emptyBucketView = card.findViewById<TextView>(R.id.bucket_empty_view)
        val tasksContainer = card.findViewById<LinearLayout>(R.id.bucket_tasks_container)
        tasksContainer.setPadding(0, 0, 0, (4 * dp).toInt())
        tasksContainer.removeAllViews()

        if (entries.isEmpty()) {
            emptyBucketView.visibility = View.VISIBLE
            emptyBucketView.text = "No unlinked .md files."
            emptyBucketView.setPadding(
                (12 * dp).toInt(),
                (16 * dp).toInt(),
                (12 * dp).toInt(),
                (16 * dp).toInt()
            )
            return card
        }

        emptyBucketView.visibility = View.GONE
        val rowSpacingPx = (6 * dp).toInt()
        for (entry in entries) {
            val row = buildUnlinkedMdRow(inflater, entry, nowMs, rowSpacingPx)
            tasksContainer.addView(row)
        }
        return card
    }

    private fun buildUnlinkedMdRow(
        inflater: LayoutInflater,
        entry: UnlinkedMdEntry,
        nowMs: Long,
        bottomMarginPx: Int
    ): View {
        val row = inflater.inflate(R.layout.widget_task_item, bucketsContainer, false)
        val lp = (row.layoutParams as? LinearLayout.LayoutParams)
            ?: LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        lp.bottomMargin = bottomMarginPx
        row.layoutParams = lp
        row.setBackgroundResource(R.drawable.bg_unlinked_md_item)

        val primaryColor = getColor(R.color.widget_text_primary)
        val secondaryColor = getColor(R.color.widget_text_secondary)
        val badgeColor = getColor(R.color.unlinked_badge_fg)

        row.findViewById<View>(R.id.widget_item_toggle_subnotes).visibility = View.GONE
        row.findViewById<View>(R.id.widget_item_md).visibility = View.GONE
        row.findViewById<View>(R.id.widget_item_subnotes).visibility = View.GONE

        val textTapArea = row.findViewById<View>(R.id.widget_item_text_tap)
        val titleView = row.findViewById<TextView>(R.id.widget_item_title)
        val badgeView = row.findViewById<TextView>(R.id.widget_item_take_time)
        val metaView = row.findViewById<TextView>(R.id.widget_item_deadline)
        val pinBtn = row.findViewById<ImageView>(R.id.widget_item_pin)
        val deleteBtn = row.findViewById<ImageView>(R.id.widget_item_edit)
        val restoreBtn = row.findViewById<ImageView>(R.id.widget_item_done)

        titleView.text = entry.fileName
        titleView.setTextColor(primaryColor)

        badgeView.text = ".md"
        badgeView.setTextColor(badgeColor)

        metaView.text = "· ${entry.formattedUnlinkedMeta(nowMs)} · ${entry.sourceLabel()}"
        metaView.setTextColor(secondaryColor)

        pinBtn.visibility = View.VISIBLE
        pinBtn.setImageResource(if (entry.isPinned) R.drawable.ic_pin_on else R.drawable.ic_pin_off)
        pinBtn.contentDescription = if (entry.isPinned) "Unpin .md file" else "Pin .md file"
        pinBtn.setOnClickListener {
            currentState = repo.toggleUnlinkedMdPinned(entry.id)
            renderHistory(currentState)
        }

        if (entry.isPinned) {
            deleteBtn.visibility = View.GONE
            deleteBtn.setOnClickListener(null)
        } else {
            deleteBtn.visibility = View.VISIBLE
            deleteBtn.setImageResource(R.drawable.ic_delete)
            deleteBtn.setColorFilter(secondaryColor)
            deleteBtn.contentDescription = "Delete permanently"
            deleteBtn.setOnClickListener {
                confirmPermanentDeleteUnlinkedMd(entry)
            }
        }

        restoreBtn.setImageResource(R.drawable.ic_restore)
        restoreBtn.setColorFilter(getColor(R.color.restore_accent))
        restoreBtn.contentDescription = "Restore .md file"
        restoreBtn.setOnClickListener {
            restoreUnlinkedMd(entry)
        }

        textTapArea.setOnClickListener {
            showUnlinkedMdDialog(entry, nowMs)
        }

        return row
    }

    private fun restoreUnlinkedMd(entry: UnlinkedMdEntry) {
        currentState = repo.restoreUnlinkedMd(entry.id)
        renderHistory(currentState)
        Toast.makeText(
            this,
            "Restored \"${entry.fileName}\"",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun confirmPermanentDeleteUnlinkedMd(entry: UnlinkedMdEntry) {
        if (entry.isPinned) return
        AlertDialog.Builder(this)
            .setTitle("Delete permanently?")
            .setMessage("Remove \"${entry.fileName}\" forever? It will not be recoverable.")
            .setPositiveButton("Delete Forever") { _, _ ->
                currentState = repo.permanentlyDeleteUnlinkedMd(entry.id)
                renderHistory(currentState)
            }
            .setNegativeButton("Cancel", null)
            .create().also { d ->
                d.setOnShowListener {
                    d.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(getColor(R.color.danger))
                    d.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(getColor(R.color.text_secondary))
                }
                d.show()
            }
    }

    private fun showUnlinkedMdDialog(entry: UnlinkedMdEntry, nowMs: Long) {
        val snippet = entry.content.trim().let { raw ->
            if (raw.isEmpty()) "(Empty .md document)"
            else if (raw.length > 400) raw.take(400) + "…"
            else raw
        }
        val details = buildString {
            append("Bucket: ${entry.bucketName}\n")
            append("Source: ${entry.sourceLabel()}\n")
            append("${entry.formattedUnlinkedMeta(nowMs)}\n\n")
            append(snippet)
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(entry.fileName)
            .setMessage(details)
            .setPositiveButton("Restore") { _, _ ->
                restoreUnlinkedMd(entry)
            }
            .setNegativeButton("Cancel", null)
        if (entry.isPinned) {
            builder.setNeutralButton("Unpin") { _, _ ->
                currentState = repo.toggleUnlinkedMdPinned(entry.id)
                renderHistory(currentState)
            }
        } else {
            builder.setNeutralButton("Delete Forever") { _, _ ->
                currentState = repo.permanentlyDeleteUnlinkedMd(entry.id)
                renderHistory(currentState)
            }
        }
        val dlg = builder.create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(getColor(R.color.accent))
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(getColor(R.color.text_secondary))
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(
                getColor(if (entry.isPinned) R.color.accent else R.color.danger)
            )
        }
        dlg.show()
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
        card.findViewById<View>(R.id.btn_bucket_drag_handle).visibility = View.GONE
        titleEditIcon.visibility = View.GONE
        card.findViewById<View>(R.id.btn_bucket_overdue).visibility = View.GONE
        addTaskBtn.visibility = View.GONE
        emptyBucketView.visibility = View.GONE

        titleText.text = group.bucketName

        val hasUnpinnedInBucket = group.entries.any { !it.task.isPinned }
        if (hasUnpinnedInBucket) {
            deleteBucketBtn.visibility = View.VISIBLE
            deleteBucketBtn.contentDescription = "Clear unpinned deleted tasks in ${group.bucketName}"
            deleteBucketBtn.setOnClickListener {
                confirmClearBucketHistory(group)
            }
        } else {
            deleteBucketBtn.visibility = View.GONE
            deleteBucketBtn.setOnClickListener(null)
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
        val useDarkText = task.usesDarkTextOnCard(nowMs)
        row.setBackgroundResource(RamNotesWidgetService.BLUE_BG_DRAWABLES[level])

        val titleColor = getColor(
            when {
                task.isImportant && useDarkText -> R.color.important_text_on_white
                task.isImportant -> R.color.important_text
                useDarkText -> R.color.widget_on_white_primary
                else -> R.color.widget_text_primary
            }
        )
        val secondaryColor = getColor(
            if (useDarkText) R.color.widget_on_white_secondary else R.color.widget_text_secondary
        )
        val timeColor = getColor(
            if (useDarkText) R.color.widget_on_white_accent else R.color.widget_accent
        )

        val textTapArea = row.findViewById<View>(R.id.widget_item_text_tap)
        val titleView = row.findViewById<TextView>(R.id.widget_item_title)
        val takeTimeView = row.findViewById<TextView>(R.id.widget_item_take_time)
        val deadlineView = row.findViewById<TextView>(R.id.widget_item_deadline)
        val toggleBtn = row.findViewById<ImageView>(R.id.widget_item_toggle_subnotes)
        row.findViewById<View>(R.id.widget_item_md).visibility = View.GONE
        val pinBtn = row.findViewById<ImageView>(R.id.widget_item_pin)
        val editBtn = row.findViewById<ImageView>(R.id.widget_item_edit)
        val restoreBtn = row.findViewById<ImageView>(R.id.widget_item_done)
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

        deadlineView.text = if (task.hasTakeTime) {
            "· ${entry.formattedDeletedMeta(nowMs)}"
        } else {
            entry.formattedDeletedMeta(nowMs)
        }
        deadlineView.setTextColor(secondaryColor)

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
        pinBtn.setOnClickListener {
            currentState = repo.toggleDeletedTaskPinned(task.id)
            renderHistory(currentState)
        }

        if (task.isPinned) {
            editBtn.visibility = View.GONE
            editBtn.setOnClickListener(null)
        } else {
            editBtn.visibility = View.VISIBLE
            editBtn.setImageResource(R.drawable.ic_delete)
            editBtn.setColorFilter(secondaryColor)
            editBtn.contentDescription = "Delete permanently"
            editBtn.setOnClickListener {
                confirmPermanentDelete(entry)
            }
        }

        restoreBtn.setImageResource(R.drawable.ic_restore)
        restoreBtn.setColorFilter(
            getColor(if (useDarkText) R.color.restore_accent_on_white else R.color.restore_accent)
        )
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
        val useDarkText = parentTask.usesDarkTextOnCard(nowMs)
        row.setBackgroundResource(RamNotesWidgetService.BLUE_BG_DRAWABLES[level])

        val checkbox = row.findViewById<ImageView>(R.id.widget_subtask_checkbox)
        val titleView = row.findViewById<TextView>(R.id.widget_subtask_title)
        val timeView = row.findViewById<TextView>(R.id.widget_subtask_time)
        row.findViewById<View>(R.id.widget_subtask_md).visibility = View.GONE
        row.findViewById<View>(R.id.widget_subtask_edit).visibility = View.GONE

        val checkboxRes = when {
            subTask.done && useDarkText -> R.drawable.ic_checkbox_on_on_white
            subTask.done -> R.drawable.ic_checkbox_on
            useDarkText -> R.drawable.ic_checkbox_off_on_white
            else -> R.drawable.ic_checkbox_off
        }
        checkbox.setImageResource(checkboxRes)

        val titleColor = getColor(
            when {
                subTask.done && useDarkText -> R.color.widget_checked_on_white
                subTask.done -> R.color.widget_checked_dim
                useDarkText -> R.color.widget_on_white_primary
                else -> R.color.widget_text_primary
            }
        )
        val timeColor = getColor(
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

        return row
    }

    private fun confirmPermanentDelete(entry: DeletedTaskEntry) {
        if (entry.task.isPinned) return
        AlertDialog.Builder(this)
            .setTitle("Delete permanently?")
            .setMessage("Remove \"${entry.task.title}\" forever? It will not be recoverable.")
            .setPositiveButton("Delete Forever") { _, _ ->
                currentState = repo.permanentlyDeleteHistoryTask(entry.task.id)
                renderHistory(currentState)
            }
            .setNegativeButton("Cancel", null)
            .create().also { d ->
                d.setOnShowListener {
                    d.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(getColor(R.color.danger))
                    d.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(getColor(R.color.text_secondary))
                }
                d.show()
            }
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
            if (task.hasTakeTime) {
                append("Duration: ${task.formattedTakeTime()}\n")
            }
            if (task.hasDeadline) {
                append("${task.formattedDeadline(nowMs)}\n")
            }
            append(entry.formattedDeletedMeta(nowMs))
            if (task.description.isNotBlank()) {
                append("\n\n${task.description}")
            }
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(task.title)
            .setMessage(details)
            .setPositiveButton("Restore") { _, _ ->
                restoreTask(group, entry)
            }
            .setNegativeButton("Cancel", null)
        if (task.isPinned) {
            builder.setNeutralButton("Unpin") { _, _ ->
                currentState = repo.toggleDeletedTaskPinned(task.id)
                renderHistory(currentState)
            }
        } else {
            builder.setNeutralButton("Delete Forever") { _, _ ->
                currentState = repo.permanentlyDeleteHistoryTask(task.id)
                renderHistory(currentState)
            }
        }
        val dlg = builder.create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(getColor(R.color.accent))
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(getColor(R.color.text_secondary))
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(
                getColor(if (task.isPinned) R.color.accent else R.color.danger)
            )
        }
        dlg.show()
    }

    private fun confirmClearBucketHistory(group: DeletedBucketGroup) {
        val unpinnedCount = group.entries.count { !it.task.isPinned }
        if (unpinnedCount == 0) return
        val hasPinned = group.entries.any { it.task.isPinned }
        val countText = if (unpinnedCount == 1) "1 deleted task" else "$unpinnedCount deleted tasks"
        val msg = if (hasPinned) {
            "Permanently remove $countText from history? Pinned tasks will be kept."
        } else {
            "Permanently remove $countText from history?"
        }
        val clearDlg = AlertDialog.Builder(this)
            .setTitle("Clear \"${group.bucketName}\" history?")
            .setMessage(msg)
            .setPositiveButton("Clear") { _, _ ->
                currentState = repo.clearDeletedHistory(group.bucketId)
                renderHistory(currentState)
            }
            .setNegativeButton("Cancel", null)
            .create()
        clearDlg.setOnShowListener {
            clearDlg.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(getColor(R.color.danger))
            clearDlg.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(getColor(R.color.text_secondary))
        }
        clearDlg.show()
    }

    private fun confirmClearAllHistory() {
        val hasPinned = currentState.activeDeletedHistory(System.currentTimeMillis()).any { it.task.isPinned }
        val msg = if (hasPinned) {
            "All unpinned deleted tasks across all buckets will be permanently removed. Pinned tasks will be kept."
        } else {
            "All deleted tasks across all buckets will be permanently removed."
        }
        val clearAllDlg = AlertDialog.Builder(this)
            .setTitle("Clear all deleted history?")
            .setMessage(msg)
            .setPositiveButton("Clear All") { _, _ ->
                currentState = repo.clearDeletedHistory()
                renderHistory(currentState)
            }
            .setNegativeButton("Cancel", null)
            .create()
        clearAllDlg.setOnShowListener {
            clearAllDlg.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(getColor(R.color.danger))
            clearAllDlg.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(getColor(R.color.text_secondary))
        }
        clearAllDlg.show()
    }
}
