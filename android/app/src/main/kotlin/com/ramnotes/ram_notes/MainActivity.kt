package com.ramnotes.ram_notes

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.ramnotes.ram_notes.data.DeviceIdentity
import com.ramnotes.ram_notes.data.HotState
import com.ramnotes.ram_notes.data.LanSyncManager
import com.ramnotes.ram_notes.data.RamNotesRepository
import com.ramnotes.ram_notes.data.SubTask
import com.ramnotes.ram_notes.data.TaskBucket
import com.ramnotes.ram_notes.data.TaskNote

/**
 * Displays multiple task buckets inside the app using the exact home screen widget card style,
 * with an editable bucket name centered at the top of each bucket and per-bucket widget pinning.
 */
class MainActivity : Activity() {

    private lateinit var repo: RamNotesRepository
    private lateinit var currentState: HotState
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var bucketsScrollView: ScrollView
    private lateinit var bucketsContainer: LinearLayout
    private lateinit var historyButton: TextView
    private val bucketCardViews = mutableMapOf<String, View>()

    private var editingBucketId: String? = null
    private var activeRenameCommit: (() -> Unit)? = null
    private var pendingScrollBucketId: String? = null
    private var lastRenderedState: HotState? = null

    private var isDraggingBucket: Boolean = false
    private var draggedCard: View? = null
    private var dragBucketIndex: Int = -1
    private var dragBucketOrder: MutableList<String> = mutableListOf()
    private var dragGrabOffsetY: Float = 0f
    private var dragLastRawY: Float = 0f
    private var lastTouchDownRawY: Float = 0f
    private var dragInitialOrder: List<String> = emptyList()
    private var isSwapPendingPreDraw: Boolean = false

    private val dragAutoScrollRunnable = object : Runnable {
        override fun run() {
            if (!isDraggingBucket || draggedCard == null) return
            val dp = resources.displayMetrics.density
            val edgePx = 72f * dp
            val maxStepPx = 18f * dp
            val scrollLoc = IntArray(2)
            bucketsScrollView.getLocationOnScreen(scrollLoc)
            val topEdge = scrollLoc[1] + edgePx
            val bottomEdge = scrollLoc[1] + bucketsScrollView.height - edgePx

            var scrollDelta = 0
            if (dragLastRawY < topEdge) {
                val ratio = ((topEdge - dragLastRawY) / edgePx).coerceIn(0f, 1f)
                scrollDelta = -(maxStepPx * ratio).toInt().coerceAtLeast(2)
            } else if (dragLastRawY > bottomEdge) {
                val ratio = ((dragLastRawY - bottomEdge) / edgePx).coerceIn(0f, 1f)
                scrollDelta = (maxStepPx * ratio).toInt().coerceAtLeast(2)
            }

            if (scrollDelta != 0) {
                val prevY = bucketsScrollView.scrollY
                bucketsScrollView.scrollBy(0, scrollDelta)
                if (bucketsScrollView.scrollY != prevY) {
                    updateDraggedBucketPosition()
                }
            }
            mainHandler.postDelayed(this, 16L)
        }
    }

    private val stateListener: (HotState) -> Unit = { newState ->
        mainHandler.post {
            if (!isDestroyed) {
                currentState = newState
                if (editingBucketId == null && !isDraggingBucket) {
                    renderBuckets(newState)
                }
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

        bucketsScrollView = findViewById(R.id.buckets_scroll_view)
        bucketsContainer = findViewById(R.id.buckets_container)
        historyButton = findViewById(R.id.btn_history)

        findViewById<View>(R.id.btn_sync).setOnClickListener {
            activeRenameCommit?.invoke()
            showSyncDialog()
        }

        historyButton.setOnClickListener {
            activeRenameCommit?.invoke()
            startActivity(Intent(this, DeletedHistoryActivity::class.java))
        }

        findViewById<View>(R.id.btn_add_bucket).setOnClickListener {
            activeRenameCommit?.invoke()
            showCreateBucketDialog()
        }

        renderBuckets(currentState)
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            handleIncomingIntent(intent)
        }
    }

    override fun onStart() {
        super.onStart()
        repo.addListener(stateListener)
        currentState = repo.loadState()
        if (editingBucketId == null && !isDraggingBucket) {
            renderBuckets(currentState)
        }
        LanSyncManager.triggerStartupSyncIfNeeded(this, repo)
    }

    override fun onStop() {
        super.onStop()
        if (isDraggingBucket) {
            finishBucketDrag(animate = false)
        }
        mainHandler.removeCallbacks(dragAutoScrollRunnable)
        repo.removeListener(stateListener)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            lastTouchDownRawY = ev.rawY
        }
        if (isDraggingBucket) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    dragLastRawY = ev.rawY
                    updateDraggedBucketPosition()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    finishBucketDrag()
                    return true
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun handleIncomingIntent(intent: Intent) {
        val taskId = intent.getStringExtra(EXTRA_EDIT_TASK_ID)
        if (taskId != null) {
            intent.removeExtra(EXTRA_EDIT_TASK_ID)
            val ownerBucket = currentState.findBucketContainingTask(taskId)
            val task = ownerBucket?.tasks?.firstOrNull { it.id == taskId }
            if (ownerBucket != null && task != null) {
                showTaskEditorDialog(task, ownerBucket.id)
                return
            }
        }

        val bucketId = intent.getStringExtra(EXTRA_BUCKET_ID)
        if (!bucketId.isNullOrBlank()) {
            intent.removeExtra(EXTRA_BUCKET_ID)
            pendingScrollBucketId = bucketId
            scrollToBucketIfPresent(bucketId)
        }
    }

    private fun scrollToBucketIfPresent(bucketId: String) {
        val card = bucketCardViews[bucketId] ?: return
        bucketsScrollView.post {
            bucketsScrollView.smoothScrollTo(0, card.top)
        }
        pendingScrollBucketId = null
    }

    private fun renderBuckets(state: HotState) {
        if (state === lastRenderedState && bucketsContainer.childCount > 0) {
            return
        }
        lastRenderedState = state
        bucketsContainer.removeAllViews()
        bucketCardViews.clear()

        val inflater = LayoutInflater.from(this)
        val nowMs = System.currentTimeMillis()
        val deletedCount = state.activeDeletedHistory(nowMs).size
        historyButton.text = if (deletedCount > 0) "History ($deletedCount)" else "History"
        val dp = resources.displayMetrics.density
        val canDeleteAnyBucket = state.buckets.size > 1

        for (bucket in state.buckets) {
            val card = buildBucketCard(
                inflater = inflater,
                bucket = bucket,
                bucketCount = state.buckets.size,
                canDelete = canDeleteAnyBucket,
                nowMs = nowMs,
                dp = dp
            )
            bucketCardViews[bucket.id] = card
            bucketsContainer.addView(card)
        }

        val targetScrollId = pendingScrollBucketId
        if (targetScrollId != null) {
            scrollToBucketIfPresent(targetScrollId)
        }
    }

    private fun buildBucketCard(
        inflater: LayoutInflater,
        bucket: TaskBucket,
        bucketCount: Int,
        canDelete: Boolean,
        nowMs: Long,
        dp: Float
    ): View {
        val card = inflater.inflate(R.layout.item_task_bucket, bucketsContainer, false)

        val headerBar = card.findViewById<View>(R.id.bucket_header_bar)
        val dragHandleBtn = card.findViewById<ImageButton>(R.id.btn_bucket_drag_handle)
        val pinWidgetBtn = card.findViewById<ImageButton>(R.id.btn_bucket_pin_widget)
        val deleteBucketBtn = card.findViewById<ImageButton>(R.id.btn_bucket_delete)
        val titleDisplay = card.findViewById<View>(R.id.bucket_title_display)
        val titleText = card.findViewById<TextView>(R.id.bucket_title_text)
        val titleEditRow = card.findViewById<View>(R.id.bucket_title_edit_row)
        val titleInput = card.findViewById<EditText>(R.id.bucket_title_input)
        val titleSaveBtn = card.findViewById<View>(R.id.btn_bucket_title_save)
        val emptyView = card.findViewById<View>(R.id.bucket_empty_view)
        val tasksContainer = card.findViewById<LinearLayout>(R.id.bucket_tasks_container)
        val addTaskBtn = card.findViewById<View>(R.id.btn_bucket_add_task)

        titleText.text = bucket.name
        titleDisplay.visibility = View.VISIBLE
        titleEditRow.visibility = View.GONE

        var editCommitted = false
        fun commitInlineRename() {
            if (editCommitted || editingBucketId != bucket.id) return
            editCommitted = true
            editingBucketId = null
            activeRenameCommit = null
            hideKeyboard(titleInput)
            val newName = titleInput.text?.toString()?.trim().orEmpty()
            if (newName.isNotEmpty() && newName != bucket.name) {
                currentState = repo.renameBucket(bucket.id, newName)
            }
            renderBuckets(currentState)
        }

        titleDisplay.setOnClickListener {
            if (editingBucketId != null && editingBucketId != bucket.id) {
                activeRenameCommit?.invoke()
            }
            editCommitted = false
            editingBucketId = bucket.id
            activeRenameCommit = ::commitInlineRename
            titleDisplay.visibility = View.GONE
            titleEditRow.visibility = View.VISIBLE
            titleInput.setText(bucket.name)
            titleInput.setSelection(titleInput.text?.length ?: 0)
            titleInput.requestFocus()
            showKeyboard(titleInput)
        }

        titleSaveBtn.setOnClickListener { commitInlineRename() }
        titleInput.setOnEditorActionListener { _, actionId, event ->
            val isEnter = event != null &&
                event.keyCode == KeyEvent.KEYCODE_ENTER &&
                event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_DONE || isEnter) {
                commitInlineRename()
                true
            } else {
                false
            }
        }
        titleInput.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus && editingBucketId == bucket.id) {
                commitInlineRename()
            }
        }

        pinWidgetBtn.setOnClickListener {
            activeRenameCommit?.invoke()
            requestPinWidgetForBucket(bucket)
        }

        if (bucketCount > 1) {
            dragHandleBtn.visibility = View.VISIBLE
            dragHandleBtn.setOnTouchListener { v, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN && !isDraggingBucket) {
                    activeRenameCommit?.invoke()
                    startBucketDrag(card, bucket.id, event.rawY)
                    v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    true
                } else {
                    false
                }
            }
            val startLongPressDrag = View.OnLongClickListener { v ->
                if (editingBucketId == null && !isDraggingBucket) {
                    v.isPressed = false
                    startBucketDrag(card, bucket.id, lastTouchDownRawY)
                    v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    true
                } else {
                    false
                }
            }
            headerBar.setOnLongClickListener(startLongPressDrag)
            titleDisplay.setOnLongClickListener(startLongPressDrag)
        } else {
            dragHandleBtn.visibility = View.GONE
            dragHandleBtn.setOnTouchListener(null)
            headerBar.setOnLongClickListener(null)
            titleDisplay.setOnLongClickListener(null)
        }

        if (canDelete) {
            deleteBucketBtn.visibility = View.VISIBLE
            deleteBucketBtn.setOnClickListener {
                activeRenameCommit?.invoke()
                confirmDeleteBucket(bucket)
            }
        } else {
            deleteBucketBtn.visibility = View.GONE
        }

        val ordered = bucket.orderedTasks
        emptyView.visibility = if (ordered.isEmpty()) View.VISIBLE else View.GONE
        tasksContainer.removeAllViews()

        val rowSpacingPx = (6 * dp).toInt()
        for (task in ordered) {
            val taskRow = buildWidgetTaskRow(inflater, bucket.id, task, nowMs, rowSpacingPx)
            tasksContainer.addView(taskRow)

            if (task.isSubNotesVisible) {
                for (sub in task.orderedSubTasks) {
                    val subRow = buildWidgetSubTaskRow(inflater, bucket.id, task, sub, nowMs, rowSpacingPx)
                    tasksContainer.addView(subRow)
                }
            }
        }

        addTaskBtn.setOnClickListener {
            activeRenameCommit?.invoke()
            showTaskEditorDialog(existing = null, defaultBucketId = bucket.id)
        }

        return card
    }

    private fun startBucketDrag(card: View, bucketId: String, rawY: Float) {
        val index = bucketsContainer.indexOfChild(card)
        if (index < 0 || bucketsContainer.childCount <= 1) return

        val loc = IntArray(2)
        card.getLocationOnScreen(loc)

        isDraggingBucket = true
        draggedCard = card
        dragBucketIndex = index
        dragBucketOrder = currentState.buckets.map { it.id }.toMutableList()
        dragInitialOrder = dragBucketOrder.toList()
        dragLastRawY = rawY
        dragGrabOffsetY = rawY - loc[1]
        isSwapPendingPreDraw = false

        bucketsScrollView.requestDisallowInterceptTouchEvent(true)
        val dp = resources.displayMetrics.density
        card.animate().cancel()
        card.translationZ = 16f * dp
        card.animate()
            .scaleX(1.02f)
            .scaleY(1.02f)
            .alpha(0.95f)
            .setDuration(110L)
            .start()

        mainHandler.removeCallbacks(dragAutoScrollRunnable)
        mainHandler.post(dragAutoScrollRunnable)
        updateDraggedBucketPosition()
    }

    private fun updateDraggedBucketPosition() {
        val card = draggedCard ?: return
        val targetScreenY = dragLastRawY - dragGrabOffsetY
        val cardLoc = IntArray(2)
        card.getLocationOnScreen(cardLoc)
        val baseScreenY = cardLoc[1] - card.translationY
        card.translationY = targetScreenY - baseScreenY

        if (isSwapPendingPreDraw) return

        val dragCenterY = targetScreenY + card.height / 2f
        val count = bucketsContainer.childCount
        var swapTargetIndex = -1

        if (dragBucketIndex > 0) {
            val prev = bucketsContainer.getChildAt(dragBucketIndex - 1)
            val prevLoc = IntArray(2)
            prev.getLocationOnScreen(prevLoc)
            val prevCenterY = prevLoc[1] + prev.height / 2f
            if (dragCenterY < prevCenterY) {
                swapTargetIndex = dragBucketIndex - 1
            }
        }
        if (swapTargetIndex < 0 && dragBucketIndex < count - 1) {
            val next = bucketsContainer.getChildAt(dragBucketIndex + 1)
            val nextLoc = IntArray(2)
            next.getLocationOnScreen(nextLoc)
            val nextCenterY = nextLoc[1] + next.height / 2f
            if (dragCenterY > nextCenterY) {
                swapTargetIndex = dragBucketIndex + 1
            }
        }

        if (swapTargetIndex in 0 until count && swapTargetIndex != dragBucketIndex) {
            val otherCard = bucketsContainer.getChildAt(swapTargetIndex)
            val otherOldTop = otherCard.top
            val oldIndex = dragBucketIndex

            val movedId = dragBucketOrder.removeAt(oldIndex)
            dragBucketOrder.add(swapTargetIndex, movedId)

            bucketsContainer.removeViewAt(oldIndex)
            bucketsContainer.addView(card, swapTargetIndex)
            dragBucketIndex = swapTargetIndex
            isSwapPendingPreDraw = true

            card.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            card.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    card.viewTreeObserver.removeOnPreDrawListener(this)
                    isSwapPendingPreDraw = false

                    val offset = (otherOldTop - otherCard.top).toFloat()
                    if (offset != 0f) {
                        otherCard.animate().cancel()
                        otherCard.translationY = offset
                        otherCard.animate()
                            .translationY(0f)
                            .setDuration(150L)
                            .start()
                    }

                    if (isDraggingBucket && draggedCard === card) {
                        val locNow = IntArray(2)
                        card.getLocationOnScreen(locNow)
                        val baseNow = locNow[1] - card.translationY
                        card.translationY = (dragLastRawY - dragGrabOffsetY) - baseNow
                    }
                    return true
                }
            })
        }
    }

    private fun finishBucketDrag(animate: Boolean = true) {
        if (!isDraggingBucket) return
        mainHandler.removeCallbacks(dragAutoScrollRunnable)
        bucketsScrollView.requestDisallowInterceptTouchEvent(false)

        val card = draggedCard
        val finalOrder = dragBucketOrder.toList()
        val orderChanged = finalOrder != dragInitialOrder

        isDraggingBucket = false
        draggedCard = null
        dragBucketIndex = -1
        dragBucketOrder.clear()
        dragInitialOrder = emptyList()
        isSwapPendingPreDraw = false

        val commitAndRender = {
            if (orderChanged) {
                currentState = repo.reorderBuckets(finalOrder)
            }
            if (!isDestroyed && !isDraggingBucket && editingBucketId == null) {
                renderBuckets(currentState)
            }
        }

        if (card != null && animate) {
            card.animate().cancel()
            card.animate()
                .translationY(0f)
                .translationZ(0f)
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(140L)
                .withEndAction { commitAndRender() }
                .start()
        } else {
            card?.animate()?.cancel()
            card?.translationY = 0f
            card?.translationZ = 0f
            card?.scaleX = 1f
            card?.scaleY = 1f
            card?.alpha = 1f
            commitAndRender()
        }
    }

    private fun buildWidgetTaskRow(
        inflater: LayoutInflater,
        bucketId: String,
        task: TaskNote,
        nowMs: Long,
        bottomMarginPx: Int
    ): View {
        val row = inflater.inflate(R.layout.widget_task_item, bucketsContainer, false)
        val lp = (row.layoutParams as? LinearLayout.LayoutParams)
            ?: LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        lp.bottomMargin = bottomMarginPx
        row.layoutParams = lp

        val level = task.deadlineColorLevel(nowMs)
        val useDarkText = task.usesDarkTextOnCard(nowMs)
        row.setBackgroundResource(RamNotesWidgetService.BLUE_BG_DRAWABLES[level])

        val titleColor = getColor(
            when {
                task.isImportant && useDarkText -> R.color.important_text_on_white
                task.isImportant -> R.color.important_text
                useDarkText -> R.color.widget_on_white_primary
                else -> R.color.widget_text_primary
            }
        )
        val secondaryColor = getColor(
            if (useDarkText) R.color.widget_on_white_secondary else R.color.widget_text_secondary
        )
        val timeColor = getColor(
            if (useDarkText) R.color.widget_on_white_accent else R.color.widget_accent
        )

        val textTapArea = row.findViewById<View>(R.id.widget_item_text_tap)
        val titleView = row.findViewById<TextView>(R.id.widget_item_title)
        val takeTimeView = row.findViewById<TextView>(R.id.widget_item_take_time)
        val deadlineView = row.findViewById<TextView>(R.id.widget_item_deadline)
        val toggleBtn = row.findViewById<ImageView>(R.id.widget_item_toggle_subnotes)
        val mdBtn = row.findViewById<ImageView>(R.id.widget_item_md)
        val pinBtn = row.findViewById<ImageView>(R.id.widget_item_pin)
        val editBtn = row.findViewById<ImageView>(R.id.widget_item_edit)
        val doneBtn = row.findViewById<ImageView>(R.id.widget_item_done)
        val subnotesView = row.findViewById<TextView>(R.id.widget_item_subnotes)

        titleView.text = task.title
        titleView.setTextColor(titleColor)

        takeTimeView.text = task.formattedTakeTime()
        takeTimeView.setTextColor(timeColor)

        deadlineView.text = "· ${task.formattedDeadline(nowMs)}"
        deadlineView.setTextColor(secondaryColor)

        if (task.hasSubNotes) {
            toggleBtn.visibility = View.VISIBLE
            toggleBtn.setImageResource(
                when {
                    task.isSubNotesVisible && useDarkText -> R.drawable.ic_hide_notes_on_white
                    task.isSubNotesVisible -> R.drawable.ic_hide_notes
                    useDarkText -> R.drawable.ic_show_notes_on_white
                    else -> R.drawable.ic_show_notes
                }
            )
            toggleBtn.setOnClickListener {
                currentState = repo.toggleTaskSubNotes(task.id, bucketId = bucketId)
                renderBuckets(currentState)
            }

            if (task.isSubNotesVisible && task.description.isNotBlank()) {
                subnotesView.visibility = View.VISIBLE
                subnotesView.text = task.description
                subnotesView.setTextColor(secondaryColor)
            } else {
                subnotesView.visibility = View.GONE
            }
        } else {
            toggleBtn.visibility = View.GONE
            subnotesView.visibility = View.GONE
        }

        mdBtn.visibility = View.VISIBLE
        mdBtn.setImageResource(
            when {
                task.hasMarkdown && useDarkText -> R.drawable.ic_markdown_linked_on_white
                task.hasMarkdown -> R.drawable.ic_markdown_linked
                useDarkText -> R.drawable.ic_markdown_on_white
                else -> R.drawable.ic_markdown
            }
        )
        mdBtn.contentDescription = if (task.hasMarkdown) "Open linked .md note" else "Create or link .md note"
        mdBtn.setOnClickListener {
            activeRenameCommit?.invoke()
            startActivity(MarkdownEditorActivity.createIntent(this, bucketId, task.id))
        }

        pinBtn.visibility = View.VISIBLE
        pinBtn.setImageResource(
            when {
                task.isPinned && useDarkText -> R.drawable.ic_pin_on_on_white
                task.isPinned -> R.drawable.ic_pin_on
                useDarkText -> R.drawable.ic_pin_off_on_white
                else -> R.drawable.ic_pin_off
            }
        )
        pinBtn.contentDescription = if (task.isPinned) "Unpin task" else "Pin task"
        pinBtn.setOnClickListener {
            currentState = repo.toggleTaskPinned(task.id, bucketId = bucketId)
            renderBuckets(currentState)
        }

        editBtn.visibility = View.GONE
        editBtn.setOnClickListener(null)
        textTapArea.setOnClickListener { showTaskEditorDialog(task, bucketId) }

        if (task.isPinned) {
            doneBtn.visibility = View.GONE
            doneBtn.setOnClickListener(null)
        } else {
            doneBtn.visibility = View.VISIBLE
            doneBtn.setImageResource(if (useDarkText) R.drawable.ic_done_on_white else R.drawable.ic_done_dark)
            doneBtn.setOnClickListener {
                currentState = repo.deleteTask(task.id, bucketId = bucketId)
                renderBuckets(currentState)
            }
        }

        val dp = resources.displayMetrics.density
        val actionSizePx = (42 * dp).toInt()
        val actionPadPx = (9 * dp).toInt()
        for (btn in listOf(toggleBtn, mdBtn, pinBtn, doneBtn)) {
            val btnLp = btn.layoutParams
            if (btnLp != null) {
                btnLp.width = actionSizePx
                btnLp.height = actionSizePx
                btn.layoutParams = btnLp
            }
            btn.setPadding(actionPadPx, actionPadPx, actionPadPx, actionPadPx)
        }

        return row
    }

    private fun buildWidgetSubTaskRow(
        inflater: LayoutInflater,
        bucketId: String,
        parentTask: TaskNote,
        subTask: SubTask,
        nowMs: Long,
        bottomMarginPx: Int
    ): View {
        val row = inflater.inflate(R.layout.widget_subtask_item, bucketsContainer, false)
        val lp = (row.layoutParams as? LinearLayout.LayoutParams)
            ?: LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        lp.bottomMargin = bottomMarginPx
        row.layoutParams = lp

        val level = parentTask.deadlineColorLevel(nowMs)
        val useDarkText = parentTask.usesDarkTextOnCard(nowMs)
        row.setBackgroundResource(RamNotesWidgetService.BLUE_BG_DRAWABLES[level])

        val toggleTap = row.findViewById<View>(R.id.widget_subtask_toggle_tap)
        val checkbox = row.findViewById<ImageView>(R.id.widget_subtask_checkbox)
        val titleView = row.findViewById<TextView>(R.id.widget_subtask_title)
        val timeView = row.findViewById<TextView>(R.id.widget_subtask_time)
        val mdBtn = row.findViewById<ImageView>(R.id.widget_subtask_md)
        val editBtn = row.findViewById<ImageView>(R.id.widget_subtask_edit)

        val checkboxRes = when {
            subTask.done && useDarkText -> R.drawable.ic_checkbox_on_on_white
            subTask.done -> R.drawable.ic_checkbox_on
            useDarkText -> R.drawable.ic_checkbox_off_on_white
            else -> R.drawable.ic_checkbox_off
        }
        checkbox.setImageResource(checkboxRes)

        val titleColor = getColor(
            when {
                subTask.done && useDarkText -> R.color.widget_checked_on_white
                subTask.done -> R.color.widget_checked_dim
                useDarkText -> R.color.widget_on_white_primary
                else -> R.color.widget_text_primary
            }
        )
        val timeColor = getColor(
            when {
                subTask.done && useDarkText -> R.color.widget_checked_on_white
                subTask.done -> R.color.widget_checked_dim
                useDarkText -> R.color.widget_on_white_accent
                else -> R.color.widget_accent
            }
        )

        titleView.text = subTask.title
        titleView.setTextColor(titleColor)
        titleView.paintFlags = if (subTask.done) {
            Paint.ANTI_ALIAS_FLAG or Paint.STRIKE_THRU_TEXT_FLAG
        } else {
            Paint.ANTI_ALIAS_FLAG
        }

        timeView.text = subTask.formattedTakeTime()
        timeView.setTextColor(timeColor)

        toggleTap.setOnClickListener {
            currentState = repo.toggleSubTaskDone(parentTask.id, subTask.id, bucketId = bucketId)
            renderBuckets(currentState)
        }

        mdBtn.visibility = View.VISIBLE
        mdBtn.setImageResource(
            when {
                subTask.hasMarkdown && useDarkText -> R.drawable.ic_markdown_linked_on_white
                subTask.hasMarkdown -> R.drawable.ic_markdown_linked
                useDarkText -> R.drawable.ic_markdown_on_white
                else -> R.drawable.ic_markdown
            }
        )
        mdBtn.contentDescription = if (subTask.hasMarkdown) "Open linked .md note" else "Create or link .md note"
        mdBtn.setOnClickListener {
            activeRenameCommit?.invoke()
            startActivity(MarkdownEditorActivity.createIntent(this, bucketId, parentTask.id, subTask.id))
        }

        editBtn.visibility = View.VISIBLE
        editBtn.setImageResource(if (useDarkText) R.drawable.ic_edit_on_white else R.drawable.ic_edit)
        editBtn.setOnClickListener {
            showTaskEditorDialog(parentTask, bucketId, editSubTaskId = subTask.id)
        }
        val dp = resources.displayMetrics.density
        val subActionSizePx = (42 * dp).toInt()
        val subActionPadPx = (9 * dp).toInt()
        for (btn in listOf(mdBtn, editBtn)) {
            val btnLp = btn.layoutParams
            if (btnLp != null) {
                btnLp.width = subActionSizePx
                btnLp.height = subActionSizePx
                btn.layoutParams = btnLp
            }
            btn.setPadding(subActionPadPx, subActionPadPx, subActionPadPx, subActionPadPx)
        }

        return row
    }

    private fun requestPinWidgetForBucket(bucket: TaskBucket) {
        val manager = AppWidgetManager.getInstance(this)
        if (!manager.isRequestPinAppWidgetSupported) {
            AlertDialog.Builder(this)
                .setTitle("Add Home Screen Widget")
                .setMessage(
                    "Your launcher does not support pinning widgets directly from the app. " +
                        "Long-press your home screen, open Widgets, drag \"Task Bucket\" onto the home screen, " +
                        "and choose \"${bucket.name}\"."
                )
                .setPositiveButton("OK", null)
                .show()
            return
        }

        val provider = ComponentName(this, RamNotesWidgetProvider::class.java)
        val callbackIntent = Intent(this, RamNotesWidgetProvider::class.java).apply {
            action = RamNotesWidgetProvider.ACTION_WIDGET_PINNED
            data = Uri.parse("ramnotes://pin/${bucket.id}")
            putExtra(RamNotesWidgetProvider.EXTRA_BUCKET_ID, bucket.id)
        }
        val mutableFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE
        } else {
            0
        }
        val successCallback = PendingIntent.getBroadcast(
            this,
            bucket.id.hashCode(),
            callbackIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag
        )

        val launched = manager.requestPinAppWidget(provider, null, successCallback)
        if (launched) {
            Toast.makeText(this, "Pinning \"${bucket.name}\" widget...", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Could not request home screen widget.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showCreateBucketDialog() {
        val dp = resources.displayMetrics.density
        val pad = (18 * dp).toInt()
        val input = EditText(this).apply {
            hint = "Bucket name (e.g. Work, Study)"
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setBackgroundResource(R.drawable.bg_input)
            setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
            setTextColor(getColor(R.color.text_primary))
            setHintTextColor(getColor(R.color.text_dimmed))
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * dp).toInt(), pad, 0)
            addView(input)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("New Task Bucket")
            .setView(container)
            .setPositiveButton("Create", null)
            .setNegativeButton("Cancel", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(getColor(R.color.accent))
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(getColor(R.color.text_secondary))
            input.requestFocus()
            showKeyboard(input)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val raw = input.text?.toString()?.trim().orEmpty()
                if (raw.isEmpty()) {
                    input.error = "Enter a bucket name"
                    return@setOnClickListener
                }
                val (nextState, created) = repo.createBucket(raw)
                currentState = nextState
                pendingScrollBucketId = created.id
                renderBuckets(currentState)
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun confirmDeleteBucket(bucket: TaskBucket) {
        if (bucket.tasks.any { it.isPinned }) {
            Toast.makeText(
                this,
                "Unpin all tasks in \"${bucket.name}\" before deleting this bucket.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        if (bucket.tasks.isEmpty()) {
            currentState = repo.deleteBucket(bucket.id)
            renderBuckets(currentState)
            return
        }
        val countText = if (bucket.tasks.size == 1) "1 task" else "${bucket.tasks.size} tasks"
        val deleteDialog = AlertDialog.Builder(this)
            .setTitle("Delete \"${bucket.name}\"?")
            .setMessage("This will remove the bucket and its $countText.")
            .setPositiveButton("Delete") { _, _ ->
                currentState = repo.deleteBucket(bucket.id)
                renderBuckets(currentState)
            }
            .setNegativeButton("Cancel", null)
            .create()
        deleteDialog.setOnShowListener {
            deleteDialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(getColor(R.color.danger))
            deleteDialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(getColor(R.color.text_secondary))
        }
        deleteDialog.show()
    }

    private fun showTaskEditorDialog(
        existing: TaskNote?,
        defaultBucketId: String,
        editSubTaskId: String? = null
    ) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_task_editor, null)
        val binder = TaskFormBinder(
            context = this,
            rootView = view,
            existing = existing,
            buckets = currentState.buckets,
            initialBucketId = defaultBucketId,
            initialEditSubTaskId = editSubTaskId
        )

        val dialog = AlertDialog.Builder(this)
            .setView(view)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(getColor(R.color.accent))
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(getColor(R.color.text_secondary))
            if (!editSubTaskId.isNullOrBlank()) {
                binder.subtaskTitleInput.post { showKeyboard(binder.subtaskTitleInput) }
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val form = binder.readFormOrNull() ?: return@setOnClickListener
                currentState = if (existing == null) {
                    repo.addTask(
                        title = form.title,
                        description = form.description,
                        takeTimeMinutes = form.takeTimeMinutes,
                        manualTakeTime = form.manualTakeTime,
                        deadlineAtMs = form.deadlineAtMs,
                        subtasks = form.subtasks,
                        bucketId = form.bucketId ?: defaultBucketId,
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
                        targetBucketId = form.bucketId ?: defaultBucketId,
                        isImportant = form.isImportant,
                        isPinned = form.isPinned
                    )
                }
                renderBuckets(currentState)
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun showSyncDialog() {
        val dp = resources.displayMetrics.density
        val pad = (16 * dp).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * dp).toInt(), pad, 0)
        }

        val localIp = LanSyncManager.detectLocalIpAddress()
        val port = LanSyncManager.DEFAULT_SYNC_PORT
        val infoTv = TextView(this).apply {
            text = "Direct Hotspot / LAN Sync (no router/internet)\nPhone address: $localIp:$port"
            setTextColor(getColor(R.color.text_secondary))
            textSize = 13f
        }

        val statusTv = TextView(this).apply {
            text = if (LanSyncManager.isServerRunning()) {
                "Server listening on $localIp:$port"
            } else {
                "Server stopped"
            }
            setTextColor(getColor(R.color.text_primary))
            textSize = 13f
            setPadding(0, (8 * dp).toInt(), 0, (10 * dp).toInt())
        }

        val serverBtn = TextView(this).apply {
            fun applyStateUi(running: Boolean) {
                text = if (running) "Stop Phone Sync Server" else "Start Phone Sync Server"
                setBackgroundResource(
                    if (running) R.drawable.bg_pill_danger else R.drawable.bg_pill_solid_accent
                )
                val fg = if (running) getColor(R.color.danger) else 0xFFFFFFFF.toInt()
                setTextColor(fg)
                setCompoundDrawablesRelativeWithIntrinsicBounds(
                    if (running) R.drawable.ic_stop else R.drawable.ic_play,
                    0,
                    0,
                    0
                )
                compoundDrawablePadding = (6 * dp).toInt()
                compoundDrawableTintList = android.content.res.ColorStateList.valueOf(fg)
            }
            setTypeface(null, android.graphics.Typeface.BOLD)
            minHeight = (42 * dp).toInt()
            textSize = 13f
            setPadding((14 * dp).toInt(), (9 * dp).toInt(), (14 * dp).toInt(), (9 * dp).toInt())
            gravity = android.view.Gravity.CENTER
            var uiRunning = LanSyncManager.isServerRunning()
            var syncCheckRunnable: Runnable? = null
            applyStateUi(uiRunning)
            setOnClickListener {
                syncCheckRunnable?.let { mainHandler.removeCallbacks(it) }
                if (uiRunning) {
                    uiRunning = false
                    SyncForegroundService.stop(this@MainActivity)
                    statusTv.text = "Server stopped"
                    applyStateUi(false)
                } else {
                    uiRunning = true
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                    ) {
                        requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 402)
                    }
                    SyncForegroundService.start(this@MainActivity)
                    statusTv.text = "Background listener active on $localIp:$port"
                    applyStateUi(true)
                }
                val r = Runnable {
                    if (!isDestroyed && isAttachedToWindow) {
                        uiRunning = LanSyncManager.isServerRunning()
                        applyStateUi(uiRunning)
                    }
                }
                syncCheckRunnable = r
                mainHandler.postDelayed(r, 400L)
            }
        }

        val peerLabel = TextView(this).apply {
            text = "Or sync with Laptop (IP:port):"
            setTextColor(getColor(R.color.text_secondary))
            textSize = 12f
            setPadding(0, (14 * dp).toInt(), 0, (6 * dp).toInt())
        }

        val prefs = getSharedPreferences("ram_notes_sync", Context.MODE_PRIVATE)
        val peerInput = EditText(this).apply {
            setBackgroundResource(R.drawable.bg_input)
            setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
            setTextColor(getColor(R.color.text_primary))
            setHintTextColor(getColor(R.color.text_dimmed))
            hint = "e.g. 192.168.43.100:$port"
            setText(prefs.getString("last_peer", "") ?: "")
            isSingleLine = true
        }

        val peersHeader = TextView(this).apply {
            text = "Trusted Paired Devices:"
            setTextColor(getColor(R.color.text_secondary))
            textSize = 12f
            setPadding(0, (14 * dp).toInt(), 0, (4 * dp).toInt())
        }
        val peersContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val trustedPeers = repo.listTrustedPeers()
        if (trustedPeers.isEmpty()) {
            peersContainer.addView(TextView(this).apply {
                text = "No paired devices · Tap Scan QR"
                setTextColor(getColor(R.color.text_dimmed))
                textSize = 12f
            })
        } else {
            for (tp in trustedPeers) {
                val pRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(0, (4 * dp).toInt(), 0, (4 * dp).toInt())
                }
                val pTv = TextView(this).apply {
                    text = "${tp.label} (${tp.deviceId})"
                    setTextColor(getColor(R.color.text_primary))
                    textSize = 12f
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val revokeBtn = TextView(this).apply {
                    text = "Revoke"
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setBackgroundResource(R.drawable.bg_pill_danger)
                    val dangerColor = getColor(R.color.danger)
                    setTextColor(dangerColor)
                    setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_unlink, 0, 0, 0)
                    compoundDrawablePadding = (4 * dp).toInt()
                    compoundDrawableTintList = android.content.res.ColorStateList.valueOf(dangerColor)
                    gravity = android.view.Gravity.CENTER
                    minHeight = (36 * dp).toInt()
                    textSize = 12f
                    setPadding((10 * dp).toInt(), (5 * dp).toInt(), (11 * dp).toInt(), (5 * dp).toInt())
                    setOnClickListener {
                        repo.revokeTrustedPeer(tp.deviceId)
                        if (LanSyncManager.onPeerRevoked(this@MainActivity, tp.deviceId, repo)) {
                            peerInput.setText("")
                        }
                        pRow.visibility = View.GONE
                    }
                }
                pRow.addView(pTv)
                pRow.addView(revokeBtn)
                peersContainer.addView(pRow)
            }
        }

        val regenBtn = TextView(this).apply {
            text = "Regenerate Keys (Unpair All)"
            setTypeface(null, android.graphics.Typeface.BOLD)
            setBackgroundResource(R.drawable.bg_pill_danger)
            val dangerColor = getColor(R.color.danger)
            setTextColor(dangerColor)
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_delete, 0, 0, 0)
            compoundDrawablePadding = (6 * dp).toInt()
            compoundDrawableTintList = android.content.res.ColorStateList.valueOf(dangerColor)
            minHeight = (42 * dp).toInt()
            textSize = 12.5f
            setPadding((12 * dp).toInt(), (9 * dp).toInt(), (12 * dp).toInt(), (9 * dp).toInt())
            gravity = android.view.Gravity.CENTER
            setOnClickListener {
                repo.regenerateDeviceKeys()
                LanSyncManager.onAllPeersRevoked(this@MainActivity)
                peerInput.setText("")
                peersContainer.removeAllViews()
                peersContainer.addView(TextView(this@MainActivity).apply {
                    text = "No paired devices · Tap Scan QR"
                    setTextColor(getColor(R.color.text_dimmed))
                    textSize = 12f
                })
                statusTv.text = "New keys generated (${DeviceIdentity.getDeviceId()}). Re-scan QR."
                Toast.makeText(this@MainActivity, "Device keys regenerated", Toast.LENGTH_SHORT).show()
            }
        }

        container.addView(infoTv)
        container.addView(statusTv)
        container.addView(serverBtn)
        container.addView(peerLabel)
        container.addView(peerInput)
        container.addView(peersHeader)
        container.addView(peersContainer)
        container.addView(regenBtn)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Hotspot / LAN Sync")
            .setView(container)
            .setNegativeButton("Close", null)
            .setNeutralButton("Scan QR") { _, _ ->
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(this, QrScanActivity::class.java), REQ_SCAN_QR)
            }
            .setPositiveButton("Sync Now", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(getColor(R.color.accent))
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(getColor(R.color.accent))
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(getColor(R.color.text_secondary))
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val peer = peerInput.text?.toString()?.trim().orEmpty()
                if (peer.isEmpty()) {
                    peerInput.error = "Enter laptop IP:port"
                    return@setOnClickListener
                }
                prefs.edit().putString("last_peer", peer).apply()
                statusTv.text = "Syncing with $peer..."
                Thread {
                    val res = LanSyncManager.syncWithPeer(peer, repo, context = this@MainActivity)
                    mainHandler.post {
                        if (isDestroyed) return@post
                        res.onSuccess { merged ->
                            currentState = merged
                            renderBuckets(merged)
                            statusTv.text = "Synced and merged successfully!"
                            Toast.makeText(this, "Synced with $peer", Toast.LENGTH_SHORT).show()
                        }.onFailure { err ->
                            statusTv.text = err.message ?: "Sync failed"
                        }
                    }
                }.start()
            }
        }
        dialog.show()
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SCAN_QR && resultCode == RESULT_OK) {
            val scanned = data?.getStringExtra(QrScanActivity.EXTRA_QR_TEXT)?.trim().orEmpty()
            if (scanned.isNotEmpty()) {
                Toast.makeText(this, "Pairing & syncing...", Toast.LENGTH_SHORT).show()
                Thread {
                    val peerAddr = if (scanned.startsWith("ramnotes://")) {
                        val pairRes = LanSyncManager.pairWithQrUri(scanned, repo, context = this)
                        if (pairRes.isFailure) {
                            val errMsg = pairRes.exceptionOrNull()?.message ?: "Pairing failed"
                            mainHandler.post {
                                if (!isDestroyed) Toast.makeText(this, errMsg, Toast.LENGTH_LONG).show()
                            }
                            return@Thread
                        }
                        pairRes.getOrThrow()
                    } else {
                        scanned
                    }
                    getSharedPreferences("ram_notes_sync", Context.MODE_PRIVATE)
                        .edit()
                        .putString("last_peer", peerAddr)
                        .apply()
                    val res = LanSyncManager.syncWithPeer(peerAddr, repo, context = this)
                    mainHandler.post {
                        if (isDestroyed) return@post
                        res.onSuccess { merged ->
                            currentState = merged
                            renderBuckets(merged)
                            Toast.makeText(this, "Paired & synced with $peerAddr!", Toast.LENGTH_SHORT).show()
                        }.onFailure { err ->
                            Toast.makeText(this, err.message ?: "Sync failed", Toast.LENGTH_LONG).show()
                        }
                    }
                }.start()
            }
        }
    }

    private fun showKeyboard(view: View) {
        view.post {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    companion object {
        const val EXTRA_EDIT_TASK_ID = "extra_edit_task_id"
        const val EXTRA_BUCKET_ID = "extra_bucket_id"
        private const val REQ_SCAN_QR = 401
    }
}
