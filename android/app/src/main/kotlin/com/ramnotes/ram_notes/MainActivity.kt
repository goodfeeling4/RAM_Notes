package com.ramnotes.ram_notes

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowInsets
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.ramnotes.ram_notes.data.HotState
import com.ramnotes.ram_notes.data.RamNotesRepository
import com.ramnotes.ram_notes.data.SubTask
import com.ramnotes.ram_notes.data.TaskNote

/**
 * Clean task-bucket manager activity.
 * Displays ordered tasks (by task take-time) with clear-to-full blue deadline backgrounds
 * and collapsible checkable subtasks sorted by time required. Contains no timer or extra clutter.
 */
class MainActivity : Activity() {

    private lateinit var repo: RamNotesRepository
    private lateinit var currentState: HotState
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var emptyTasksView: View
    private lateinit var tasksListContainer: LinearLayout

    private val stateListener: (HotState) -> Unit = { newState ->
        mainHandler.post {
            if (!isDestroyed) {
                currentState = newState
                renderTasks(newState)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repo = RamNotesRepository.getInstance(applicationContext)
        currentState = repo.loadState()

        setContentView(R.layout.activity_main)

        val root = findViewById<View>(R.id.main_root)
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

        emptyTasksView = findViewById(R.id.empty_tasks_view)
        tasksListContainer = findViewById(R.id.tasks_list_container)

        findViewById<View>(R.id.btn_add_task).setOnClickListener {
            showTaskEditorDialog(null)
        }

        renderTasks(currentState)
        handleEditIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            handleEditIntent(intent)
        }
    }

    override fun onStart() {
        super.onStart()
        repo.addListener(stateListener)
        currentState = repo.loadState()
        renderTasks(currentState)
    }

    override fun onStop() {
        super.onStop()
        repo.removeListener(stateListener)
    }

    private fun handleEditIntent(intent: Intent) {
        val taskId = intent.getStringExtra(EXTRA_EDIT_TASK_ID) ?: return
        intent.removeExtra(EXTRA_EDIT_TASK_ID)
        val task = currentState.tasks.firstOrNull { it.id == taskId } ?: return
        showTaskEditorDialog(task)
    }

    private fun renderTasks(state: HotState) {
        val ordered = state.orderedTasks
        emptyTasksView.visibility = if (ordered.isEmpty()) View.VISIBLE else View.GONE
        tasksListContainer.removeAllViews()

        val inflater = LayoutInflater.from(this)
        val nowMs = System.currentTimeMillis()
        val dp = resources.displayMetrics.density
        val cornerPx = 14f * dp
        val strokePx = (1.2f * dp).toInt().coerceAtLeast(1)

        for (task in ordered) {
            val row = inflater.inflate(R.layout.item_task_note, tasksListContainer, false)
            val useLightText = task.usesLightTextOnCard(nowMs)

            row.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = cornerPx
                setColor(task.deadlineFillColorArgb(nowMs))
                setStroke(strokePx, task.deadlineStrokeColorArgb(nowMs))
            }

            val primaryColor = getColor(if (useLightText) R.color.widget_on_blue_primary else R.color.text_primary)
            val secondaryColor = getColor(if (useLightText) R.color.widget_on_blue_secondary else R.color.text_secondary)
            val timeColor = getColor(if (useLightText) R.color.widget_on_blue_primary else R.color.accent)

            val titleView = row.findViewById<TextView>(R.id.item_task_title)
            val takeTimeView = row.findViewById<TextView>(R.id.item_task_take_time)
            val deadlineView = row.findViewById<TextView>(R.id.item_task_deadline)
            val toggleBtn = row.findViewById<ImageButton>(R.id.btn_item_toggle_subnotes)
            val editBtn = row.findViewById<ImageButton>(R.id.btn_item_edit)
            val doneBtn = row.findViewById<ImageButton>(R.id.btn_item_done)
            val subnotesView = row.findViewById<TextView>(R.id.item_task_subnotes)
            val subtasksContainer = row.findViewById<LinearLayout>(R.id.item_task_subtasks_container)

            titleView.text = task.title
            titleView.setTextColor(primaryColor)

            takeTimeView.text = task.formattedTakeTime()
            takeTimeView.setTextColor(timeColor)

            deadlineView.text = "· ${task.formattedDeadline(nowMs)}"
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
                    currentState = repo.toggleTaskSubNotes(task.id)
                    renderTasks(currentState)
                }

                if (task.isSubNotesVisible && task.description.isNotBlank()) {
                    subnotesView.visibility = View.VISIBLE
                    subnotesView.text = task.description
                    subnotesView.setTextColor(secondaryColor)
                } else {
                    subnotesView.visibility = View.GONE
                }

                val orderedSubs = task.orderedSubTasks
                if (task.isSubNotesVisible && orderedSubs.isNotEmpty()) {
                    subtasksContainer.visibility = View.VISIBLE
                    subtasksContainer.removeAllViews()
                    for (sub in orderedSubs) {
                        subtasksContainer.addView(
                            buildSubTaskRow(task.id, sub, useLightText, primaryColor, timeColor, dp)
                        )
                    }
                } else {
                    subtasksContainer.visibility = View.GONE
                    subtasksContainer.removeAllViews()
                }
            } else {
                toggleBtn.visibility = View.GONE
                subnotesView.visibility = View.GONE
                subtasksContainer.visibility = View.GONE
                subtasksContainer.removeAllViews()
            }

            editBtn.setImageResource(if (useLightText) R.drawable.ic_edit_white else R.drawable.ic_edit)
            editBtn.setOnClickListener { showTaskEditorDialog(task) }

            doneBtn.setImageResource(if (useLightText) R.drawable.ic_done_white else R.drawable.ic_done_dark)
            doneBtn.setOnClickListener {
                currentState = repo.deleteTask(task.id)
                renderTasks(currentState)
            }

            tasksListContainer.addView(row)
        }
    }

    private fun buildSubTaskRow(
        parentTaskId: String,
        subTask: SubTask,
        useLightText: Boolean,
        primaryColor: Int,
        timeColor: Int,
        dp: Float
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((4 * dp).toInt(), (5 * dp).toInt(), (4 * dp).toInt(), (5 * dp).toInt())
            // Checked subtasks stay visible at the bottom of the task's subtasks, dimmed
            alpha = if (subTask.done) 0.48f else 1.0f
        }

        val checkbox = ImageView(this).apply {
            val iconRes = when {
                subTask.done && useLightText -> R.drawable.ic_checkbox_on_white
                subTask.done -> R.drawable.ic_checkbox_on
                useLightText -> R.drawable.ic_checkbox_off_white
                else -> R.drawable.ic_checkbox_off
            }
            setImageResource(iconRes)
            layoutParams = LinearLayout.LayoutParams((20 * dp).toInt(), (20 * dp).toInt())
        }

        val titleView = TextView(this).apply {
            text = subTask.title
            textSize = 13.5f
            setTextColor(primaryColor)
            paintFlags = if (subTask.done) {
                Paint.ANTI_ALIAS_FLAG or Paint.STRIKE_THRU_TEXT_FLAG
            } else {
                Paint.ANTI_ALIAS_FLAG
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = (8 * dp).toInt()
            }
        }

        val timeView = TextView(this).apply {
            text = subTask.formattedTakeTime()
            textSize = 11.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(timeColor)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = (8 * dp).toInt() }
        }

        row.addView(checkbox)
        row.addView(titleView)
        row.addView(timeView)
        row.setOnClickListener {
            currentState = repo.toggleSubTaskDone(parentTaskId, subTask.id)
            renderTasks(currentState)
        }
        return row
    }

    private fun showTaskEditorDialog(existing: TaskNote?) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_task_editor, null)
        val binder = TaskFormBinder(this, view, existing)

        val dialog = AlertDialog.Builder(this)
            .setView(view)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val form = binder.readFormOrNull() ?: return@setOnClickListener
                currentState = if (existing == null) {
                    repo.addTask(
                        title = form.title,
                        description = form.description,
                        takeTimeMinutes = form.takeTimeMinutes,
                        deadlineAtMs = form.deadlineAtMs,
                        subtasks = form.subtasks
                    )
                } else {
                    repo.updateTask(
                        taskId = existing.id,
                        title = form.title,
                        description = form.description,
                        takeTimeMinutes = form.takeTimeMinutes,
                        deadlineAtMs = form.deadlineAtMs,
                        subtasks = form.subtasks
                    )
                }
                renderTasks(currentState)
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    companion object {
        const val EXTRA_EDIT_TASK_ID = "extra_edit_task_id"
    }
}
