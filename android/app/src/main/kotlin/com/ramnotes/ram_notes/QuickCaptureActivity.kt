package com.ramnotes.ram_notes

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import com.ramnotes.ram_notes.data.RamNotesRepository

/**
 * Translucent floating add-task overlay launched by a bucket widget `+` button or Quick Settings tile.
 */
class QuickCaptureActivity : Activity() {

    private lateinit var binder: TaskFormBinder
    private var submitted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        )
        setContentView(R.layout.activity_quick_capture)

        val scrim = findViewById<View>(R.id.quick_capture_scrim)
        val formView = findViewById<View>(R.id.quick_capture_form)
        val cancelBtn = findViewById<View>(R.id.quick_capture_cancel)
        val saveBtn = findViewById<View>(R.id.quick_capture_save)

        val repo = RamNotesRepository.getInstance(applicationContext)
        val state = repo.loadState()
        val initialBucketId = intent.getStringExtra(EXTRA_BUCKET_ID)

        binder = TaskFormBinder(
            context = this,
            rootView = formView,
            existing = null,
            buckets = state.buckets,
            initialBucketId = initialBucketId
        )

        scrim.setOnClickListener { closeOverlay() }
        cancelBtn.setOnClickListener { closeOverlay() }
        saveBtn.setOnClickListener { submitAndClose() }

        binder.titleInput.requestFocus()
        binder.titleInput.post { showKeyboard() }
    }

    private fun showKeyboard() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.show(WindowInsets.Type.ime())
        }
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(binder.titleInput, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun submitAndClose() {
        if (submitted) return
        val form = binder.readFormOrNull() ?: return
        submitted = true
        RamNotesRepository.getInstance(applicationContext).addTask(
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
    }
}
