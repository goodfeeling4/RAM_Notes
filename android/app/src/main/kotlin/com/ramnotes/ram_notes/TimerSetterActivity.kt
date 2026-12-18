package com.ramnotes.ram_notes

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.TimePicker
import android.widget.Toast
import com.ramnotes.ram_notes.data.RamNotesRepository
import com.ramnotes.ram_notes.data.formatMinutesLabel

/**
 * Translucent floating scrollable time-setter overlay launched from the Focus Timer widget
 * or the active timer notification. Reuses the same spinner TimePicker as the task deadline
 * picker, configured in 24-hour mode (hours & minutes only, no AM/PM).
 */
class TimerSetterActivity : Activity() {

    private lateinit var picker: TimePicker
    private lateinit var previewLabel: TextView
    private lateinit var freqChips: List<TextView>
    private var frequentMinutes: List<Int> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_timer_setter)

        val repo = RamNotesRepository.getInstance(applicationContext)
        val currentMinutes = repo.loadState().timer.durationMinutes.coerceIn(1, 23 * 60 + 59)
        frequentMinutes = repo.getFrequentTimerPresets(4)

        val scrim = findViewById<View>(R.id.timer_setter_scrim)
        val cancelBtn = findViewById<View>(R.id.timer_setter_cancel)
        val startBtn = findViewById<View>(R.id.timer_setter_start)
        previewLabel = findViewById(R.id.timer_setter_preview)
        picker = findViewById(R.id.timer_setter_picker)

        freqChips = listOf(
            findViewById(R.id.timer_setter_freq_0),
            findViewById(R.id.timer_setter_freq_1),
            findViewById(R.id.timer_setter_freq_2),
            findViewById(R.id.timer_setter_freq_3)
        )

        picker.setIs24HourView(true)
        picker.hour = (currentMinutes / 60).coerceIn(0, 23)
        picker.minute = (currentMinutes % 60).coerceIn(0, 59)
        picker.setOnTimeChangedListener { _, _, _ -> updatePreviewAndChips() }

        for ((index, chip) in freqChips.withIndex()) {
            val mins = frequentMinutes.getOrNull(index)
            if (mins == null) {
                chip.visibility = View.GONE
            } else {
                chip.visibility = View.VISIBLE
                chip.text = formatMinutesLabel(mins)
                chip.setOnClickListener {
                    val clamped = mins.coerceIn(1, 23 * 60 + 59)
                    picker.hour = clamped / 60
                    picker.minute = clamped % 60
                    updatePreviewAndChips()
                }
            }
        }

        updatePreviewAndChips()

        scrim.setOnClickListener { closeOverlay() }
        cancelBtn.setOnClickListener { closeOverlay() }
        startBtn.setOnClickListener { startSelectedTimer(repo) }
    }

    private fun selectedMinutes(): Int = picker.hour * 60 + picker.minute

    private fun updatePreviewAndChips() {
        val total = selectedMinutes()
        previewLabel.text = if (total > 0) formatMinutesLabel(total) else "0m"
        for ((index, chip) in freqChips.withIndex()) {
            val mins = frequentMinutes.getOrNull(index) ?: continue
            val selected = mins == total
            chip.setBackgroundResource(if (selected) R.drawable.bg_pill_accent else R.drawable.bg_pill_muted)
            chip.setTextColor(getColor(if (selected) R.color.accent else R.color.text_primary))
        }
    }

    private fun startSelectedTimer(repo: RamNotesRepository) {
        val totalMinutes = selectedMinutes()
        if (totalMinutes <= 0) {
            Toast.makeText(this, "Pick at least 1 minute", Toast.LENGTH_SHORT).show()
            return
        }
        repo.startTimerWithDuration(totalMinutes, recordUsage = true)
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
