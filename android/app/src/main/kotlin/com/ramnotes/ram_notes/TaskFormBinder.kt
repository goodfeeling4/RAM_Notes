package com.ramnotes.ram_notes

import android.content.Context
import android.graphics.Paint
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.DatePicker
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.TimePicker
import android.widget.Toast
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
    val manualTakeTime: Boolean,
    val deadlineAtMs: Long,
    val subtasks: List<SubTask>,
    val bucketId: String?,
    val isImportant: Boolean = false,
    val isPinned: Boolean = false
)

/**
 * Shared binder for the Add/Edit Task form used by both MainActivity and QuickCaptureActivity.
 */
class TaskFormBinder(
    private val context: Context,
    rootView: View,
    existing: TaskNote? = null,
    private val buckets: List<TaskBucket> = emptyList(),
    initialBucketId: String? = null,
    initialEditSubTaskId: String? = null
) {
    private val scrollView: ScrollView? = rootView as? ScrollView
    private val bucketRow: View = rootView.findViewById(R.id.task_bucket_row)
    private val bucketSpinner: Spinner = rootView.findViewById(R.id.task_bucket_spinner)
    val titleInput: EditText = rootView.findViewById(R.id.task_title_input)
    private val descInput: EditText = rootView.findViewById(R.id.task_desc_input)
    private val importantCheckbox: CheckBox = rootView.findViewById(R.id.task_important_checkbox)
    private val pinnedCheckbox: CheckBox? = rootView.findViewById(R.id.task_pinned_checkbox)
    private val subtasksContainer: LinearLayout = rootView.findViewById(R.id.task_subtasks_list_container)
    val subtaskTitleInput: EditText = rootView.findViewById(R.id.subtask_title_input)
    private val subtaskTimeSpinner: Spinner = rootView.findViewById(R.id.subtask_time_spinner)
    private val addSubtaskBtn: TextView = rootView.findViewById(R.id.btn_add_subtask)
    private val cancelEditSubtaskBtn: View? = rootView.findViewById(R.id.btn_cancel_edit_subtask)
    private val takeTimeSpinner: Spinner = rootView.findViewById(R.id.task_take_time_spinner)
    private val dateBtn: TextView = rootView.findViewById(R.id.btn_pick_deadline_date)
    private val timeBtn: TextView = rootView.findViewById(R.id.btn_pick_deadline_time)
    private val pickerContainer: View = rootView.findViewById(R.id.deadline_picker_container)
    private val datePicker: DatePicker = rootView.findViewById(R.id.deadline_date_picker)
    private val timePicker: TimePicker = rootView.findViewById(R.id.deadline_time_picker)
    private val quick1hBtn: View? = rootView.findViewById(R.id.btn_quick_deadline_1h)
    private val quick3hBtn: View? = rootView.findViewById(R.id.btn_quick_deadline_3h)
    private val quick1dBtn: View? = rootView.findViewById(R.id.btn_quick_deadline_1d)
    private val quick3dBtn: View? = rootView.findViewById(R.id.btn_quick_deadline_3d)
    private val quick7dBtn: View? = rootView.findViewById(R.id.btn_quick_deadline_7d)

    private val subtasksDraft = mutableListOf<SubTask>()
    private var editingSubtask: SubTask? = null
    private var mainTimeOptions: List<Int>
    private var subtaskTimeOptions: List<Int> = TIME_OPTIONS
    private var isMainTimeManuallySet: Boolean = false
    private var lastValidMainMinutes: Int = TaskNote.DEFAULT_TAKE_TIME_MINUTES
    private var suppressMainSpinnerListener: Boolean = false

    private val initialBucketIdSnapshot: String?
    private val initialTitleSnapshot: String
    private val initialDescSnapshot: String
    private val initialImportantSnapshot: Boolean
    private val initialPinnedSnapshot: Boolean
    private val initialMainMinutesSnapshot: Int
    private val initialManualTakeTimeSnapshot: Boolean
    private val initialDeadlineMsSnapshot: Long
    private val initialSubtasksSnapshot: List<SubTask>
    private val initialEditingSubtaskIdSnapshot: String?
    private val initialSubtaskInputSnapshot: String
    private val initialSubtaskMinutesSnapshot: Int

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
            importantCheckbox.isChecked = existing.isImportant
            pinnedCheckbox?.isChecked = existing.isPinned
            subtasksDraft.addAll(existing.orderedSubTasks)
            isMainTimeManuallySet = existing.manualTakeTime || if (existing.subtasks.isEmpty()) {
                existing.takeTimeMinutes != TaskNote.DEFAULT_TAKE_TIME_MINUTES
            } else {
                existing.takeTimeMinutes > existing.totalSubTasksMinutes
            }
        }
        lastValidMainMinutes = initialMinutes

        mainTimeOptions = if (initialMinutes in TIME_OPTIONS) {
            TIME_OPTIONS
        } else {
            (TIME_OPTIONS + initialMinutes).sorted()
        }

        suppressMainSpinnerListener = true
        setupTimeSpinner(
            spinner = takeTimeSpinner,
            options = mainTimeOptions,
            selectedMinutes = initialMinutes
        )
        takeTimeSpinner.post { suppressMainSpinnerListener = false }

        takeTimeSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressMainSpinnerListener) return
                val chosen = mainTimeOptions.getOrNull(position) ?: return
                val subtasksSum = subtasksDraft.sumOf { it.takeTimeMinutes }
                if (subtasksSum > 0 && chosen < subtasksSum) {
                    Toast.makeText(
                        context,
                        "Main task time cannot be less than subtasks total (${formatMinutesLabel(subtasksSum)})",
                        Toast.LENGTH_SHORT
                    ).show()
                    suppressMainSpinnerListener = true
                    val revertIdx = mainTimeOptions.indexOf(lastValidMainMinutes).coerceAtLeast(0)
                    takeTimeSpinner.setSelection(revertIdx, false)
                    takeTimeSpinner.post { suppressMainSpinnerListener = false }
                    return
                }
                isMainTimeManuallySet = true
                lastValidMainMinutes = chosen
                syncSubtaskTimeConstraints()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        setupTimeSpinner(
            spinner = subtaskTimeSpinner,
            options = subtaskTimeOptions,
            selectedMinutes = SubTask.DEFAULT_TAKE_TIME_MINUTES
        )
        syncSubtaskTimeConstraints()

        renderSubtasksDraft()
        updateDeadlineLabels()
        setupInlineDeadlinePickers()

        addSubtaskBtn.setOnClickListener { appendPendingSubtask() }
        cancelEditSubtaskBtn?.setOnClickListener { cancelEditSubtask() }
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

        if (!initialEditSubTaskId.isNullOrBlank()) {
            subtasksDraft.firstOrNull { it.id == initialEditSubTaskId }?.let { target ->
                beginEditSubtask(target, showKeyboard = false)
            }
        }

        initialBucketIdSnapshot = selectedBucketId()
        initialTitleSnapshot = titleInput.text?.toString()?.trim().orEmpty()
        initialDescSnapshot = descInput.text?.toString()?.trim().orEmpty()
        initialImportantSnapshot = importantCheckbox.isChecked
        initialPinnedSnapshot = pinnedCheckbox?.isChecked == true
        initialMainMinutesSnapshot = selectedMainMinutes()
        initialManualTakeTimeSnapshot = isMainTimeManuallySet
        initialDeadlineMsSnapshot = deadlineCal.timeInMillis
        initialSubtasksSnapshot = subtasksDraft.toList()
        initialEditingSubtaskIdSnapshot = editingSubtask?.id
        initialSubtaskInputSnapshot = subtaskTitleInput.text?.toString()?.trim().orEmpty()
        initialSubtaskMinutesSnapshot = selectedSubtaskMinutes()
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

        val quickPresets = listOf(
            quick1hBtn to 1L,
            quick3hBtn to 3L,
            quick1dBtn to 24L,
            quick3dBtn to 72L,
            quick7dBtn to 168L
        )
        for ((btn, hours) in quickPresets) {
            btn?.setOnClickListener {
                deadlineCal.timeInMillis = System.currentTimeMillis() + hours * 3_600_000L
                deadlineCal.set(Calendar.SECOND, 0)
                deadlineCal.set(Calendar.MILLISECOND, 0)
                datePicker.updateDate(
                    deadlineCal.get(Calendar.YEAR),
                    deadlineCal.get(Calendar.MONTH),
                    deadlineCal.get(Calendar.DAY_OF_MONTH)
                )
                timePicker.hour = deadlineCal.get(Calendar.HOUR_OF_DAY)
                timePicker.minute = deadlineCal.get(Calendar.MINUTE)
                updateDeadlineLabels()
            }
        }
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
        btn.setBackgroundResource(if (active) R.drawable.bg_pill_accent else R.drawable.bg_pill_muted)
        val fg = context.getColor(if (active) R.color.accent else R.color.text_primary)
        btn.setTextColor(fg)
        btn.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(
            context.getColor(R.color.accent)
        )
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
        return subtaskTimeOptions.getOrElse(idx) {
            subtaskTimeOptions.firstOrNull() ?: SubTask.DEFAULT_TAKE_TIME_MINUTES
        }
    }

    private fun selectedMainMinutes(): Int {
        val idx = takeTimeSpinner.selectedItemPosition
        return mainTimeOptions.getOrElse(idx) { TaskNote.DEFAULT_TAKE_TIME_MINUTES }
    }

    private fun syncSubtaskTimeConstraints(preferredMinutes: Int? = null) {
        val currentSelection = preferredMinutes ?: selectedSubtaskMinutes()
        val activeEdit = editingSubtask
        if (!isMainTimeManuallySet) {
            subtaskTimeOptions = if (activeEdit != null && activeEdit.takeTimeMinutes !in TIME_OPTIONS) {
                (TIME_OPTIONS + activeEdit.takeTimeMinutes).sorted()
            } else {
                TIME_OPTIONS
            }
            subtaskTimeSpinner.isEnabled = true
            addSubtaskBtn.isEnabled = true
            addSubtaskBtn.alpha = 1.0f
            subtaskTitleInput.hint = if (activeEdit != null) "Edit subtask..." else "Add subtask..."
            val target = if (currentSelection in subtaskTimeOptions) {
                currentSelection
            } else {
                SubTask.DEFAULT_TAKE_TIME_MINUTES
            }
            setupTimeSpinner(subtaskTimeSpinner, subtaskTimeOptions, target)
            return
        }

        val mainMins = selectedMainMinutes()
        val currentSum = subtasksDraft.sumOf { if (it === activeEdit) 0 else it.takeTimeMinutes }
        val remaining = (mainMins - currentSum).coerceAtLeast(0)

        if (remaining <= 0) {
            subtaskTimeOptions = listOf(0)
            subtaskTimeSpinner.isEnabled = false
            addSubtaskBtn.isEnabled = false
            addSubtaskBtn.alpha = 0.45f
            subtaskTitleInput.hint = "Max main time reached"
            setupTimeSpinner(subtaskTimeSpinner, subtaskTimeOptions, 0)
        } else {
            val baseOptions = if (
                activeEdit != null &&
                activeEdit.takeTimeMinutes in 1..remaining &&
                activeEdit.takeTimeMinutes !in TIME_OPTIONS
            ) {
                (TIME_OPTIONS + activeEdit.takeTimeMinutes).sorted()
            } else {
                TIME_OPTIONS
            }
            val filtered = baseOptions.filter { it <= remaining }
            subtaskTimeOptions = if (filtered.isNotEmpty()) filtered else listOf(remaining)
            subtaskTimeSpinner.isEnabled = true
            addSubtaskBtn.isEnabled = true
            addSubtaskBtn.alpha = 1.0f
            subtaskTitleInput.hint = if (activeEdit != null) {
                "Edit subtask (${formatMinutesLabel(remaining)} max)..."
            } else {
                "Add subtask (${formatMinutesLabel(remaining)} left)..."
            }
            val target = when {
                currentSelection in subtaskTimeOptions -> currentSelection
                SubTask.DEFAULT_TAKE_TIME_MINUTES in subtaskTimeOptions -> SubTask.DEFAULT_TAKE_TIME_MINUTES
                else -> subtaskTimeOptions.last()
            }
            setupTimeSpinner(subtaskTimeSpinner, subtaskTimeOptions, target)
        }
    }

    private fun updateAddSubtaskButtonUi(editing: Boolean) {
        addSubtaskBtn.text = if (editing) "Save" else "Add"
        addSubtaskBtn.setCompoundDrawablesRelativeWithIntrinsicBounds(
            if (editing) R.drawable.ic_save else R.drawable.ic_add,
            0,
            0,
            0
        )
        addSubtaskBtn.compoundDrawableTintList =
            android.content.res.ColorStateList.valueOf(context.getColor(R.color.accent))
    }

    private fun beginEditSubtask(sub: SubTask, showKeyboard: Boolean = true) {
        editingSubtask = sub
        subtaskTitleInput.setText(sub.title)
        subtaskTitleInput.setSelection(sub.title.length)
        subtaskTitleInput.error = null
        updateAddSubtaskButtonUi(editing = true)
        cancelEditSubtaskBtn?.visibility = View.VISIBLE
        syncSubtaskTimeConstraints(preferredMinutes = sub.takeTimeMinutes)
        renderSubtasksDraft()
        subtaskTitleInput.requestFocus()
        if (showKeyboard) {
            subtaskTitleInput.post {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(subtaskTitleInput, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun cancelEditSubtask() {
        editingSubtask = null
        subtaskTitleInput.setText("")
        subtaskTitleInput.error = null
        updateAddSubtaskButtonUi(editing = false)
        cancelEditSubtaskBtn?.visibility = View.GONE
        syncSubtaskTimeConstraints()
        renderSubtasksDraft()
    }

    private fun syncMainTimeIfAuto() {
        if (isMainTimeManuallySet) return
        val targetMinutes = if (subtasksDraft.isEmpty()) {
            TaskNote.DEFAULT_TAKE_TIME_MINUTES
        } else {
            subtasksDraft.sumOf { it.takeTimeMinutes }.coerceAtLeast(1)
        }
        if (targetMinutes !in mainTimeOptions) {
            mainTimeOptions = (mainTimeOptions + targetMinutes).sorted()
        }
        suppressMainSpinnerListener = true
        setupTimeSpinner(
            spinner = takeTimeSpinner,
            options = mainTimeOptions,
            selectedMinutes = targetMinutes
        )
        lastValidMainMinutes = targetMinutes
        takeTimeSpinner.post { suppressMainSpinnerListener = false }
    }

    private fun appendPendingSubtask(): Boolean {
        val rawTitle = subtaskTitleInput.text?.toString()?.trim().orEmpty()
        val activeEdit = editingSubtask
        if (activeEdit == null && rawTitle.isEmpty()) return true
        if (activeEdit != null && rawTitle.isEmpty()) {
            subtaskTitleInput.error = "Enter a subtask title"
            return false
        }
        val mins = selectedSubtaskMinutes().coerceAtLeast(1)
        if (isMainTimeManuallySet) {
            val mainMins = selectedMainMinutes()
            val currentSum = subtasksDraft.sumOf { if (it === activeEdit) 0 else it.takeTimeMinutes }
            val remaining = mainMins - currentSum
            if (mins > remaining) {
                val leftLabel = if (remaining > 0) "${formatMinutesLabel(remaining)} left" else "0m left"
                subtaskTitleInput.error = "Exceeds main time ($leftLabel)"
                Toast.makeText(
                    context,
                    "Subtasks total cannot exceed main task time (${formatMinutesLabel(mainMins)})",
                    Toast.LENGTH_SHORT
                ).show()
                return false
            }
        }
        val nowMs = System.currentTimeMillis()
        if (activeEdit != null) {
            val idx = subtasksDraft.indexOfFirst { it === activeEdit }
            if (idx >= 0) {
                subtasksDraft[idx] = activeEdit.copy(
                    title = rawTitle,
                    takeTimeMinutes = mins,
                    updatedAtMs = nowMs
                )
            }
            editingSubtask = null
            updateAddSubtaskButtonUi(editing = false)
            cancelEditSubtaskBtn?.visibility = View.GONE
        } else {
            subtasksDraft.add(
                SubTask(
                    id = "",
                    title = rawTitle,
                    takeTimeMinutes = mins,
                    done = false,
                    createdAtMs = nowMs + subtasksDraft.size
                )
            )
        }
        subtaskTitleInput.setText("")
        subtaskTitleInput.error = null
        syncMainTimeIfAuto()
        syncSubtaskTimeConstraints()
        renderSubtasksDraft()
        return true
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
            val isBeingEdited = sub === editingSubtask
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(if (isBeingEdited) R.drawable.bg_input_subtask else R.drawable.bg_input)
                setPadding((10 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (6 * dp).toInt() }
                alpha = if (sub.done && !isBeingEdited) 0.55f else 1f
                setOnClickListener { beginEditSubtask(sub) }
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
                setPadding((8 * dp).toInt(), 0, (4 * dp).toInt(), 0)
            }

            val editBtn = ImageView(context).apply {
                setImageResource(R.drawable.ic_edit)
                contentDescription = "Edit subtask"
                val size = (34 * dp).toInt()
                val pad = (8 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(size, size)
                setPadding(pad, pad, pad, pad)
                alpha = if (isBeingEdited) 1f else 0.78f
                setOnClickListener { beginEditSubtask(sub) }
            }

            val removeBtn = ImageView(context).apply {
                setImageResource(R.drawable.ic_delete)
                contentDescription = "Remove subtask"
                val size = (34 * dp).toInt()
                val pad = (8 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(size, size)
                setPadding(pad, pad, pad, pad)
                setColorFilter(context.getColor(R.color.danger))
                setOnClickListener {
                    subtasksDraft.removeAll { it === sub }
                    if (editingSubtask === sub) {
                        editingSubtask = null
                        subtaskTitleInput.setText("")
                        subtaskTitleInput.error = null
                        updateAddSubtaskButtonUi(editing = false)
                        cancelEditSubtaskBtn?.visibility = View.GONE
                    }
                    syncMainTimeIfAuto()
                    syncSubtaskTimeConstraints()
                    renderSubtasksDraft()
                }
            }

            row.addView(titleTv)
            row.addView(timeTv)
            row.addView(editBtn)
            row.addView(removeBtn)
            subtasksContainer.addView(row)
        }
    }

    private fun updateDeadlineLabels() {
        dateBtn.text = DATE_FMT.get()!!.format(deadlineCal.time)
        timeBtn.text = TIME_FMT.get()!!.format(deadlineCal.time)
    }

    private fun selectedBucketId(): String? {
        if (buckets.isEmpty()) return null
        if (buckets.size == 1) return buckets.first().id
        val idx = bucketSpinner.selectedItemPosition
        return buckets.getOrNull(idx)?.id ?: buckets.first().id
    }

    fun hasUnsavedChanges(): Boolean {
        return titleInput.text?.toString()?.trim().orEmpty() != initialTitleSnapshot ||
            descInput.text?.toString()?.trim().orEmpty() != initialDescSnapshot ||
            importantCheckbox.isChecked != initialImportantSnapshot ||
            (pinnedCheckbox?.isChecked == true) != initialPinnedSnapshot ||
            selectedBucketId() != initialBucketIdSnapshot ||
            selectedMainMinutes() != initialMainMinutesSnapshot ||
            isMainTimeManuallySet != initialManualTakeTimeSnapshot ||
            deadlineCal.timeInMillis != initialDeadlineMsSnapshot ||
            subtasksDraft != initialSubtasksSnapshot ||
            editingSubtask?.id != initialEditingSubtaskIdSnapshot ||
            subtaskTitleInput.text?.toString()?.trim().orEmpty() != initialSubtaskInputSnapshot ||
            selectedSubtaskMinutes() != initialSubtaskMinutesSnapshot
    }

    fun readFormOrNull(): TaskFormData? {
        val title = titleInput.text?.toString()?.trim().orEmpty()
        if (title.isEmpty()) {
            titleInput.error = "Enter a task title"
            return null
        }
        if (!appendPendingSubtask()) {
            return null
        }
        return TaskFormData(
            title = title,
            description = descInput.text?.toString()?.trim().orEmpty(),
            takeTimeMinutes = selectedMainMinutes(),
            manualTakeTime = isMainTimeManuallySet,
            deadlineAtMs = deadlineCal.timeInMillis,
            subtasks = subtasksDraft.toList(),
            bucketId = selectedBucketId(),
            isImportant = importantCheckbox.isChecked,
            isPinned = pinnedCheckbox?.isChecked == true
        )
    }

    companion object {
        private val TIME_OPTIONS = listOf(5, 10, 15, 20, 25, 30, 45, 60, 90, 120)
        private val DATE_FMT = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat =
                SimpleDateFormat("EEE, MMM d, yyyy", Locale.getDefault())
        }
        private val TIME_FMT = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat =
                SimpleDateFormat("h:mm a", Locale.getDefault())
        }
    }
}
