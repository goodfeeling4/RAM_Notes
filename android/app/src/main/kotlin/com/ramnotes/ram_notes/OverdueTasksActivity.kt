package com.ramnotes.ram_notes

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.ramnotes.ram_notes.data.HotState
import com.ramnotes.ram_notes.data.RamNotesRepository
import com.ramnotes.ram_notes.data.SubTask
import com.ramnotes.ram_notes.data.TaskNote

/**
 * Translucent floating popup showing all overdue tasks for a single bucket,
 * launched from the bottom-left Overdue button on home screen widgets or in-app buckets.
 */
class OverdueTasksActivity : Activity() {

    private lateinit var repo: RamNotesRepository
    private lateinit var currentState: HotState
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var bucketId: String
    private lateinit var badgeText: TextView
    private lateinit var bucketTitleText: TextView
    private lateinit var scrollView: ScrollView
    private lateinit var tasksContainer: LinearLayout
    private lateinit var emptyView: TextView

    private val stateListener: (HotState) -> Unit = { newState ->
        mainHandler.post {
            if (!isDestroyed) {
                currentState = newState
                renderOverdueTasks(newState)
            }
        }
    }

    private val minuteRefreshRunnable = object : Runnable {
        override fun run() {
            if (!isDestroyed) {
                renderOverdueTasks(currentState)
                mainHandler.postDelayed(this, 60_000L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repo = RamNotesRepository.getInstance(applicationContext)
        currentState = repo.loadState()
        bucketId = intent.getStringExtra(EXTRA_BUCKET_ID).orEmpty()

        setContentView(R.layout.activity_overdue_tasks)

        val scrim = findViewById<View>(R.id.overdue_scrim)
        val header = findViewById<View>(R.id.overdue_header)
        val closeBtn = findViewById<View>(R.id.btn_overdue_close)
        badgeText = findViewById(R.id.overdue_badge_text)
        bucketTitleText = findViewById(R.id.overdue_bucket_title)
        scrollView = findViewById(R.id.overdue_scroll_view)
        tasksContainer = findViewById(R.id.overdue_tasks_container)
        emptyView = findViewById(R.id.overdue_empty_view)

        val dp = resources.displayMetrics.density
        val padH = (16 * dp).toInt()
        val padTop = (40 * dp).toInt()
        val padBottom = (24 * dp).toInt()
        scrim.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(
                    padH + sys.left,
                    padTop + sys.top,
                    padH + sys.right,
                    padBottom + sys.bottom
                )
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(
                    padH + insets.systemWindowInsetLeft,
                    padTop + insets.systemWindowInsetTop,
                    padH + insets.systemWindowInsetRight,
                    padBottom + insets.systemWindowInsetBottom
                )
            }
            insets
        }

        scrim.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (scrim.height <= 0 || header.height <= 0) return@addOnLayoutChangeListener
            val cardPadding = (24 * dp).toInt()
            val maxScrollHeight = (
                scrim.height - scrim.paddingTop - scrim.paddingBottom - header.height - cardPadding
                ).coerceAtLeast(0)
            if (maxScrollHeight <= 0) return@addOnLayoutChangeListener
            val lp = scrollView.layoutParams ?: return@addOnLayoutChangeListener
            val widthSpec = View.MeasureSpec.makeMeasureSpec(
                (scrim.width - scrim.paddingStart - scrim.paddingEnd - cardPadding).coerceAtLeast(0),
                View.MeasureSpec.EXACTLY
            )
            val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            tasksContainer.measure(widthSpec, heightSpec)
            val desired = if (tasksContainer.measuredHeight > maxScrollHeight) {
                maxScrollHeight
            } else {
                ViewGroup.LayoutParams.WRAP_CONTENT
            }
            if (lp.height != desired) {
                lp.height = desired
                scrollView.layoutParams = lp
            }
        }

        scrim.setOnClickListener { finish() }
        closeBtn.setOnClickListener { finish() }

        renderOverdueTasks(currentState)
    }

    override fun onStart() {
        super.onStart()
        repo.addListener(stateListener)
        currentState = repo.loadState()
        renderOverdueTasks(currentState)
        mainHandler.removeCallbacks(minuteRefreshRunnable)
        mainHandler.postDelayed(minuteRefreshRunnable, 60_000L)
    }

    override fun onStop() {
        super.onStop()
        mainHandler.removeCallbacks(minuteRefreshRunnable)
        repo.removeListener(stateListener)
    }

    private fun renderOverdueTasks(state: HotState) {
        val bucket = state.bucketOrDefault(bucketId)
        val resolvedBucketId = bucket.id
        val nowMs = System.currentTimeMillis()
        val overdueTasks = bucket.overdueTasks(nowMs)

        bucketTitleText.text = bucket.name
        badgeText.text = if (overdueTasks.isEmpty()) "Overdue" else "Overdue (${overdueTasks.size})"

        tasksContainer.removeAllViews()
        if (overdueTasks.isEmpty()) {
            scrollView.visibility = View.GONE
            emptyView.visibility = View.VISIBLE
            emptyView.text = "No overdue tasks in \"${bucket.name}\"."
            return
        }

        scrollView.visibility = View.VISIBLE
        emptyView.visibility = View.GONE

        val inflater = LayoutInflater.from(this)
        val dp = resources.displayMetrics.density
        val rowSpacingPx = (6 * dp).toInt()
        val callbacks = object : BucketTaskRowBinder.Callbacks {
            override fun onToggleSubNotes(task: TaskNote) {
                currentState = repo.toggleTaskSubNotes(task.id, bucketId = resolvedBucketId)
                renderOverdueTasks(currentState)
            }

            override fun onOpenMarkdown(task: TaskNote, subTask: SubTask?) {
                startActivity(
                    MarkdownEditorActivity.createIntent(
                        context = this@OverdueTasksActivity,
                        bucketId = resolvedBucketId,
                        taskId = task.id,
                        subTaskId = subTask?.id
                    )
                )
            }

            override fun onTogglePin(task: TaskNote) {
                currentState = repo.toggleTaskPinned(task.id, bucketId = resolvedBucketId)
                renderOverdueTasks(currentState)
            }

            override fun onEditTask(task: TaskNote, subTask: SubTask?) {
                val editIntent = Intent(this@OverdueTasksActivity, QuickCaptureActivity::class.java).apply {
                    data = Uri.parse(
                        if (subTask != null) {
                            "ramnotes://overdue/edit/${task.id}/${subTask.id}"
                        } else {
                            "ramnotes://overdue/edit/${task.id}"
                        }
                    )
                    putExtra(QuickCaptureActivity.EXTRA_BUCKET_ID, resolvedBucketId)
                    putExtra(QuickCaptureActivity.EXTRA_EDIT_TASK_ID, task.id)
                    if (subTask != null) {
                        putExtra(QuickCaptureActivity.EXTRA_EDIT_SUBTASK_ID, subTask.id)
                    }
                }
                startActivity(editIntent)
            }

            override fun onDeleteTask(task: TaskNote) {
                currentState = repo.deleteTask(task.id, bucketId = resolvedBucketId)
                renderOverdueTasks(currentState)
            }

            override fun onToggleSubTaskDone(parentTask: TaskNote, subTask: SubTask) {
                currentState = repo.toggleSubTaskDone(parentTask.id, subTask.id, bucketId = resolvedBucketId)
                renderOverdueTasks(currentState)
            }
        }

        for (task in overdueTasks) {
            val taskRow = BucketTaskRowBinder.buildTaskRow(
                context = this,
                inflater = inflater,
                parent = tasksContainer,
                task = task,
                nowMs = nowMs,
                bottomMarginPx = rowSpacingPx,
                callbacks = callbacks
            )
            tasksContainer.addView(taskRow)

            if (task.isSubNotesVisible) {
                for (sub in task.orderedSubTasks) {
                    val subRow = BucketTaskRowBinder.buildSubTaskRow(
                        context = this,
                        inflater = inflater,
                        parent = tasksContainer,
                        parentTask = task,
                        subTask = sub,
                        nowMs = nowMs,
                        bottomMarginPx = rowSpacingPx,
                        callbacks = callbacks
                    )
                    tasksContainer.addView(subRow)
                }
            }
        }
    }

    companion object {
        const val EXTRA_BUCKET_ID = "extra_bucket_id"

        fun createIntent(context: Context, bucketId: String): Intent {
            return Intent(context, OverdueTasksActivity::class.java).apply {
                putExtra(EXTRA_BUCKET_ID, bucketId)
            }
        }
    }
}
