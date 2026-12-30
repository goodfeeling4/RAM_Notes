package com.ramnotes.ram_notes

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import com.ramnotes.ram_notes.data.RamNotesRepository
import com.ramnotes.ram_notes.data.TaskNote

/**
 * Translucent floating add/edit-task overlay launched by a bucket widget `+` button,
 * tapping a widget task/subtask to edit without opening the main app, or Quick Settings tile.
 */
class QuickCaptureActivity : Activity() {

    private lateinit var binder: TaskFormBinder
    private lateinit var cardView: View
    private var editingTask: TaskNote? = null
    private var editingBucketId: String? = null
    private var submitted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val repo = RamNotesRepository.getInstance(applicationContext)
        val state = repo.loadState()
        val editTaskId = intent.getStringExtra(EXTRA_EDIT_TASK_ID)
        val editSubTaskId = intent.getStringExtra(EXTRA_EDIT_SUBTASK_ID)
        val requestedBucketId = intent.getStringExtra(EXTRA_BUCKET_ID)

        if (!editTaskId.isNullOrBlank()) {
            val ownerBucket = state.findBucketContainingTask(editTaskId)
            val foundTask = ownerBucket?.tasks?.firstOrNull { it.id == editTaskId }
            if (ownerBucket == null || foundTask == null) {
                Toast.makeText(this, "Task no longer exists", Toast.LENGTH_SHORT).show()
                closeOverlay()
                return
            }
            editingTask = foundTask
            editingBucketId = ownerBucket.id
        }

        val isEditing = editingTask != null
        val isEditingSubtask = isEditing && !editSubTaskId.isNullOrBlank()
        val initialSoftState = if (!isEditing || isEditingSubtask) {
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
        } else {
            WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
        }
        @Suppress("DEPRECATION")
        window.setSoftInputMode(initialSoftState or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        setContentView(R.layout.activity_quick_capture)

        val scrim = findViewById<View>(R.id.quick_capture_scrim)
        cardView = findViewById(R.id.quick_capture_card)
        val formView = findViewById<View>(R.id.quick_capture_form)
        val actionsBar = findViewById<View>(R.id.quick_capture_actions)
        val cancelBtn = findViewById<View>(R.id.quick_capture_cancel)
        val saveBtn = findViewById<View>(R.id.quick_capture_save)

        binder = TaskFormBinder(
            context = this,
            rootView = formView,
            existing = editingTask,
            buckets = state.buckets,
            initialBucketId = editingBucketId ?: requestedBucketId,
            initialEditSubTaskId = editSubTaskId
        )

        scrim.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (scrim.height <= 0 || actionsBar.height <= 0) return@addOnLayoutChangeListener
            val maxFormHeight = (
                scrim.height - scrim.paddingTop - scrim.paddingBottom - actionsBar.height
                ).coerceAtLeast(0)
            if (maxFormHeight <= 0) return@addOnLayoutChangeListener
            val lp = formView.layoutParams ?: return@addOnLayoutChangeListener
            val widthSpec = View.MeasureSpec.makeMeasureSpec(
                (scrim.width - scrim.paddingStart - scrim.paddingEnd).coerceAtLeast(0),
                View.MeasureSpec.EXACTLY
            )
            val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            formView.measure(widthSpec, heightSpec)
            val desired = if (formView.measuredHeight > maxFormHeight) {
                maxFormHeight
            } else {
                ViewGroup.LayoutParams.WRAP_CONTENT
            }
            if (lp.height != desired) {
                lp.height = desired
                formView.layoutParams = lp
            }
        }

        scrim.setOnClickListener {
            if (binder.hasUnsavedChanges()) {
                PopupSafetyNet.nudgeUnsavedView(
                    this,
                    cardView,
                    "Unsaved task — tap Save or Cancel"
                )
            } else {
                closeOverlay()
            }
        }
        cancelBtn.setOnClickListener { closeOverlay() }
        saveBtn.setOnClickListener { submitAndClose() }

        if (!isEditing) {
            binder.titleInput.requestFocus()
            binder.titleInput.post { showKeyboard(binder.titleInput) }
        } else if (isEditingSubtask) {
            binder.subtaskTitleInput.post { showKeyboard(binder.subtaskTitleInput) }
        }
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (::binder.isInitialized && binder.hasUnsavedChanges() && ::cardView.isInitialized) {
            PopupSafetyNet.nudgeUnsavedView(
                this,
                cardView,
                "Unsaved task — tap Save or Cancel"
            )
            return
        }
        closeOverlay()
    }

    private fun showKeyboard(target: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.show(WindowInsets.Type.ime())
        }
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun submitAndClose() {
        if (submitted) return
        val form = binder.readFormOrNull() ?: return
        submitted = true
        val repo = RamNotesRepository.getInstance(applicationContext)
        val existing = editingTask
        if (existing == null) {
            repo.addTask(
                title = form.title,
                description = form.description,
                takeTimeMinutes = form.takeTimeMinutes,
                manualTakeTime = form.manualTakeTime,
                deadlineAtMs = form.deadlineAtMs,
                subtasks = form.subtasks,
                bucketId = form.bucketId,
                isImportant = form.isImportant,
                isPinned = form.isPinned
            )
        } else {
            repo.updateTask(
                taskId = existing.id,
                title = form.title,
                description = form.description,
                takeTimeMinutes = form.takeTimeMinutes,
                manualTakeTime = form.manualTakeTime,
                deadlineAtMs = form.deadlineAtMs,
                subtasks = form.subtasks,
                targetBucketId = form.bucketId ?: editingBucketId,
                isImportant = form.isImportant,
                isPinned = form.isPinned
            )
        }
        closeOverlay()
    }

    private fun closeOverlay() {
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        const val EXTRA_BUCKET_ID = "extra_bucket_id"
        const val EXTRA_EDIT_TASK_ID = "extra_edit_task_id"
        const val EXTRA_EDIT_SUBTASK_ID = "extra_edit_subtask_id"
    }
}
