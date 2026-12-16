package com.ramnotes.ram_notes

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.graphics.Paint
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.ramnotes.ram_notes.data.SubTask
import com.ramnotes.ram_notes.data.TaskNote
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

data class TaskFormData(
    val title: String,
    val description: String,
    val takeTimeMinutes: Int,
    val deadlineAtMs: Long,
    val subtasks: List<SubTask>
)

/**
 * Shared binder for the Add/Edit Task form used by both MainActivity and QuickCaptureActivity.
 */
class TaskFormBinder(
    private val context: Context,
    rootView: View,
    existing: TaskNote? = null
) {
    val titleInput: EditText = rootView.findViewById(R.id.task_title_input)
    private val descInput: EditText = rootView.findViewById(R.id.task_desc_input)
    private val subtasksContainer: LinearLayout = rootView.findViewById(R.id.task_subtasks_list_container)
    private val subtaskTitleInput: EditText = rootView.findViewById(R.id.subtask_title_input)
    private val subtaskTimeInput: EditText = rootView.findViewById(R.id.subtask_time_input)
    private val addSubtaskBtn: View = rootView.findViewById(R.id.btn_add_subtask)
    private val takeTimeInput: EditText = rootView.findViewById(R.id.task_take_time_input)
    private val dateBtn: TextView = rootView.findViewById(R.id.btn_pick_deadline_date)
    private val timeBtn: TextView = rootView.findViewById(R.id.btn_pick_deadline_time)

    private val subtasksDraft = mutableListOf<SubTask>()

    private val chipMap: Map<Int, TextView> = mapOf(
        10 to rootView.findViewById(R.id.chip_take_10),
        15 to rootView.findViewById(R.id.chip_take_15),
        25 to rootView.findViewById(R.id.chip_take_25),
        45 to rootView.findViewById(R.id.chip_take_45),
        60 to rootView.findViewById(R.id.chip_take_60),
        120 to rootView.findViewById(R.id.chip_take_120)
    )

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
        heading.text = if (existing != null) "Edit Task" else "Add Task"

        if (existing != null) {
            titleInput.setText(existing.title)
            descInput.setText(existing.description)
            takeTimeInput.setText(existing.takeTimeMinutes.toString())
            subtasksDraft.addAll(existing.orderedSubTasks)
        } else {
            takeTimeInput.setText(TaskNote.DEFAULT_TAKE_TIME_MINUTES.toString())
        }

        subtaskTimeInput.setText(SubTask.DEFAULT_TAKE_TIME_MINUTES.toString())
        renderSubtasksDraft()
        updateChipHighlight(currentMinutes())
        updateDeadlineLabels()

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

        for ((mins, chip) in chipMap) {
            chip.setOnClickListener {
                takeTimeInput.setText(mins.toString())
                takeTimeInput.setSelection(takeTimeInput.text?.length ?: 0)
                updateChipHighlight(mins)
            }
        }

        takeTimeInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                updateChipHighlight(currentMinutes())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        dateBtn.setOnClickListener { showDatePicker() }
        timeBtn.setOnClickListener { showTimePicker() }
    }

    private fun appendPendingSubtask() {
        val rawTitle = subtaskTitleInput.text?.toString()?.trim().orEmpty()
        if (rawTitle.isEmpty()) return
        val mins = subtaskTimeInput.text?.toString()?.trim()?.toIntOrNull()?.coerceAtLeast(1)
            ?: SubTask.DEFAULT_TAKE_TIME_MINUTES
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
        subtaskTimeInput.setText(SubTask.DEFAULT_TAKE_TIME_MINUTES.toString())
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

    private fun currentMinutes(): Int {
        return takeTimeInput.text?.toString()?.trim()?.toIntOrNull()?.coerceAtLeast(1)
            ?: TaskNote.DEFAULT_TAKE_TIME_MINUTES
    }

    private fun updateChipHighlight(selectedMins: Int) {
        for ((mins, chip) in chipMap) {
            val selected = mins == selectedMins
            chip.setBackgroundResource(if (selected) R.drawable.bg_pill_accent else R.drawable.bg_pill_muted)
            chip.setTextColor(context.getColor(if (selected) R.color.accent else R.color.text_secondary))
        }
    }

    private fun updateDeadlineLabels() {
        val dateFmt = SimpleDateFormat("EEE, MMM d, yyyy", Locale.getDefault())
        val timeFmt = SimpleDateFormat("h:mm a", Locale.getDefault())
        dateBtn.text = dateFmt.format(deadlineCal.time)
        timeBtn.text = timeFmt.format(deadlineCal.time)
    }

    private fun showDatePicker() {
        DatePickerDialog(
            context,
            { _, year, month, dayOfMonth ->
                deadlineCal.set(Calendar.YEAR, year)
                deadlineCal.set(Calendar.MONTH, month)
                deadlineCal.set(Calendar.DAY_OF_MONTH, dayOfMonth)
                updateDeadlineLabels()
            },
            deadlineCal.get(Calendar.YEAR),
            deadlineCal.get(Calendar.MONTH),
            deadlineCal.get(Calendar.DAY_OF_MONTH)
        ).show()
    }

    private fun showTimePicker() {
        TimePickerDialog(
            context,
            { _, hourOfDay, minute ->
                deadlineCal.set(Calendar.HOUR_OF_DAY, hourOfDay)
                deadlineCal.set(Calendar.MINUTE, minute)
                deadlineCal.set(Calendar.SECOND, 0)
                deadlineCal.set(Calendar.MILLISECOND, 0)
                updateDeadlineLabels()
            },
            deadlineCal.get(Calendar.HOUR_OF_DAY),
            deadlineCal.get(Calendar.MINUTE),
            false
        ).show()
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
            takeTimeMinutes = currentMinutes(),
            deadlineAtMs = deadlineCal.timeInMillis,
            subtasks = subtasksDraft.toList()
        )
    }
}
