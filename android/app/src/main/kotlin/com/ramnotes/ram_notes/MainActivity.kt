package com.ramnotes.ram_notes

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Paint
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.ramnotes.ram_notes.data.AppMode
import com.ramnotes.ram_notes.data.AppThemePreference
import com.ramnotes.ram_notes.data.CaptureItem
import com.ramnotes.ram_notes.data.CaptureKind
import com.ramnotes.ram_notes.data.HotState
import com.ramnotes.ram_notes.data.NowCard
import com.ramnotes.ram_notes.data.RamNotesRepository
import com.ramnotes.ram_notes.data.RecallPrompt
import com.ramnotes.ram_notes.data.RunwayTimerState
import com.ramnotes.ram_notes.data.parseCaptureInput

class MainActivity : Activity() {

    private lateinit var repo: RamNotesRepository
    private lateinit var currentState: HotState
    private var appliedTheme: AppThemePreference = AppThemePreference.system

    private val mainHandler = Handler(Looper.getMainLooper())
    private val runwayTickRunnable = object : Runnable {
        override fun run() {
            if (!::currentState.isInitialized) return
            val timer = currentState.nowCard.timer
            if (!timer.isRunning) return
            val nowMs = System.currentTimeMillis()
            renderRunwayTimerOnly(timer, nowMs)
            if (timer.isCompleted(nowMs)) {
                currentState = repo.toggleTimerRunning()
                renderAll(currentState)
            } else {
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    private val stateListener: (HotState) -> Unit = { newState ->
        mainHandler.post {
            if (!isDestroyed) {
                currentState = newState
                renderAll(newState)
            }
        }
    }

    // Header & Containers
    private lateinit var headerCountPill: TextView
    private lateinit var btnModeFocus: TextView
    private lateinit var btnModeStudy: TextView
    private lateinit var oemHintBanner: View
    private lateinit var focusViewContainer: View
    private lateinit var studyViewContainer: View

    // Focus Views
    private lateinit var btnClearNow: View
    private lateinit var nowTitleEdit: EditText
    private lateinit var runwayCountdown: TextView
    private lateinit var runwayExitCue: TextView
    private lateinit var btnRunwayPlayPause: ImageButton
    private lateinit var btnRunwayReset: ImageButton
    private lateinit var runwayProgress: ProgressBar
    private lateinit var runwayPresetsRow: View
    private lateinit var presetViews: Map<Int, TextView>
    private lateinit var nowStepsContainer: LinearLayout
    private lateinit var nowAddStepEdit: EditText
    private lateinit var nowResumeStrip: TextView
    private lateinit var quickCaptureInput: EditText
    private lateinit var btnQuickCaptureSubmit: ImageButton
    private lateinit var keeperPrefixHint: TextView
    private lateinit var parkingSubtitle: TextView
    private lateinit var parkingOverflowBadge: TextView
    private lateinit var parkingEmptyCard: View
    private lateinit var parkingListContainer: LinearLayout

    // Study Views
    private lateinit var synthesisHeaderLabel: TextView
    private lateinit var synthesisTopicEdit: EditText
    private lateinit var synthesisLinesContainer: LinearLayout
    private lateinit var synthesisAddLineEdit: EditText
    private lateinit var btnAddRecall: View
    private lateinit var recallEmptyHint: View
    private lateinit var recallListContainer: LinearLayout
    private lateinit var studyGapInput: EditText
    private lateinit var studyGapsContainer: LinearLayout
    private lateinit var btnAddScaffold: View
    private lateinit var scaffoldEmptyHint: View
    private lateinit var studyScaffoldContainer: LinearLayout

    private val revealedRecallIds = mutableSetOf<String>()
    private var suppressFocusCommits = false

    override fun onCreate(savedInstanceState: Bundle?) {
        repo = RamNotesRepository.getInstance(applicationContext)
        currentState = repo.loadAndSync()
        appliedTheme = currentState.themePreference
        when (appliedTheme) {
            AppThemePreference.light -> setTheme(R.style.Theme_RamNotes_Light)
            AppThemePreference.dark -> setTheme(R.style.Theme_RamNotes_Dark)
            AppThemePreference.system -> setTheme(R.style.Theme_RamNotes)
        }

        super.onCreate(savedInstanceState)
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

        bindViews()
        setupInteractions()
        renderAll(currentState)
    }

    override fun onStart() {
        super.onStart()
        repo.addListener(stateListener)
        currentState = repo.loadAndSync()
        renderAll(currentState)
        scheduleRunwayTickIfNeeded()
    }

    override fun onPause() {
        super.onPause()
        commitPendingTextEdits()
    }

    override fun onStop() {
        super.onStop()
        mainHandler.removeCallbacks(runwayTickRunnable)
        repo.removeListener(stateListener)
    }

    private fun commitPendingTextEdits() {
        if (!::currentState.isInitialized) return
        if (currentState.mode == AppMode.focus) {
            commitNowTitle()
        } else {
            commitSynthesisTopic()
        }
    }

    private fun bindViews() {
        headerCountPill = findViewById(R.id.header_count_pill)
        btnModeFocus = findViewById(R.id.btn_mode_focus)
        btnModeStudy = findViewById(R.id.btn_mode_study)
        oemHintBanner = findViewById(R.id.oem_hint_banner)
        focusViewContainer = findViewById(R.id.focus_view_container)
        studyViewContainer = findViewById(R.id.study_view_container)

        btnClearNow = findViewById(R.id.btn_clear_now)
        nowTitleEdit = findViewById(R.id.now_title_edit)
        runwayCountdown = findViewById(R.id.runway_countdown)
        runwayExitCue = findViewById(R.id.runway_exit_cue)
        btnRunwayPlayPause = findViewById(R.id.btn_runway_play_pause)
        btnRunwayReset = findViewById(R.id.btn_runway_reset)
        runwayProgress = findViewById(R.id.runway_progress)
        runwayPresetsRow = findViewById(R.id.runway_presets_row)
        presetViews = mapOf(
            15 to findViewById(R.id.preset_15),
            25 to findViewById(R.id.preset_25),
            45 to findViewById(R.id.preset_45),
            60 to findViewById(R.id.preset_60)
        )
        nowStepsContainer = findViewById(R.id.now_steps_container)
        nowAddStepEdit = findViewById(R.id.now_add_step_edit)
        nowResumeStrip = findViewById(R.id.now_resume_strip)
        quickCaptureInput = findViewById(R.id.quick_capture_input)
        btnQuickCaptureSubmit = findViewById(R.id.btn_quick_capture_submit)
        keeperPrefixHint = findViewById(R.id.keeper_prefix_hint)
        parkingSubtitle = findViewById(R.id.parking_subtitle)
        parkingOverflowBadge = findViewById(R.id.parking_overflow_badge)
        parkingEmptyCard = findViewById(R.id.parking_empty_card)
        parkingListContainer = findViewById(R.id.parking_list_container)

        synthesisHeaderLabel = findViewById(R.id.synthesis_header_label)
        synthesisTopicEdit = findViewById(R.id.synthesis_topic_edit)
        synthesisLinesContainer = findViewById(R.id.synthesis_lines_container)
        synthesisAddLineEdit = findViewById(R.id.synthesis_add_line_edit)
        btnAddRecall = findViewById(R.id.btn_add_recall)
        recallEmptyHint = findViewById(R.id.recall_empty_hint)
        recallListContainer = findViewById(R.id.recall_list_container)
        studyGapInput = findViewById(R.id.study_gap_input)
        studyGapsContainer = findViewById(R.id.study_gaps_container)
        btnAddScaffold = findViewById(R.id.btn_add_scaffold)
        scaffoldEmptyHint = findViewById(R.id.scaffold_empty_hint)
        studyScaffoldContainer = findViewById(R.id.study_scaffold_container)
    }

    private fun setupInteractions() {
        btnModeFocus.setOnClickListener {
            commitPendingTextEdits()
            currentState = repo.setMode(AppMode.focus)
            renderAll(currentState)
        }
        btnModeStudy.setOnClickListener {
            commitPendingTextEdits()
            currentState = repo.setMode(AppMode.study)
            renderAll(currentState)
        }

        findViewById<View>(R.id.btn_search_keepers).setOnClickListener {
            SearchKeepersDialog.show(this, repo) {
                currentState = repo.loadAndSync()
                renderAll(currentState)
            }
        }
        findViewById<View>(R.id.btn_oem_setup).setOnClickListener { openOemSetup() }
        findViewById<View>(R.id.btn_oem_banner_fix).setOnClickListener { openOemSetup() }
        findViewById<View>(R.id.btn_oem_banner_dismiss).setOnClickListener {
            currentState = repo.dismissOemHint()
            renderAll(currentState)
        }

        // NOW Card
        findViewById<View>(R.id.btn_clear_now).setOnClickListener {
            currentState = repo.overwriteNowCard()
            renderAll(currentState)
        }
        setOnDoneAction(nowTitleEdit) {
            commitNowTitle()
        }
        nowTitleEdit.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus && !suppressFocusCommits) commitNowTitle()
        }

        btnRunwayPlayPause.setOnClickListener {
            commitNowTitle()
            currentState = repo.toggleTimerRunning()
            renderAll(currentState)
            scheduleRunwayTickIfNeeded()
        }
        btnRunwayReset.setOnClickListener {
            currentState = repo.resetTimer()
            renderAll(currentState)
            scheduleRunwayTickIfNeeded()
        }
        for ((minutes, chip) in presetViews) {
            chip.setOnClickListener {
                currentState = repo.setTimerPreset(minutes)
                renderAll(currentState)
                scheduleRunwayTickIfNeeded()
            }
        }

        setOnDoneAction(nowAddStepEdit) {
            val text = nowAddStepEdit.text?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                commitNowTitle()
                nowAddStepEdit.setText("")
                currentState = repo.addNowStep(text)
                renderAll(currentState)
            }
        }

        nowResumeStrip.setOnClickListener { showResumeStripDialog() }

        // Quick Capture Bar
        quickCaptureInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val parsed = parseCaptureInput(s?.toString().orEmpty())
                keeperPrefixHint.visibility = if (parsed.isKeeper) View.VISIBLE else View.GONE
                btnQuickCaptureSubmit.setColorFilter(
                    getColor(if (parsed.isKeeper) R.color.keeper_tint else R.color.accent)
                )
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        setOnDoneAction(quickCaptureInput) { submitQuickCapture() }
        btnQuickCaptureSubmit.setOnClickListener { submitQuickCapture() }

        // Study Mode
        setOnDoneAction(synthesisTopicEdit) { commitSynthesisTopic() }
        synthesisTopicEdit.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus && !suppressFocusCommits) commitSynthesisTopic()
        }
        setOnDoneAction(synthesisAddLineEdit) {
            val line = synthesisAddLineEdit.text?.toString()?.trim().orEmpty()
            if (line.isNotEmpty()) {
                synthesisAddLineEdit.setText("")
                val topic = synthesisTopicEdit.text?.toString().orEmpty()
                val nextLines = currentState.study.synthesis.lines + line
                currentState = repo.updateSynthesis(topic, nextLines)
                renderAll(currentState)
            }
        }
        findViewById<View>(R.id.btn_keep_synthesis).setOnClickListener {
            commitSynthesisTopic()
            val res = repo.keepSynthesis()
            if (res.savedAsKeeper) {
                Toast.makeText(this, "Synthesis saved to Keepers", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<View>(R.id.btn_clear_synthesis).setOnClickListener {
            currentState = repo.clearSynthesis()
            renderAll(currentState)
        }

        btnAddRecall.setOnClickListener { showRecallDialog(null) }

        setOnDoneAction(studyGapInput) { submitStudyGap() }
        findViewById<View>(R.id.btn_study_gap_submit).setOnClickListener { submitStudyGap() }

        btnAddScaffold.setOnClickListener { showScaffoldDialog() }
    }

    private fun openOemSetup() {
        OemSetupDialog.show(this, currentState.themePreference) { newPref ->
            if (newPref != currentState.themePreference) {
                currentState = repo.setThemePreference(newPref)
                recreate()
            }
        }
    }

    private fun commitNowTitle() {
        val text = nowTitleEdit.text?.toString().orEmpty()
        if (text != currentState.nowCard.title) {
            currentState = repo.updateNowTitle(text)
            renderHeader(currentState)
        }
    }

    private fun commitSynthesisTopic() {
        val topic = synthesisTopicEdit.text?.toString().orEmpty()
        if (topic != currentState.study.synthesis.topic) {
            currentState = repo.updateSynthesis(topic, currentState.study.synthesis.lines)
        }
    }

    private fun submitQuickCapture() {
        val raw = quickCaptureInput.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) return
        quickCaptureInput.setText("")
        val res = repo.addCapture(raw, CaptureKind.parkingLot)
        currentState = res.state
        if (res.savedAsKeeper) {
            Toast.makeText(this, "Saved to Keepers", Toast.LENGTH_SHORT).show()
        }
        renderAll(currentState)
    }

    private fun submitStudyGap() {
        val raw = studyGapInput.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) return
        studyGapInput.setText("")
        val res = repo.addCapture(raw, CaptureKind.studyGap)
        currentState = res.state
        if (res.savedAsKeeper) {
            Toast.makeText(this, "Saved to Keepers", Toast.LENGTH_SHORT).show()
        }
        renderAll(currentState)
    }

    private fun renderAll(state: HotState) {
        suppressFocusCommits = true
        renderHeader(state)

        val isFocus = state.mode == AppMode.focus
        focusViewContainer.visibility = if (isFocus) View.VISIBLE else View.GONE
        studyViewContainer.visibility = if (isFocus) View.GONE else View.VISIBLE

        if (isFocus) {
            renderFocusView(state)
        } else {
            renderStudyView(state)
        }
        suppressFocusCommits = false
        scheduleRunwayTickIfNeeded()
    }

    private fun renderHeader(state: HotState) {
        val count = state.visibleFocusCardCount
        headerCountPill.text = "$count/5"
        headerCountPill.setBackgroundResource(
            if (count >= 5) R.drawable.bg_pill_accent else R.drawable.bg_pill_muted
        )
        headerCountPill.setTextColor(
            getColor(if (count >= 5) R.color.accent else R.color.text_secondary)
        )
        val isFocus = state.mode == AppMode.focus

        btnModeFocus.setBackgroundResource(if (isFocus) R.drawable.bg_pill_accent else 0)
        btnModeFocus.setTextColor(getColor(if (isFocus) R.color.accent else R.color.text_secondary))
        btnModeStudy.setBackgroundResource(if (!isFocus) R.drawable.bg_pill_accent else 0)
        btnModeStudy.setTextColor(getColor(if (!isFocus) R.color.accent else R.color.text_secondary))

        val showOemBanner = !state.hasDismissedOemHint && !OemSetupDialog.isIgnoringBatteryOptimizations(this)
        oemHintBanner.visibility = if (showOemBanner) View.VISIBLE else View.GONE
    }

    private fun renderFocusView(state: HotState) {
        val nowCard = state.nowCard
        btnClearNow.visibility = if (nowCard.title.isNotBlank() || nowCard.steps.isNotEmpty()) {
            View.VISIBLE
        } else {
            View.GONE
        }
        if (!nowTitleEdit.hasFocus() && nowTitleEdit.text?.toString() != nowCard.title) {
            nowTitleEdit.setText(nowCard.title)
        }

        renderRunwayTimerOnly(nowCard.timer, System.currentTimeMillis())
        runwayPresetsRow.visibility = if (nowCard.timer.isRunning) View.GONE else View.VISIBLE

        for ((minutes, chip) in presetViews) {
            val selected = nowCard.timer.durationMinutes == minutes
            chip.setBackgroundResource(if (selected) R.drawable.bg_pill_accent else R.drawable.bg_pill_muted)
            chip.setTextColor(getColor(if (selected) R.color.accent else R.color.text_secondary))
        }

        btnRunwayPlayPause.setImageResource(
            if (nowCard.timer.isRunning) R.drawable.ic_pause else R.drawable.ic_play
        )
        btnRunwayReset.visibility = if (nowCard.timer.hasStarted) View.VISIBLE else View.GONE

        // Steps (max 3)
        nowStepsContainer.removeAllViews()
        val inflater = LayoutInflater.from(this)
        for (step in nowCard.steps) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, 4, 0, 4)
            }
            val check = CheckBox(this).apply {
                isChecked = step.done
                text = step.text
                textSize = 14f
                setTextColor(getColor(if (step.done) R.color.text_secondary else R.color.text_primary))
                paintFlags = if (step.done) {
                    Paint.ANTI_ALIAS_FLAG or Paint.STRIKE_THRU_TEXT_FLAG
                } else {
                    Paint.ANTI_ALIAS_FLAG
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    currentState = repo.toggleNowStep(step.id)
                    renderAll(currentState)
                }
            }
            val removeBtn = ImageButton(this).apply {
                setImageResource(R.drawable.ic_close)
                setBackgroundResource(0)
                setPadding(12, 12, 12, 12)
                contentDescription = "Remove step"
                setOnClickListener {
                    currentState = repo.removeNowStep(step.id)
                    renderAll(currentState)
                }
            }
            row.addView(check)
            row.addView(removeBtn)
            nowStepsContainer.addView(row)
        }
        nowAddStepEdit.visibility = if (nowCard.steps.size >= NowCard.MAX_STEPS) View.GONE else View.VISIBLE

        val resumeLine = nowCard.formattedResumeLine
        if (resumeLine.isNotBlank()) {
            nowResumeStrip.text = resumeLine
            nowResumeStrip.setTextColor(getColor(R.color.text_primary))
        } else {
            nowResumeStrip.text = "Stopped at… (tap to record)"
            nowResumeStrip.setTextColor(getColor(R.color.text_dimmed))
        }

        // Parking Lot (max 4 visible)
        val visibleParking = state.visibleParkingLot
        val overflow = state.parkingOverflowCount
        parkingSubtitle.text = "${visibleParking.size}/4 · fades Day 3–5"
        if (overflow > 0) {
            parkingOverflowBadge.text = "+$overflow queued"
            parkingOverflowBadge.visibility = View.VISIBLE
        } else {
            parkingOverflowBadge.visibility = View.GONE
        }

        parkingEmptyCard.visibility = if (visibleParking.isEmpty()) View.VISIBLE else View.GONE
        parkingListContainer.removeAllViews()
        val nowMs = System.currentTimeMillis()
        for (item in visibleParking) {
            parkingListContainer.addView(createCaptureItemRow(inflater, item, nowMs, allowPromote = true))
        }
    }

    private fun renderRunwayTimerOnly(timer: RunwayTimerState, nowMs: Long) {
        runwayCountdown.text = timer.formattedRemaining(nowMs)
        val percent = (timer.progress(nowMs) * 100f).toInt().coerceIn(0, 100)
        runwayProgress.progress = percent

        val isAmber = timer.isFinalFiveMinutes(nowMs) || timer.isCompleted(nowMs)
        runwayProgress.progressDrawable = getDrawable(
            if (isAmber) R.drawable.progress_runway_amber else R.drawable.progress_runway_teal
        )
        when {
            timer.isCompleted(nowMs) -> {
                runwayExitCue.text = "Runway ended · wrap up"
                runwayExitCue.visibility = View.VISIBLE
            }
            timer.isFinalFiveMinutes(nowMs) -> {
                runwayExitCue.text = "Find a clean exit"
                runwayExitCue.visibility = View.VISIBLE
            }
            else -> runwayExitCue.visibility = View.GONE
        }
    }

    private fun scheduleRunwayTickIfNeeded() {
        mainHandler.removeCallbacks(runwayTickRunnable)
        if (::currentState.isInitialized && currentState.nowCard.timer.isRunning) {
            mainHandler.postDelayed(runwayTickRunnable, 1000L)
        }
    }

    private fun renderStudyView(state: HotState) {
        val inflater = LayoutInflater.from(this)
        val synth = state.study.synthesis
        synthesisHeaderLabel.text = "1-CARD SYNTHESIS · ${synth.lines.size}/5"
        if (!synthesisTopicEdit.hasFocus() && synthesisTopicEdit.text?.toString() != synth.topic) {
            synthesisTopicEdit.setText(synth.topic)
        }

        synthesisLinesContainer.removeAllViews()
        synth.lines.forEachIndexed { idx, line ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(4, 4, 0, 4)
            }
            val tv = TextView(this).apply {
                text = "• $line"
                textSize = 13f
                setTextColor(getColor(R.color.text_primary))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val removeBtn = ImageButton(this).apply {
                setImageResource(R.drawable.ic_close)
                setBackgroundResource(0)
                setPadding(10, 10, 10, 10)
                setOnClickListener {
                    val next = synth.lines.toMutableList().apply { removeAt(idx) }
                    currentState = repo.updateSynthesis(synth.topic, next)
                    renderAll(currentState)
                }
            }
            row.addView(tv)
            row.addView(removeBtn)
            synthesisLinesContainer.addView(row)
        }
        synthesisAddLineEdit.visibility = if (synth.lines.size >= 5) View.GONE else View.VISIBLE

        // Recall Prompts (max 2)
        val prompts = state.study.recallPrompts
        btnAddRecall.visibility = if (prompts.size >= 2) View.GONE else View.VISIBLE
        recallEmptyHint.visibility = if (prompts.isEmpty()) View.VISIBLE else View.GONE
        recallListContainer.removeAllViews()
        for (prompt in prompts) {
            recallListContainer.addView(createRecallCard(prompt))
        }

        // Understanding Gaps (max 4 visible)
        val nowMs = System.currentTimeMillis()
        studyGapsContainer.removeAllViews()
        for (item in state.activeStudyGaps.take(HotState.MAX_VISIBLE_STUDY_GAPS)) {
            studyGapsContainer.addView(createCaptureItemRow(inflater, item, nowMs, allowPromote = false))
        }

        // Temporary Scaffold (max 1 visible)
        val scaffolds = state.activeStudyScaffolds.take(HotState.MAX_VISIBLE_STUDY_SCAFFOLDS)
        scaffoldEmptyHint.visibility = if (scaffolds.isEmpty()) View.VISIBLE else View.GONE
        btnAddScaffold.visibility = if (scaffolds.isEmpty()) View.VISIBLE else View.GONE
        studyScaffoldContainer.removeAllViews()
        for (item in scaffolds) {
            studyScaffoldContainer.addView(createCaptureItemRow(inflater, item, nowMs, allowPromote = false))
        }
    }

    private fun createCaptureItemRow(
        inflater: LayoutInflater,
        item: CaptureItem,
        nowMs: Long,
        allowPromote: Boolean
    ): View {
        val row = inflater.inflate(R.layout.item_parking_lot, parkingListContainer, false)
        val titleView = row.findViewById<TextView>(R.id.item_title)
        val textView = row.findViewById<TextView>(R.id.item_text)
        val ageView = row.findViewById<TextView>(R.id.item_age)
        val promoteBtn = row.findViewById<ImageButton>(R.id.btn_item_promote)
        val keepBtn = row.findViewById<ImageButton>(R.id.btn_item_keep)
        val dismissBtn = row.findViewById<ImageButton>(R.id.btn_item_dismiss)

        val dimmed = item.isDimmed(nowMs)
        if (item.title.isNotBlank()) {
            titleView.visibility = View.VISIBLE
            titleView.text = item.title
            titleView.setTextColor(getColor(if (dimmed) R.color.text_dimmed else R.color.text_primary))
        }
        textView.text = item.text
        textView.setTextColor(getColor(if (dimmed) R.color.text_dimmed else R.color.text_primary))
        ageView.text = item.ageLabel(nowMs)
        ageView.setTextColor(getColor(if (dimmed) R.color.text_dimmed else R.color.text_secondary))

        if (allowPromote) {
            promoteBtn.visibility = View.VISIBLE
            promoteBtn.setOnClickListener {
                currentState = repo.promoteToNow(item.id)
                renderAll(currentState)
            }
        } else {
            promoteBtn.visibility = View.GONE
        }

        keepBtn.setOnClickListener {
            currentState = repo.keepActiveItem(item.id)
            Toast.makeText(this, "Saved to Keepers", Toast.LENGTH_SHORT).show()
            renderAll(currentState)
        }
        dismissBtn.setOnClickListener {
            currentState = repo.dismissActiveItem(item.id)
            renderAll(currentState)
        }
        return row
    }

    private fun createRecallCard(prompt: RecallPrompt): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card_surface)
            setPadding(36, 28, 28, 28)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 20 }
        }
        val qView = TextView(this).apply {
            text = "Q: ${prompt.question}"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.text_primary))
        }
        val revealed = revealedRecallIds.contains(prompt.id)
        val aView = TextView(this).apply {
            text = if (revealed) "A: ${prompt.answer.ifBlank { "(no answer)" }}" else "Tap to reveal answer"
            textSize = 13f
            setTextColor(getColor(if (revealed) R.color.keeper_tint else R.color.text_secondary))
            setPadding(0, 12, 0, 8)
        }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.END
        }
        val editBtn = TextView(this).apply {
            text = "Edit"
            textSize = 12f
            setTextColor(getColor(R.color.accent))
            setPadding(16, 8, 16, 8)
            setOnClickListener { showRecallDialog(prompt) }
        }
        val deleteBtn = TextView(this).apply {
            text = "Delete"
            textSize = 12f
            setTextColor(getColor(R.color.text_secondary))
            setPadding(16, 8, 8, 8)
            setOnClickListener {
                revealedRecallIds.remove(prompt.id)
                currentState = repo.deleteRecallPrompt(prompt.id)
                renderAll(currentState)
            }
        }
        actions.addView(editBtn)
        actions.addView(deleteBtn)
        card.addView(qView)
        card.addView(aView)
        card.addView(actions)

        card.setOnClickListener {
            if (revealedRecallIds.contains(prompt.id)) {
                revealedRecallIds.remove(prompt.id)
            } else {
                revealedRecallIds.add(prompt.id)
            }
            renderAll(currentState)
        }
        return card
    }

    private fun showResumeStripDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_resume_strip, null)
        val stoppedInput = view.findViewById<EditText>(R.id.resume_stopped_at_input)
        val nextInput = view.findViewById<EditText>(R.id.resume_next_step_input)
        stoppedInput.setText(currentState.nowCard.resumeStoppedAt)
        nextInput.setText(currentState.nowCard.resumeNextStep)

        AlertDialog.Builder(this)
            .setView(view)
            .setPositiveButton("Save") { _, _ ->
                currentState = repo.updateResumeStrip(
                    stoppedInput.text?.toString().orEmpty(),
                    nextInput.text?.toString().orEmpty()
                )
                renderAll(currentState)
            }
            .setNeutralButton("Clear") { _, _ ->
                currentState = repo.updateResumeStrip("", "")
                renderAll(currentState)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showRecallDialog(existing: RecallPrompt?) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_recall_prompt, null)
        val qInput = view.findViewById<EditText>(R.id.recall_question_input)
        val aInput = view.findViewById<EditText>(R.id.recall_answer_input)
        if (existing != null) {
            qInput.setText(existing.question)
            aInput.setText(existing.answer)
        }
        AlertDialog.Builder(this)
            .setView(view)
            .setPositiveButton("Save") { _, _ ->
                currentState = repo.upsertRecallPrompt(
                    id = existing?.id,
                    question = qInput.text?.toString().orEmpty(),
                    answer = aInput.text?.toString().orEmpty()
                )
                renderAll(currentState)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showScaffoldDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_scaffold, null)
        val titleInput = view.findViewById<EditText>(R.id.scaffold_title_input)
        val bodyInput = view.findViewById<EditText>(R.id.scaffold_body_input)
        AlertDialog.Builder(this)
            .setView(view)
            .setPositiveButton("Add") { _, _ ->
                currentState = repo.addScaffold(
                    titleInput.text?.toString().orEmpty(),
                    bodyInput.text?.toString().orEmpty()
                )
                renderAll(currentState)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun setOnDoneAction(editText: EditText, action: () -> Unit) {
        editText.setOnEditorActionListener { _, actionId, event ->
            val isEnter = event != null &&
                event.keyCode == KeyEvent.KEYCODE_ENTER &&
                event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_SEND ||
                isEnter
            ) {
                action()
                true
            } else {
                false
            }
        }
    }
}
