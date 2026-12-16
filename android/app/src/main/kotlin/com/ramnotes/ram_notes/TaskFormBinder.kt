package com.ramnotes.ram_notes

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.TextView
import com.ramnotes.ram_notes.data.TaskNote
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

data class TaskFormData(
    val title: String,
    val description: String,
    val takeTimeMinutes: Int,
    val deadlineAtMs: Long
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
    private val takeTimeInput: EditText = rootView.findViewById(R.id.task_take_time_input)
    private val dateBtn: TextView = rootView.findViewById(R.id.btn_pick_deadline_date)
    private val timeBtn: TextView = rootView.findViewById(R.id.btn_pick_deadline_time)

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
        } else {
            takeTimeInput.setText(TaskNote.DEFAULT_TAKE_TIME_MINUTES.toString())
        }

        updateChipHighlight(currentMinutes())
        updateDeadlineLabels()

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
        return TaskFormData(
            title = title,
            description = descInput.text?.toString()?.trim().orEmpty(),
            takeTimeMinutes = currentMinutes(),
            deadlineAtMs = deadlineCal.timeInMillis
        )
    }
}
