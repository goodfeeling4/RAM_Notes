package com.ramnotes.ram_notes

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.ramnotes.ram_notes.data.RamNotesRepository
import com.ramnotes.ram_notes.data.TaskBucket

/**
 * Configuration activity shown when placing or reconfiguring a home screen bucket widget.
 * Lets the user bind this specific widget instance to any existing bucket or create a new one.
 */
class WidgetConfigureActivity : Activity() {

    private var appWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID
    private lateinit var repo: RamNotesRepository
    private lateinit var bucketsList: LinearLayout
    private lateinit var newBucketInput: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)

        appWidgetId = intent?.extras?.getInt(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID
        ) ?: AppWidgetManager.INVALID_APPWIDGET_ID

        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish()
            return
        }

        repo = RamNotesRepository.getInstance(applicationContext)
        setContentView(R.layout.activity_widget_configure)

        val root = findViewById<View>(R.id.widget_configure_root)
        root.setOnApplyWindowInsetsListener { v, insets ->
            val dp = resources.displayMetrics.density
            val basePad = (16 * dp).toInt()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                v.setPadding(
                    basePad + sys.left,
                    basePad + sys.top,
                    basePad + sys.right,
                    basePad + sys.bottom
                )
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(
                    basePad + insets.systemWindowInsetLeft,
                    basePad + insets.systemWindowInsetTop,
                    basePad + insets.systemWindowInsetRight,
                    basePad + insets.systemWindowInsetBottom
                )
            }
            insets
        }

        bucketsList = findViewById(R.id.configure_buckets_list)
        newBucketInput = findViewById(R.id.configure_new_bucket_input)

        findViewById<View>(R.id.btn_configure_create_bucket).setOnClickListener {
            createBucketAndBind()
        }
        newBucketInput.setOnEditorActionListener { _, actionId, event ->
            val isEnter = event != null &&
                event.keyCode == KeyEvent.KEYCODE_ENTER &&
                event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_DONE || isEnter) {
                createBucketAndBind()
                true
            } else {
                false
            }
        }

        renderBuckets()
    }

    private fun renderBuckets() {
        val state = repo.loadState()
        val currentMappedId = state.widgetBucketMap[appWidgetId]
        val dp = resources.displayMetrics.density
        bucketsList.removeAllViews()

        for (bucket in state.buckets) {
            val isSelected = bucket.id == currentMappedId
            bucketsList.addView(buildBucketChoiceRow(bucket, isSelected, dp))
        }
    }

    private fun buildBucketChoiceRow(bucket: TaskBucket, isSelected: Boolean, dp: Float): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding((14 * dp).toInt(), (14 * dp).toInt(), (14 * dp).toInt(), (14 * dp).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 14f * dp
                setColor(getColor(if (isSelected) R.color.accent_soft else R.color.bg_now_card))
                setStroke(
                    (1.2f * dp).toInt().coerceAtLeast(1),
                    getColor(if (isSelected) R.color.accent else R.color.border_card)
                )
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (10 * dp).toInt() }
        }

        val nameView = TextView(this).apply {
            text = bucket.name
            textSize = 15.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val countLabel = if (bucket.tasks.size == 1) "1 task" else "${bucket.tasks.size} tasks"
        val metaView = TextView(this).apply {
            text = if (isSelected) "$countLabel · Current" else countLabel
            textSize = 12.5f
            setTextColor(getColor(if (isSelected) R.color.accent else R.color.text_secondary))
        }

        row.addView(nameView)
        row.addView(metaView)
        row.setOnClickListener { selectBucketAndFinish(bucket.id) }
        return row
    }

    private fun createBucketAndBind() {
        val rawName = newBucketInput.text?.toString()?.trim().orEmpty()
        if (rawName.isEmpty()) {
            newBucketInput.error = "Enter a bucket name"
            return
        }
        val (_, created) = repo.createBucket(rawName)
        selectBucketAndFinish(created.id)
    }

    private fun selectBucketAndFinish(bucketId: String) {
        repo.bindWidgetToBucket(appWidgetId, bucketId)
        RamNotesWidgetProvider.updateWidgetsForIds(this, intArrayOf(appWidgetId))
        val result = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
        setResult(RESULT_OK, result)
        finish()
    }
}
