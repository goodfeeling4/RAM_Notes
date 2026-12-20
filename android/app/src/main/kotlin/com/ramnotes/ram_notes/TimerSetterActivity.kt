package com.ramnotes.ram_notes

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.TimePicker
import android.widget.Toast
import com.ramnotes.ram_notes.data.RamNotesRepository
import com.ramnotes.ram_notes.data.formatMinutesLabel

/**
 * Translucent floating scrollable time-setter overlay (Concept E2):
 * pairs a live right-to-left color wave header ribbon with the 24-hour spinner TimePicker
 * (hours & minutes only, no AM/PM) and color-coded frequent duration chips.
 */
class TimerSetterActivity : Activity() {

    private lateinit var picker: TimePicker
    private lateinit var previewLabel: TextView
    private lateinit var zoneHintLabel: TextView
    private lateinit var startBtn: TextView
    private lateinit var waveHeader: ImageView
    private lateinit var freqChips: List<TextView>
    private var frequentMinutes: List<Int> = emptyList()
    private var currentWaveBitmap: Bitmap? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_timer_setter)

        val repo = RamNotesRepository.getInstance(applicationContext)
        val currentMinutes = repo.loadState().timer.durationMinutes.coerceIn(1, 23 * 60 + 59)
        frequentMinutes = repo.getFrequentTimerPresets(4)

        val scrim = findViewById<View>(R.id.timer_setter_scrim)
        val card = findViewById<View>(R.id.timer_setter_card)
        val cancelBtn = findViewById<View>(R.id.timer_setter_cancel)
        startBtn = findViewById(R.id.timer_setter_start)
        previewLabel = findViewById(R.id.timer_setter_preview)
        zoneHintLabel = findViewById(R.id.timer_setter_zone_hint)
        waveHeader = findViewById(R.id.timer_setter_wave_header)
        picker = findViewById(R.id.timer_setter_picker)

        // Clip the wave header neatly to the rounded 20dp card outline.
        card.clipToOutline = true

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

    override fun onDestroy() {
        waveHeader.setImageDrawable(null)
        currentWaveBitmap?.recycle()
        currentWaveBitmap = null
        super.onDestroy()
    }

    private fun selectedMinutes(): Int = picker.hour * 60 + picker.minute

    private fun isNightMode(): Boolean {
        val mode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mode != Configuration.UI_MODE_NIGHT_NO
    }

    private fun buildPillDrawable(color: Int, fillAlpha: Float, strokeAlpha: Float, radiusDp: Float): GradientDrawable {
        val density = resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * density
            setColor(TimerColorWave.withAlpha(color, fillAlpha))
            setStroke((1f * density).toInt().coerceAtLeast(1), TimerColorWave.withAlpha(color, strokeAlpha))
        }
    }

    private fun updatePreviewAndChips() {
        val total = selectedMinutes()
        val isDark = isNightMode()
        val safeTotal = total.coerceAtLeast(1)
        val activeColor = TimerColorWave.COLOR_BLUE
        val activeTextColor = TimerColorWave.readableTextColor(activeColor, isDark)

        previewLabel.text = if (total > 0) formatMinutesLabel(total) else "0m"
        previewLabel.background = buildPillDrawable(activeColor, if (isDark) 0.24f else 0.16f, 0.55f, 14f)
        previewLabel.setTextColor(activeTextColor)

        zoneHintLabel.text = if (total > 0) {
            val waves = TimerColorWave.waveCountForMinutes(safeTotal.toFloat())
            val waveText = if (waves % 1f == 0f) waves.toInt().toString() else "%.1f".format(waves)
            "$waveText waves (1 wave = 2m) · scroll hours & minutes (no AM/PM)"
        } else {
            "Pick at least 1 minute"
        }

        startBtn.background = buildPillDrawable(activeColor, if (isDark) 0.26f else 0.16f, 0.60f, 14f)
        startBtn.setTextColor(activeTextColor)

        // Update E2 wave header bitmap (full Red 0% -> Blue 100% spectrum)
        val headerWidth = resources.displayMetrics.widthPixels.coerceIn(480, 960)
        val headerHeight = (56f * resources.displayMetrics.density).toInt().coerceIn(96, 180)
        val nextBitmap = TimerColorWave.renderEditorHeaderWaveBitmap(
            width = headerWidth,
            height = headerHeight,
            durationMinutes = safeTotal,
            isDark = isDark
        )
        waveHeader.setImageBitmap(nextBitmap)
        currentWaveBitmap?.recycle()
        currentWaveBitmap = nextBitmap

        // Keep preset chips neutral/blue-selected so color strictly reflects % remaining during countdown
        val neutralFill = if (isDark) 0xFF94A3B8.toInt() else 0xFF475569.toInt()
        for ((index, chip) in freqChips.withIndex()) {
            val mins = frequentMinutes.getOrNull(index) ?: continue
            val selected = mins == total
            chip.background = buildPillDrawable(
                color = if (selected) activeColor else neutralFill,
                fillAlpha = when {
                    selected && isDark -> 0.28f
                    selected -> 0.20f
                    isDark -> 0.12f
                    else -> 0.08f
                },
                strokeAlpha = if (selected) 0.85f else 0.28f,
                radiusDp = 12f
            )
            chip.setTextColor(
                if (selected) activeTextColor else getColor(R.color.text_primary)
            )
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
