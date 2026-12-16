package com.ramnotes.ram_notes

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.Toast
import com.ramnotes.ram_notes.data.RamNotesRepository
import com.ramnotes.ram_notes.data.parseCaptureInput

/**
 * Translucent floating 1-line quick-capture overlay launched by widget `+` or Quick Settings tile.
 * Never starts MainActivity or appears in Recent Apps.
 */
class QuickCaptureActivity : Activity() {

    private lateinit var inputField: EditText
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
        val sendBtn = findViewById<ImageButton>(R.id.quick_capture_send)
        inputField = findViewById(R.id.quick_capture_edit)

        scrim.setOnClickListener { closeOverlay() }
        sendBtn.setOnClickListener { submitAndClose() }

        inputField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val isKeeper = parseCaptureInput(s?.toString().orEmpty()).isKeeper
                sendBtn.setColorFilter(
                    getColor(if (isKeeper) R.color.keeper_tint else R.color.widget_accent)
                )
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        inputField.setOnEditorActionListener { _, actionId, event ->
            val isEnter = event != null &&
                event.keyCode == KeyEvent.KEYCODE_ENTER &&
                event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_SEND ||
                isEnter
            ) {
                submitAndClose()
                true
            } else {
                false
            }
        }

        inputField.requestFocus()
        inputField.post { showKeyboard() }
    }

    private fun showKeyboard() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.show(WindowInsets.Type.ime())
        }
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(inputField, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun submitAndClose() {
        if (submitted) return
        val raw = inputField.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) {
            closeOverlay()
            return
        }
        submitted = true
        val result = RamNotesRepository.getInstance(applicationContext).addCapture(raw)
        if (result.savedAsKeeper) {
            Toast.makeText(applicationContext, "Saved to Keepers", Toast.LENGTH_SHORT).show()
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
}
