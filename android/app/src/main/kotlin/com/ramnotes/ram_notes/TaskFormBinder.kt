package com.ramnotes.ram_notes

import android.content.Context
import android.graphics.Paint
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.DatePicker
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.TimePicker
import com.ramnotes.ram_notes.data.SubTask
import com.ramnotes.ram_notes.data.TaskBucket
import com.ramnotes.ram_notes.data.TaskNote
import com.ramnotes.ram_notes.data.formatMinutesLabel
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

data class TaskFormData(
    val title: String,
    val description: String,
    val takeTimeMinutes: Int,
    val deadlineAtMs: Long,
    val subtasks: List<SubTask>,
    val bucketId: String?
)

/**
 * Shared binder for the Add/Edit Task form used by both MainActivity and QuickCaptureActivity.
 */
class TaskFormBinder(
    private val context: Context,
    rootView: View,
    existing: TaskNote? = null,
    private val buckets: List<TaskBucket> = emptyList(),
    initialBucketId: String? = null
) {
    private val scrollView: ScrollView? = rootView as? ScrollView
    private val bucketRow: View = rootView.findViewById(R.id.task_bucket_row)
    private val bucketSpinner: Spinner = rootView.findViewById(R.id.task_bucket_spinner)
    val titleInput: EditText = rootView.findViewById(R.id.task_title_input)
    private val descInput: EditText = rootView.findViewById(R.id.task_desc_input)
    private val subtasksContainer: LinearLayout = rootView.findViewById(R.id.task_subtasks_list_container)
    private val subtaskTitleInput: EditText = rootView.findViewById(R.id.subtask_title_input)
    private val subtaskTimeSpinner: Spinner = rootView.findViewById(R.id.subtask_time_spinner)
    private val addSubtaskBtn: View = rootView.findViewById(R.id.btn_add_subtask)
    private val takeTimeSpinner: Spinner = rootView.findViewById(R.id.task_take_time_spinner)
    private val dateBtn: TextView = rootView.findViewById(R.id.btn_pick_deadline_date)
    private val timeBtn: TextView = rootView.findViewById(R.id.btn_pick_deadline_time)
    private val pickerContainer: View = rootView.findViewById(R.id.deadline_picker_container)
    private val datePicker: DatePicker = rootView.findViewById(R.id.deadline_date_picker)
    private val timePicker: TimePicker = rootView.findViewById(R.id.deadline_time_picker)

    private val subtasksDraft = mutableListOf<SubTask>()
    private val mainTimeOptions: List<Int>

    private val deadlineCal: Calendar = Calendar.getInstance().apply {
        if (existing != null && existing.deadlineAtMs > 0L) {
            timeInMillis = existing.deadlineAtMs
        } else {
            add(Calendar.DAY_OF_YEAR, 1)
            set(Calendar.HOUR_OF_DAY, 18)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
    }

    init {
        val heading = rootView.findViewById<TextView>(R.id.task_editor_heading)
        val initialBucket = buckets.firstOrNull { it.id == initialBucketId } ?: buckets.firstOrNull()
        heading.text = when {
            existing != null -> "Edit Task"
            initialBucket != null && buckets.size <= 1 -> "Add to ${initialBucket.name}"
            else -> "Add Task"
        }

        if (buckets.size > 1) {
            bucketRow.visibility = View.VISIBLE
            val bucketAdapter = ArrayAdapter(
                context,
                R.layout.spinner_time_item,
                buckets.map { it.name }
            ).apply {
                setDropDownViewResource(R.layout.spinner_time_dropdown_item)
            }
            bucketSpinner.adapter = bucketAdapter
            val selectedIdx = buckets.indexOfFirst { it.id == initialBucket?.id }.coerceAtLeast(0)
            bucketSpinner.setSelection(selectedIdx, false)
        } else {
            bucketRow.visibility = View.GONE
        }

        val initialMinutes = existing?.takeTimeMinutes ?: TaskNote.DEFAULT_TAKE_TIME_MINUTES
        if (existing != null) {
            titleInput.setText(existing.title)
            descInput.setText(existing.description)
            subtasksDraft.addAll(existing.orderedSubTasks)
        }

        mainTimeOptions = if (initialMinutes in TIME_OPTIONS) {
            TIME_OPTIONS
        } else {
            (TIME_OPTIONS + initialMinutes).sorted()
        }

        setupTimeSpinner(
            spinner = takeTimeSpinner,
            options = mainTimeOptions,
            selectedMinutes = initialMinutes
        )
        setupTimeSpinner(
            spinner = subtaskTimeSpinner,
            options = TIME_OPTIONS,
            selectedMinutes = SubTask.DEFAULT_TAKE_TIME_MINUTES
        )

        renderSubtasksDraft()
        updateDeadlineLabels()
        setupInlineDeadlinePickers()

        addSubtaskBtn.setOnClickListener { appendPendingSubtask() }
        subtaskTitleInput.setOnEditorActionListener { _, actionId, event ->
            val isEnter = event != null &&
                event.keyCode == KeyEvent.KEYCODE_ENTER &&
                event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_DONE || isEnter) {
                appendPendingSubtask()
                true
            } else {
                false
            }
        }
    }

    private fun setupInlineDeadlinePickers() {
        datePicker.init(
            deadlineCal.get(Calendar.YEAR),
            deadlineCal.get(Calendar.MONTH),
            deadlineCal.get(Calendar.DAY_OF_MONTH)
        ) { _, year, monthOfYear, dayOfMonth ->
            deadlineCal.set(Calendar.YEAR, year)
            deadlineCal.set(Calendar.MONTH, monthOfYear)
            deadlineCal.set(Calendar.DAY_OF_MONTH, dayOfMonth)
            updateDeadlineLabels()
        }

        timePicker.setIs24HourView(false)
        timePicker.hour = deadlineCal.get(Calendar.HOUR_OF_DAY)
        timePicker.minute = deadlineCal.get(Calendar.MINUTE)
        timePicker.setOnTimeChangedListener { _, hourOfDay, minute ->
            deadlineCal.set(Calendar.HOUR_OF_DAY, hourOfDay)
            deadlineCal.set(Calendar.MINUTE, minute)
            deadlineCal.set(Calendar.SECOND, 0)
            deadlineCal.set(Calendar.MILLISECOND, 0)
            updateDeadlineLabels()
        }

        dateBtn.setOnClickListener { toggleInlinePicker(showDate = true) }
        timeBtn.setOnClickListener { toggleInlinePicker(showDate = false) }
    }

    private fun toggleInlinePicker(showDate: Boolean) {
        val targetVisible = if (showDate) {
            datePicker.visibility != View.VISIBLE
        } else {
            timePicker.visibility != View.VISIBLE
        }

        if (!targetVisible) {
            pickerContainer.visibility = View.GONE
            datePicker.visibility = View.GONE
            timePicker.visibility = View.GONE
        } else {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(pickerContainer.windowToken, 0)
            pickerContainer.visibility = View.VISIBLE
            datePicker.visibility = if (showDate) View.VISIBLE else View.GONE
            timePicker.visibility = if (showDate) View.GONE else View.VISIBLE
            scrollView?.post { scrollView.fullScroll(View.FOCUS_DOWN) }
        }
        updatePickerButtonHighlight()
    }

    private fun updatePickerButtonHighlight() {
        val dateActive = datePicker.visibility == View.VISIBLE
        val timeActive = timePicker.visibility == View.VISIBLE
        stylePickerButton(dateBtn, dateActive)
        stylePickerButton(timeBtn, timeActive)
    }

    private fun stylePickerButton(btn: TextView, active: Boolean) {
        btn.setBackgroundResource(if (active) R.drawable.bg_time_dropdown else R.drawable.bg_input)
        btn.setTextColor(context.getColor(if (active) R.color.accent else R.color.text_primary))
    }

    private fun setupTimeSpinner(
        spinner: Spinner,
        options: List<Int>,
        selectedMinutes: Int
    ) {
        val labels = options.map(::formatMinutesLabel)
        val adapter = ArrayAdapter(context, R.layout.spinner_time_item, labels).apply {
            setDropDownViewResource(R.layout.spinner_time_dropdown_item)
        }
        spinner.adapter = adapter
        val idx = options.indexOf(selectedMinutes).coerceAtLeast(0)
        spinner.setSelection(idx, false)
    }

    private fun selectedSubtaskMinutes(): Int {
        val idx = subtaskTimeSpinner.selectedItemPosition
        return TIME_OPTIONS.getOrElse(idx) { SubTask.DEFAULT_TAKE_TIME_MINUTES }
    }

    private fun selectedMainMinutes(): Int {
        val idx = takeTimeSpinner.selectedItemPosition
        return mainTimeOptions.getOrElse(idx) { TaskNote.DEFAULT_TAKE_TIME_MINUTES }
    }

    private fun appendPendingSubtask() {
        val rawTitle = subtaskTitleInput.text?.toString()?.trim().orEmpty()
        if (rawTitle.isEmpty()) return
        val mins = selectedSubtaskMinutes()
        val nowMs = System.currentTimeMillis()
        subtasksDraft.add(
            SubTask(
                id = "",
                title = rawTitle,
                takeTimeMinutes = mins,
                done = false,
                createdAtMs = nowMs + subtasksDraft.size
            )
        )
        subtaskTitleInput.setText("")
        val defaultIdx = TIME_OPTIONS.indexOf(SubTask.DEFAULT_TAKE_TIME_MINUTES).coerceAtLeast(0)
        subtaskTimeSpinner.setSelection(defaultIdx)
        renderSubtasksDraft()
    }

    private fun renderSubtasksDraft() {
        subtasksContainer.removeAllViews()
        val sorted = subtasksDraft.sortedWith(
            compareBy<SubTask>(
                { it.done },
                { it.takeTimeMinutes },
                { it.createdAtMs },
                { it.title.lowercase() }
            )
        )
        subtasksContainer.visibility = if (sorted.isEmpty()) View.GONE else View.VISIBLE
        val dp = context.resources.displayMetrics.density

        for (sub in sorted) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_input)
                setPadding((10 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (6 * dp).toInt() }
                alpha = if (sub.done) 0.55f else 1f
            }

            val titleTv = TextView(context).apply {
                text = sub.title
                textSize = 13f
                setTextColor(context.getColor(R.color.text_primary))
                paintFlags = if (sub.done) {
                    Paint.ANTI_ALIAS_FLAG or Paint.STRIKE_THRU_TEXT_FLAG
                } else {
                    Paint.ANTI_ALIAS_FLAG
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val timeTv = TextView(context).apply {
                text = sub.formattedTakeTime()
                textSize = 11.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(context.getColor(R.color.accent))
                setPadding((8 * dp).toInt(), 0, (8 * dp).toInt(), 0)
            }

            val removeBtn = TextView(context).apply {
                text = "✕"
                textSize = 13f
                setTextColor(context.getColor(R.color.text_secondary))
                setPadding((8 * dp).toInt(), (4 * dp).toInt(), (8 * dp).toInt(), (4 * dp).toInt())
                setOnClickListener {
                    subtasksDraft.remove(sub)
                    renderSubtasksDraft()
                }
            }

            row.addView(titleTv)
            row.addView(timeTv)
            row.addView(removeBtn)
            subtasksContainer.addView(row)
        }
    }

    private fun updateDeadlineLabels() {
        val dateFmt = SimpleDateFormat("EEE, MMM d, yyyy", Locale.getDefault())
        val timeFmt = SimpleDateFormat("h:mm a", Locale.getDefault())
        dateBtn.text = dateFmt.format(deadlineCal.time)
        timeBtn.text = timeFmt.format(deadlineCal.time)
    }

    private fun selectedBucketId(): String? {
        if (buckets.isEmpty()) return null
        if (buckets.size == 1) return buckets.first().id
        val idx = bucketSpinner.selectedItemPosition
        return buckets.getOrNull(idx)?.id ?: buckets.first().id
    }

    fun readFormOrNull(): TaskFormData? {
        val title = titleInput.text?.toString()?.trim().orEmpty()
        if (title.isEmpty()) {
            titleInput.error = "Enter a task title"
            return null
        }
        appendPendingSubtask()
        return TaskFormData(
            title = title,
            description = descInput.text?.toString()?.trim().orEmpty(),
            takeTimeMinutes = selectedMainMinutes(),
            deadlineAtMs = deadlineCal.timeInMillis,
            subtasks = subtasksDraft.toList(),
            bucketId = selectedBucketId()
        )
    }

    companion object {
        private val TIME_OPTIONS = listOf(5, 10, 15, 20, 25, 30, 45, 60, 90, 120)
    }
}
