package com.ramnotes.ram_notes

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.Editable
import android.text.Spannable
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.view.View
import android.view.WindowInsets
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.ramnotes.ram_notes.data.MarkdownFileStore
import com.ramnotes.ram_notes.data.RamNotesRepository
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque

/**
 * Full-featured `.md` file editor and live CommonMark/GFM WebView previewer
 * directly linked to any TaskNote or SubTask.
 */
class MarkdownEditorActivity : Activity() {

    private enum class ViewMode { EDIT, SPLIT, PREVIEW }

    private lateinit var repo: RamNotesRepository
    private lateinit var bucketId: String
    private lateinit var taskId: String
    private var subTaskId: String? = null
    private var ownerTitle: String = "Note"

    private lateinit var contextLabel: TextView
    private lateinit var filenameInput: EditText
    private lateinit var saveBtn: TextView
    private lateinit var modeEditBtn: TextView
    private lateinit var modeSplitBtn: TextView
    private lateinit var modePreviewBtn: TextView
    private lateinit var toolbarScroll: View
    private lateinit var toolbarContainer: LinearLayout
    private lateinit var findBar: View
    private lateinit var findInput: EditText
    private lateinit var replaceInput: EditText
    private lateinit var findCount: TextView
    private lateinit var workspace: LinearLayout
    private lateinit var editorScroll: View
    private lateinit var editorInput: EditText
    private lateinit var splitDivider: View
    private lateinit var previewWebView: WebView
    private lateinit var statusStats: TextView
    private lateinit var statusSaved: TextView

    private var currentMode: ViewMode = ViewMode.EDIT
    private var softWrapEnabled: Boolean = true
    private var wrapToggleBtn: TextView? = null
    private var isDirty: Boolean = false
    private var suppressWatcher: Boolean = false
    private var lastSavedFileName: String = ""
    private var lastSavedContent: String = ""
    private var loadedMdUpdatedAtMs: Long = 0L
    private var remoteConflictNotified: Boolean = false
    private var lastSearchIndex: Int = -1
    private var stateListener: ((com.ramnotes.ram_notes.data.HotState) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingRefreshRunnable: Runnable? = null
    private var pendingSyntaxRunnable: Runnable? = null
    private val jsBridgeToken: String = com.ramnotes.ram_notes.data.DeviceIdentity.randomHex16()
    private var previewShellLoaded: Boolean = false
    private var previewShellNight: Boolean = false
    private var cachedStatsSource: String? = null
    private var cachedLinesCount: Int = 1
    private var cachedWordsCount: Int = 0
    private var cachedCharsCount: Int = 0

    private val undoStack = ArrayDeque<String>()
    private val redoStack = ArrayDeque<String>()
    private var lastSnapshot: String = ""

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repo = RamNotesRepository.getInstance(applicationContext)

        bucketId = intent.getStringExtra(EXTRA_BUCKET_ID).orEmpty()
        taskId = intent.getStringExtra(EXTRA_TASK_ID).orEmpty()
        subTaskId = intent.getStringExtra(EXTRA_SUBTASK_ID)?.takeIf { it.isNotBlank() }

        val state = repo.loadState()
        val ownerBucket = if (bucketId.isNotBlank()) state.bucketById(bucketId) else state.findBucketContainingTask(taskId)
        val task = ownerBucket?.tasks?.firstOrNull { it.id == taskId }
            ?: state.findBucketContainingTask(taskId)?.also { bucketId = it.id }?.tasks?.firstOrNull { it.id == taskId }

        if (task == null) {
            Toast.makeText(this, "Task no longer exists", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (bucketId.isBlank()) {
            bucketId = ownerBucket?.id.orEmpty()
        }

        val subTask = subTaskId?.let { sid -> task.subtasks.firstOrNull { it.id == sid } }
        if (subTaskId != null && subTask == null) {
            Toast.makeText(this, "Subtask no longer exists", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        ownerTitle = subTask?.title ?: task.title
        val initialFileName = (subTask?.mdFileName ?: task.mdFileName).ifBlank {
            MarkdownFileStore.defaultFileName(ownerTitle)
        }
        val initialContent = subTask?.mdContent ?: task.mdContent

        setContentView(R.layout.activity_markdown_editor)

        val root = findViewById<View>(R.id.md_editor_root)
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
        runCatching {
            editorInput.typeface = Typeface.createFromAsset(assets, "fonts/DejaVuSansMono.ttf")
        }
        setupWebView()
        buildToolbar()
        wireControls()

        contextLabel.text = if (subTask != null) {
            "Subtask of \"${task.title}\" · ${subTask.title}"
        } else {
            "Task · ${task.title}"
        }

        lastSavedFileName = initialFileName
        lastSavedContent = initialContent
        loadedMdUpdatedAtMs = subTask?.mdUpdatedAtMs ?: task.mdUpdatedAtMs
        lastSnapshot = initialContent

        suppressWatcher = true
        filenameInput.setText(initialFileName)
        editorInput.setText(initialContent)
        suppressWatcher = false

        val hasBoxDiagrams = initialContent.any { it in '\u2500'..'\u257F' }
        setEditorSoftWrap(!hasBoxDiagrams)

        applyEditorSyntaxSpans(editorInput.text)
        updateStats()

        // Default to Preview when opening an existing non-empty .md file, Edit when empty
        val startMode = if (initialContent.isBlank()) ViewMode.EDIT else ViewMode.PREVIEW
        setViewMode(startMode)
        updateDirtyUi(false)

        val listener: (com.ramnotes.ram_notes.data.HotState) -> Unit = { updatedState ->
            val targetTask = (if (bucketId.isNotBlank()) updatedState.bucketById(bucketId) else null)
                ?.tasks?.firstOrNull { it.id == taskId }
                ?: updatedState.findBucketContainingTask(taskId)?.tasks?.firstOrNull { it.id == taskId }
            val remoteSub = subTaskId?.let { sid -> targetTask?.subtasks?.firstOrNull { it.id == sid } }
            val remoteUpdatedAt = if (subTaskId != null) remoteSub?.mdUpdatedAtMs ?: 0L else targetTask?.mdUpdatedAtMs ?: 0L
            val remoteFile = (if (subTaskId != null) remoteSub?.mdFileName else targetTask?.mdFileName)
                .orEmpty().ifBlank { MarkdownFileStore.defaultFileName(ownerTitle) }
            val remoteBody = if (subTaskId != null) remoteSub?.mdContent.orEmpty() else targetTask?.mdContent.orEmpty()
            val hasRemoteUpdate = (remoteUpdatedAt > loadedMdUpdatedAtMs &&
                (remoteFile != lastSavedFileName || remoteBody != lastSavedContent)) ||
                (remoteUpdatedAt == 0L && loadedMdUpdatedAtMs == 0L && remoteBody.isNotEmpty() && lastSavedContent.isEmpty())
            if (hasRemoteUpdate) {
                mainHandler.post {
                    if (isDestroyed) return@post
                    if (!isDirty) {
                        loadedMdUpdatedAtMs = remoteUpdatedAt
                        lastSavedFileName = remoteFile
                        lastSavedContent = remoteBody
                        lastSnapshot = remoteBody
                        suppressWatcher = true
                        filenameInput.setText(remoteFile)
                        editorInput.setText(remoteBody)
                        suppressWatcher = false
                        applyEditorSyntaxSpans(editorInput.text)
                        updateStats()
                        updateDirtyUi(false)
                        if (currentMode != ViewMode.EDIT) {
                            renderPreview()
                        }
                    } else if (!remoteConflictNotified) {
                        remoteConflictNotified = true
                        Toast.makeText(
                            this,
                            "Remote update synced while editing — saving keeps your local edits",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
        stateListener = listener
        repo.addListener(listener)
    }

    override fun onPause() {
        super.onPause()
        if (isDirty) {
            saveDocument(showToast = false)
        }
    }

    override fun onDestroy() {
        stateListener?.let { repo.removeListener(it) }
        stateListener = null
        pendingRefreshRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingSyntaxRunnable?.let { mainHandler.removeCallbacks(it) }
        previewWebView.destroy()
        super.onDestroy()
    }

    private fun bindViews() {
        contextLabel = findViewById(R.id.md_context_label)
        filenameInput = findViewById(R.id.md_filename_input)
        saveBtn = findViewById(R.id.md_btn_save)
        modeEditBtn = findViewById(R.id.md_mode_edit)
        modeSplitBtn = findViewById(R.id.md_mode_split)
        modePreviewBtn = findViewById(R.id.md_mode_preview)
        toolbarScroll = findViewById(R.id.md_toolbar_scroll)
        toolbarContainer = findViewById(R.id.md_toolbar_container)
        findBar = findViewById(R.id.md_find_bar)
        findInput = findViewById(R.id.md_find_input)
        replaceInput = findViewById(R.id.md_replace_input)
        findCount = findViewById(R.id.md_find_count)
        workspace = findViewById(R.id.md_workspace)
        editorScroll = findViewById(R.id.md_editor_scroll)
        editorInput = findViewById(R.id.md_editor_input)
        splitDivider = findViewById(R.id.md_split_divider)
        previewWebView = findViewById(R.id.md_preview_webview)
        statusStats = findViewById(R.id.md_status_stats)
        statusSaved = findViewById(R.id.md_status_saved)
    }

    private fun isNightTheme(): Boolean {
        val mode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mode == Configuration.UI_MODE_NIGHT_YES
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        previewWebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            builtInZoomControls = true
            displayZoomControls = false
        }
        previewWebView.addJavascriptInterface(MdJsBridge(), "MdBridge")
        previewWebView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url?.toString().orEmpty()
                if (url == "https://appassets.androidplatform.net/assets/fonts/DejaVuSansMono.ttf") {
                    return runCatching {
                        val stream = assets.open("fonts/DejaVuSansMono.ttf")
                        WebResourceResponse(
                            "font/ttf",
                            null,
                            200,
                            "OK",
                            mapOf("Access-Control-Allow-Origin" to "*"),
                            stream
                        )
                    }.getOrNull()
                }
                if (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) {
                    // Block external network fetches from synced Markdown previews (tracking pixels / LAN SSRF).
                    return WebResourceResponse(
                        "text/plain",
                        "utf-8",
                        403,
                        "Blocked",
                        emptyMap(),
                        java.io.ByteArrayInputStream(ByteArray(0))
                    )
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                previewShellLoaded = true
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString().orEmpty()
                if (url.startsWith("#")) {
                    val slug = url.removePrefix("#")
                    previewWebView.evaluateJavascript("mdScrollToAnchor(${org.json.JSONObject.quote(slug)})", null)
                    return true
                }
                if (url.startsWith("http://") || url.startsWith("https://") || url.startsWith("mailto:")) {
                    runCatching {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    }
                    return true
                }
                // Block any unexpected scheme (file://, content://, javascript:, intent:, etc.)
                return true
            }
        }
    }

    private inner class MdJsBridge {
        @JavascriptInterface
        fun toggleTask(index: Int, checked: Boolean, token: String) {
            if (token != jsBridgeToken) return
            mainHandler.post {
                val current = editorInput.text?.toString().orEmpty()
                val updated = MarkdownEngine.toggleTaskCheckbox(current, index, checked)
                if (updated != current) {
                    pushUndoSnapshot(current)
                    suppressWatcher = true
                    val sel = editorInput.selectionStart.coerceIn(0, updated.length)
                    editorInput.setText(updated)
                    editorInput.setSelection(sel)
                    suppressWatcher = false
                    applyEditorSyntaxSpans(editorInput.text)
                    updateStats()
                    saveDocument(showToast = false)
                    renderPreview()
                }
            }
        }

        @JavascriptInterface
        fun copyCode(text: String, token: String) {
            if (token != jsBridgeToken) return
            mainHandler.post {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Markdown code", text))
                Toast.makeText(this@MarkdownEditorActivity, "Code copied", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun wireControls() {
        findViewById<View>(R.id.md_btn_back).setOnClickListener {
            if (isDirty) saveDocument(showToast = false)
            finish()
        }
        saveBtn.setOnClickListener { saveDocument(showToast = true) }
        modeEditBtn.setOnClickListener { setViewMode(ViewMode.EDIT) }
        modeSplitBtn.setOnClickListener { setViewMode(ViewMode.SPLIT) }
        modePreviewBtn.setOnClickListener { setViewMode(ViewMode.PREVIEW) }

        findViewById<View>(R.id.md_btn_outline).setOnClickListener { showOutlineDialog() }
        findViewById<View>(R.id.md_btn_open).setOnClickListener { openMarkdownFilePicker() }
        findViewById<View>(R.id.md_btn_export).setOnClickListener { exportMarkdownFilePicker() }
        findViewById<View>(R.id.md_btn_share).setOnClickListener { shareMarkdownFile() }
        findViewById<View>(R.id.md_btn_unlink).setOnClickListener { confirmUnlinkMarkdown() }

        wireFindReplace()

        filenameInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!suppressWatcher) {
                    updateDirtyUi(true)
                }
            }
        })

        editorInput.addTextChangedListener(object : TextWatcher {
            private var insertedNewlineAt: Int = -1

            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                if (suppressWatcher) return
                val cur = s?.toString().orEmpty()
                if (cur != lastSnapshot) {
                    pushUndoSnapshot(lastSnapshot)
                    lastSnapshot = cur
                }
            }

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (suppressWatcher || s == null) return
                insertedNewlineAt = if (count == 1 && before == 0 && start < s.length && s[start] == '\n') {
                    start
                } else {
                    -1
                }
            }

            override fun afterTextChanged(s: Editable?) {
                if (suppressWatcher || s == null) return
                if (insertedNewlineAt >= 0) {
                    val handled = applySmartListContinuation(s, insertedNewlineAt)
                    insertedNewlineAt = -1
                    if (handled) return
                }
                lastSnapshot = s.toString()
                scheduleSyntaxHighlight(s)
                updateStats()
                updateDirtyUi(true)
                schedulePreviewRefresh()
            }
        })
    }

    private fun applySmartListContinuation(editable: Editable, newlinePos: Int): Boolean {
        val before = editable.subSequence(0, newlinePos).toString()
        val prevLineStart = before.lastIndexOf('\n').let { if (it < 0) 0 else it + 1 }
        val prevLine = before.substring(prevLineStart)
        val indent = prevLine.takeWhile { it == ' ' || it == '\t' }
        val trimmed = prevLine.substring(indent.length)

        val nextPrefix: String? = when {
            trimmed.startsWith("- [ ] ") || trimmed.startsWith("- [x] ") || trimmed.startsWith("- [X] ") -> {
                val rest = trimmed.substring(6)
                if (rest.isBlank()) "" else "$indent- [ ] "
            }
            trimmed.startsWith("- ") || trimmed.startsWith("* ") || trimmed.startsWith("+ ") -> {
                val rest = trimmed.substring(2)
                if (rest.isBlank()) "" else "$indent${trimmed.take(2)}"
            }
            trimmed.startsWith("> ") -> {
                val rest = trimmed.substring(2)
                if (rest.isBlank()) "" else "$indent> "
            }
            else -> {
                val dotIdx = trimmed.indexOf(". ")
                if (dotIdx > 0 && trimmed.substring(0, dotIdx).all { it.isDigit() }) {
                    val num = trimmed.substring(0, dotIdx).toIntOrNull()
                    val rest = trimmed.substring(dotIdx + 2)
                    if (num == null) null else if (rest.isBlank()) "" else "$indent${num + 1}. "
                } else {
                    null
                }
            }
        }

        if (nextPrefix == null) return false

        suppressWatcher = true
        if (nextPrefix.isEmpty()) {
            // Double Enter on empty list item -> remove prefix & keep newline
            editable.delete(prevLineStart, newlinePos)
        } else {
            editable.insert(newlinePos + 1, nextPrefix)
        }
        suppressWatcher = false
        lastSnapshot = editable.toString()
        applyEditorSyntaxSpans(editable)
        updateStats()
        updateDirtyUi(true)
        schedulePreviewRefresh()
        return true
    }

    private fun pushUndoSnapshot(text: String) {
        if (undoStack.peekFirst() == text) return
        undoStack.addFirst(text)
        while (undoStack.size > 60) {
            undoStack.removeLast()
        }
        redoStack.clear()
    }

    private fun performUndo() {
        val prev = undoStack.pollFirst() ?: return
        val cur = editorInput.text?.toString().orEmpty()
        redoStack.addFirst(cur)
        suppressWatcher = true
        editorInput.setText(prev)
        editorInput.setSelection(prev.length)
        suppressWatcher = false
        lastSnapshot = prev
        applyEditorSyntaxSpans(editorInput.text)
        updateStats()
        updateDirtyUi(true)
        schedulePreviewRefresh()
    }

    private fun performRedo() {
        val next = redoStack.pollFirst() ?: return
        val cur = editorInput.text?.toString().orEmpty()
        undoStack.addFirst(cur)
        suppressWatcher = true
        editorInput.setText(next)
        editorInput.setSelection(next.length)
        suppressWatcher = false
        lastSnapshot = next
        applyEditorSyntaxSpans(editorInput.text)
        updateStats()
        updateDirtyUi(true)
        schedulePreviewRefresh()
    }

    private fun buildToolbar() {
        val dp = resources.displayMetrics.density
        val iconTint = android.content.res.ColorStateList.valueOf(getColor(R.color.text_secondary))
        fun addTool(label: String, iconRes: Int? = null, action: () -> Unit) {
            val btn = TextView(this).apply {
                text = label
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                gravity = android.view.Gravity.CENTER
                minWidth = (42 * dp).toInt()
                minHeight = (38 * dp).toInt()
                setTextColor(getColor(R.color.text_primary))
                setBackgroundResource(R.drawable.bg_pill_muted)
                if (iconRes != null) {
                    setCompoundDrawablesRelativeWithIntrinsicBounds(iconRes, 0, 0, 0)
                    compoundDrawablePadding = (4 * dp).toInt()
                    compoundDrawableTintList = iconTint
                }
                setPadding((11 * dp).toInt(), (7 * dp).toInt(), (11 * dp).toInt(), (7 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (6 * dp).toInt() }
                setOnClickListener { action() }
            }
            toolbarContainer.addView(btn)
        }

        addTool("H1") { prefixCurrentLine("# ") }
        addTool("H2") { prefixCurrentLine("## ") }
        addTool("H3") { prefixCurrentLine("### ") }
        addTool("B") { wrapSelection("**", "**", "bold") }
        addTool("I") { wrapSelection("*", "*", "italic") }
        addTool("S") { wrapSelection("~~", "~~", "strike") }
        addTool("`Code`") { wrapSelection("`", "`", "code") }
        addTool("{ }") { wrapSelection("```\n", "\n```", "// code") }
        addTool("Task", R.drawable.ic_checklist) { prefixCurrentLine("- [ ] ") }
        addTool("List", R.drawable.ic_list_bullet) { prefixCurrentLine("- ") }
        addTool("1.", R.drawable.ic_list_num) { prefixCurrentLine("1. ") }
        addTool("Quote", R.drawable.ic_quote) { prefixCurrentLine("> ") }
        addTool("Link", R.drawable.ic_link) { wrapSelection("[", "](https://)", "title") }
        addTool("Img", R.drawable.ic_image) { wrapSelection("![", "](https://)", "alt") }
        addTool("Table", R.drawable.ic_table) {
            insertSnippet("\n| Column 1 | Column 2 | Column 3 |\n| :--- | :---: | ---: |\n| Cell 1 | Cell 2 | Cell 3 |\n")
        }
        addTool("---") { insertSnippet("\n---\n") }
        addTool("∑") { wrapSelection("$$", "$$", "E = mc^2") }
        addTool("Note", R.drawable.ic_note) { insertSnippet("\n> [!NOTE]\n> ") }
        addTool("→") { prefixCurrentLine("  ") }
        addTool("←") { unindentCurrentLine() }
        addTool("Undo", R.drawable.ic_undo) { performUndo() }
        addTool("Redo", R.drawable.ic_redo) { performRedo() }

        val wrapBtn = TextView(this).apply {
            text = if (softWrapEnabled) "Wrap: On" else "Wrap: Off"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            gravity = android.view.Gravity.CENTER
            minWidth = (42 * dp).toInt()
            minHeight = (38 * dp).toInt()
            setTextColor(getColor(R.color.text_primary))
            setBackgroundResource(R.drawable.bg_pill_muted)
            setPadding((11 * dp).toInt(), (7 * dp).toInt(), (11 * dp).toInt(), (7 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (6 * dp).toInt() }
            setOnClickListener { setEditorSoftWrap(!softWrapEnabled) }
        }
        wrapToggleBtn = wrapBtn
        toolbarContainer.addView(wrapBtn)
    }

    private fun setEditorSoftWrap(enabled: Boolean) {
        softWrapEnabled = enabled
        editorInput.setHorizontallyScrolling(!enabled)
        editorInput.setLineSpacing(0f, if (enabled) 1.35f else 1.0f)
        wrapToggleBtn?.text = if (enabled) "Wrap: On" else "Wrap: Off"
    }

    private fun wrapSelection(prefix: String, suffix: String, placeholder: String) {
        val ed = editorInput.text ?: return
        val start = editorInput.selectionStart.coerceAtLeast(0)
        val end = editorInput.selectionEnd.coerceAtLeast(0)
        val a = minOf(start, end)
        val b = maxOf(start, end)
        if (b > a) {
            val selected = ed.subSequence(a, b).toString()
            ed.replace(a, b, "$prefix$selected$suffix")
            editorInput.setSelection(a + prefix.length + selected.length + suffix.length)
        } else {
            ed.insert(a, "$prefix$placeholder$suffix")
            editorInput.setSelection(a + prefix.length, a + prefix.length + placeholder.length)
        }
        editorInput.requestFocus()
    }

    private fun prefixCurrentLine(prefix: String) {
        val ed = editorInput.text ?: return
        val cur = editorInput.selectionStart.coerceAtLeast(0)
        val lineStart = ed.subSequence(0, cur).toString().lastIndexOf('\n').let { if (it < 0) 0 else it + 1 }
        ed.insert(lineStart, prefix)
        editorInput.setSelection((cur + prefix.length).coerceAtMost(ed.length))
        editorInput.requestFocus()
    }

    private fun unindentCurrentLine() {
        val ed = editorInput.text ?: return
        val cur = editorInput.selectionStart.coerceAtLeast(0)
        val lineStart = ed.subSequence(0, cur).toString().lastIndexOf('\n').let { if (it < 0) 0 else it + 1 }
        val lineEnd = ed.toString().indexOf('\n', lineStart).let { if (it < 0) ed.length else it }
        val line = ed.subSequence(lineStart, lineEnd).toString()
        val removeCount = when {
            line.startsWith("  ") -> 2
            line.startsWith("\t") || line.startsWith(" ") -> 1
            else -> 0
        }
        if (removeCount > 0) {
            ed.delete(lineStart, lineStart + removeCount)
        }
    }

    private fun insertSnippet(snippet: String) {
        val ed = editorInput.text ?: return
        val pos = editorInput.selectionStart.coerceAtLeast(0)
        ed.insert(pos, snippet)
        editorInput.setSelection((pos + snippet.length).coerceAtMost(ed.length))
        editorInput.requestFocus()
    }

    private fun scheduleSyntaxHighlight(editable: Editable?) {
        if (editable == null) return
        pendingSyntaxRunnable?.let { mainHandler.removeCallbacks(it) }
        if (editable.length <= 800) {
            applyEditorSyntaxSpans(editable)
            return
        }
        val r = Runnable {
            applyEditorSyntaxSpans(editorInput.text)
        }
        pendingSyntaxRunnable = r
        mainHandler.postDelayed(r, 110L)
    }

    private fun applyEditorSyntaxSpans(editable: Editable?) {
        if (editable == null) return
        val existingSpans = editable.getSpans(0, editable.length, Any::class.java)
        for (sp in existingSpans) {
            if (sp is ForegroundColorSpan || sp is BackgroundColorSpan || sp is StyleSpan || sp is StrikethroughSpan) {
                editable.removeSpan(sp)
            }
        }
        if (editable.length > 32_000) {
            // Skip full-document span rebuild on very large files to avoid main-thread stutter.
            return
        }

        val text = editable.toString()
        val isDark = isNightTheme()
        val headingCol = if (isDark) 0xFFFB923C.toInt() else 0xFFC2410C.toInt()
        val codeBg = if (isDark) 0xFF1E293B.toInt() else 0xFFE2E8F0.toInt()
        val linkCol = if (isDark) 0xFF60A5FA.toInt() else 0xFF2563EB.toInt()
        val quoteCol = if (isDark) 0xFF94A3B8.toInt() else 0xFF64748B.toInt()
        val markerCol = if (isDark) 0xFF34D399.toInt() else 0xFF059669.toInt()

        var offset = 0
        var inFence = false
        var fenceStart = 0
        val lines = text.split("\n")
        for (i in lines.indices) {
            val line = lines[i]
            val lineEnd = offset + line.length
            val trimmed = line.trimStart()
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                if (!inFence) {
                    inFence = true
                    fenceStart = offset
                } else {
                    editable.setSpan(BackgroundColorSpan(codeBg), fenceStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    inFence = false
                }
                offset = lineEnd + 1
                continue
            }
            if (inFence) {
                offset = lineEnd + 1
                continue
            }

            when {
                trimmed.startsWith("#") -> {
                    editable.setSpan(ForegroundColorSpan(headingCol), offset, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    editable.setSpan(StyleSpan(Typeface.BOLD), offset, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                trimmed.startsWith(">") -> {
                    editable.setSpan(ForegroundColorSpan(quoteCol), offset, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    editable.setSpan(StyleSpan(Typeface.ITALIC), offset, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                trimmed.startsWith("- [ ] ") || trimmed.startsWith("- [x] ") || trimmed.startsWith("- [X] ") -> {
                    val lead = line.length - trimmed.length
                    editable.setSpan(ForegroundColorSpan(markerCol), offset + lead, offset + lead + 6, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    editable.setSpan(StyleSpan(Typeface.BOLD), offset + lead, offset + lead + 6, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                trimmed.startsWith("- ") || trimmed.startsWith("* ") || trimmed.startsWith("+ ") -> {
                    val lead = line.length - trimmed.length
                    editable.setSpan(ForegroundColorSpan(markerCol), offset + lead, offset + lead + 2, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    editable.setSpan(StyleSpan(Typeface.BOLD), offset + lead, offset + lead + 2, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }

            for (m in REGEX_INLINE_CODE.findAll(line)) {
                editable.setSpan(BackgroundColorSpan(codeBg), offset + m.range.first, offset + m.range.last + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            for (m in REGEX_BOLD.findAll(line)) {
                editable.setSpan(StyleSpan(Typeface.BOLD), offset + m.range.first, offset + m.range.last + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            for (m in REGEX_STRIKE.findAll(line)) {
                editable.setSpan(StrikethroughSpan(), offset + m.range.first, offset + m.range.last + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            for (m in REGEX_LINK.findAll(line)) {
                editable.setSpan(ForegroundColorSpan(linkCol), offset + m.range.first, offset + m.range.last + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }

            offset = lineEnd + 1
        }
        if (inFence && fenceStart < text.length) {
            editable.setSpan(BackgroundColorSpan(codeBg), fenceStart, text.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun setViewMode(mode: ViewMode) {
        currentMode = mode
        val isWide = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE ||
            resources.configuration.screenWidthDp >= 700
        workspace.orientation = if (isWide && mode == ViewMode.SPLIT) {
            LinearLayout.HORIZONTAL
        } else {
            LinearLayout.VERTICAL
        }

        val edLp = editorScroll.layoutParams as LinearLayout.LayoutParams
        val pvLp = previewWebView.layoutParams as LinearLayout.LayoutParams
        val divLp = splitDivider.layoutParams as LinearLayout.LayoutParams

        when (mode) {
            ViewMode.EDIT -> {
                editorScroll.visibility = View.VISIBLE
                splitDivider.visibility = View.GONE
                previewWebView.visibility = View.GONE
                toolbarScroll.visibility = View.VISIBLE
                edLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                edLp.height = 0
                edLp.weight = 1f
            }
            ViewMode.SPLIT -> {
                editorScroll.visibility = View.VISIBLE
                splitDivider.visibility = View.VISIBLE
                previewWebView.visibility = View.VISIBLE
                toolbarScroll.visibility = View.VISIBLE
                if (isWide) {
                    edLp.width = 0
                    edLp.height = LinearLayout.LayoutParams.MATCH_PARENT
                    edLp.weight = 1f
                    pvLp.width = 0
                    pvLp.height = LinearLayout.LayoutParams.MATCH_PARENT
                    pvLp.weight = 1f
                    divLp.width = (2 * resources.displayMetrics.density).toInt()
                    divLp.height = LinearLayout.LayoutParams.MATCH_PARENT
                } else {
                    edLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                    edLp.height = 0
                    edLp.weight = 1f
                    pvLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                    pvLp.height = 0
                    pvLp.weight = 1f
                    divLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                    divLp.height = (2 * resources.displayMetrics.density).toInt()
                }
                renderPreview()
            }
            ViewMode.PREVIEW -> {
                editorScroll.visibility = View.GONE
                splitDivider.visibility = View.GONE
                previewWebView.visibility = View.VISIBLE
                toolbarScroll.visibility = View.GONE
                pvLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                pvLp.height = 0
                pvLp.weight = 1f
                renderPreview()
            }
        }
        editorScroll.layoutParams = edLp
        previewWebView.layoutParams = pvLp
        splitDivider.layoutParams = divLp

        styleModeButton(modeEditBtn, mode == ViewMode.EDIT)
        styleModeButton(modeSplitBtn, mode == ViewMode.SPLIT)
        styleModeButton(modePreviewBtn, mode == ViewMode.PREVIEW)
    }

    private fun styleModeButton(btn: TextView, active: Boolean) {
        btn.setBackgroundResource(if (active) R.drawable.bg_segmented_active else R.drawable.bg_segmented_idle)
        val fg = if (active) 0xFFFFFFFF.toInt() else getColor(R.color.text_secondary)
        btn.setTextColor(fg)
        btn.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(fg)
    }

    private fun schedulePreviewRefresh() {
        if (currentMode == ViewMode.EDIT) return
        pendingRefreshRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable { renderPreview() }
        pendingRefreshRunnable = r
        mainHandler.postDelayed(r, 150L)
    }

    private fun renderPreview() {
        val md = editorInput.text?.toString().orEmpty()
        val night = isNightTheme()
        if (previewShellLoaded && previewShellNight == night) {
            val bodyHtml = MarkdownEngine.renderBodyHtml(md, bridgeToken = jsBridgeToken)
            previewWebView.evaluateJavascript("mdUpdateBody(${org.json.JSONObject.quote(bodyHtml)})", null)
        } else {
            previewShellLoaded = false
            previewShellNight = night
            val html = MarkdownEngine.renderFullHtml(md, isDark = night, bridgeToken = jsBridgeToken)
            previewWebView.loadDataWithBaseURL(
                "https://appassets.androidplatform.net/",
                html,
                "text/html",
                "UTF-8",
                null
            )
        }
    }

    private fun updateStats() {
        val text = editorInput.text?.toString().orEmpty()
        if (text != cachedStatsSource) {
            cachedStatsSource = text
            cachedLinesCount = if (text.isEmpty()) 1 else text.count { it == '\n' } + 1
            var words = 0
            var inWord = false
            for (ch in text) {
                if (ch.isWhitespace()) {
                    inWord = false
                } else if (!inWord) {
                    inWord = true
                    words++
                }
            }
            cachedWordsCount = words
            cachedCharsCount = text.length
        }
        val sel = editorInput.selectionStart.coerceIn(0, text.length)
        var ln = 1
        var lastNl = -1
        for (idx in 0 until sel) {
            if (text[idx] == '\n') {
                ln++
                lastNl = idx
            }
        }
        val col = sel - lastNl
        statusStats.text = "Ln $ln, Col $col · $cachedLinesCount lines · $cachedWordsCount words · $cachedCharsCount chars"
    }

    private fun updateDirtyUi(dirty: Boolean) {
        isDirty = dirty
        statusSaved.text = if (dirty) "Unsaved *" else "Saved"
    }

    private fun saveDocument(showToast: Boolean) {
        val rawName = filenameInput.text?.toString().orEmpty()
        val cleanName = MarkdownFileStore.sanitizeFileName(rawName, ownerTitle)
        if (filenameInput.text?.toString() != cleanName) {
            suppressWatcher = true
            filenameInput.setText(cleanName)
            suppressWatcher = false
        }
        val content = editorInput.text?.toString().orEmpty()
        val updated = if (subTaskId != null) {
            repo.updateSubTaskMarkdown(taskId, subTaskId!!, cleanName, content, bucketId = bucketId)
        } else {
            repo.updateTaskMarkdown(taskId, cleanName, content, bucketId = bucketId)
        }
        val savedTask = (if (bucketId.isNotBlank()) updated.bucketById(bucketId) else null)
            ?.tasks?.firstOrNull { it.id == taskId }
            ?: updated.findBucketContainingTask(taskId)?.tasks?.firstOrNull { it.id == taskId }
        loadedMdUpdatedAtMs = if (subTaskId != null) {
            savedTask?.subtasks?.firstOrNull { it.id == subTaskId }?.mdUpdatedAtMs ?: System.currentTimeMillis()
        } else {
            savedTask?.mdUpdatedAtMs ?: System.currentTimeMillis()
        }
        remoteConflictNotified = false
        lastSavedFileName = cleanName
        lastSavedContent = content
        updateDirtyUi(false)
        if (showToast) {
            Toast.makeText(this, "Saved $cleanName", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showOutlineDialog() {
        val headings = MarkdownEngine.extractHeadings(editorInput.text?.toString().orEmpty())
        if (headings.isEmpty()) {
            Toast.makeText(this, "No headings (#) in document yet", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = headings.map { h -> "${"  ".repeat((h.level - 1).coerceAtLeast(0))}${h.title}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Table of Contents")
            .setItems(labels) { _, which ->
                val target = headings[which]
                if (currentMode != ViewMode.PREVIEW) {
                    val lines = editorInput.text?.toString().orEmpty().split("\n")
                    var pos = 0
                    for (i in 0 until target.lineIndex.coerceAtMost(lines.size)) {
                        pos += lines[i].length + 1
                    }
                    editorInput.setSelection(pos.coerceIn(0, editorInput.text?.length ?: 0))
                    editorInput.requestFocus()
                }
                if (currentMode != ViewMode.EDIT) {
                    previewWebView.evaluateJavascript("mdScrollToAnchor(${org.json.JSONObject.quote(target.slug)})", null)
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun wireFindReplace() {
        findViewById<View>(R.id.md_btn_find).setOnClickListener {
            val next = findBar.visibility != View.VISIBLE
            findBar.visibility = if (next) View.VISIBLE else View.GONE
            if (next) findInput.requestFocus()
        }
        findViewById<View>(R.id.md_find_close).setOnClickListener {
            findBar.visibility = View.GONE
        }

        fun updateCount() {
            val q = findInput.text?.toString().orEmpty()
            if (q.isEmpty()) {
                findCount.text = ""
                return
            }
            val text = editorInput.text?.toString().orEmpty()
            var count = 0
            var idx = text.indexOf(q, ignoreCase = true)
            while (idx >= 0) {
                count++
                idx = text.indexOf(q, idx + q.length, ignoreCase = true)
            }
            findCount.text = "$count"
        }

        findInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                lastSearchIndex = -1
                updateCount()
            }
        })

        findViewById<View>(R.id.md_find_next).setOnClickListener {
            val q = findInput.text?.toString().orEmpty()
            val text = editorInput.text?.toString().orEmpty()
            if (q.isEmpty() || text.isEmpty()) return@setOnClickListener
            val startFrom = (lastSearchIndex + 1).coerceIn(0, text.length)
            var found = text.indexOf(q, startFrom, ignoreCase = true)
            if (found < 0) found = text.indexOf(q, 0, ignoreCase = true)
            if (found >= 0) {
                lastSearchIndex = found
                if (currentMode == ViewMode.PREVIEW) setViewMode(ViewMode.SPLIT)
                editorInput.requestFocus()
                editorInput.setSelection(found, found + q.length)
            }
        }

        findViewById<View>(R.id.md_find_prev).setOnClickListener {
            val q = findInput.text?.toString().orEmpty()
            val text = editorInput.text?.toString().orEmpty()
            if (q.isEmpty() || text.isEmpty()) return@setOnClickListener
            val beforeIdx = if (lastSearchIndex > 0) lastSearchIndex - 1 else text.length
            var found = text.lastIndexOf(q, beforeIdx, ignoreCase = true)
            if (found < 0) found = text.lastIndexOf(q, text.length, ignoreCase = true)
            if (found >= 0) {
                lastSearchIndex = found
                if (currentMode == ViewMode.PREVIEW) setViewMode(ViewMode.SPLIT)
                editorInput.requestFocus()
                editorInput.setSelection(found, found + q.length)
            }
        }

        findViewById<View>(R.id.md_replace_one).setOnClickListener {
            val q = findInput.text?.toString().orEmpty()
            val rep = replaceInput.text?.toString().orEmpty()
            val ed = editorInput.text ?: return@setOnClickListener
            val s = editorInput.selectionStart.coerceAtLeast(0)
            val e = editorInput.selectionEnd.coerceAtLeast(0)
            if (q.isNotEmpty() && e > s && ed.subSequence(s, e).toString().equals(q, ignoreCase = true)) {
                ed.replace(s, e, rep)
                updateCount()
            }
        }

        findViewById<View>(R.id.md_replace_all).setOnClickListener {
            val q = findInput.text?.toString().orEmpty()
            val rep = replaceInput.text?.toString().orEmpty()
            if (q.isEmpty()) return@setOnClickListener
            val cur = editorInput.text?.toString().orEmpty()
            val next = cur.replace(q, rep, ignoreCase = true)
            if (next != cur) {
                pushUndoSnapshot(cur)
                editorInput.setText(next)
                updateCount()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun openMarkdownFilePicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/markdown", "text/x-markdown", "text/plain"))
        }
        startActivityForResult(intent, REQ_OPEN_MD)
    }

    @Suppress("DEPRECATION")
    private fun exportMarkdownFilePicker() {
        val cleanName = MarkdownFileStore.sanitizeFileName(filenameInput.text?.toString().orEmpty(), ownerTitle)
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/markdown"
            putExtra(Intent.EXTRA_TITLE, cleanName)
        }
        startActivityForResult(intent, REQ_EXPORT_MD)
    }

    private fun shareMarkdownFile() {
        saveDocument(showToast = false)
        val cleanName = MarkdownFileStore.sanitizeFileName(filenameInput.text?.toString().orEmpty(), ownerTitle)
        val content = editorInput.text?.toString().orEmpty()
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/markdown"
            putExtra(Intent.EXTRA_SUBJECT, cleanName)
            putExtra(Intent.EXTRA_TEXT, content)
        }
        startActivity(Intent.createChooser(sendIntent, "Share $cleanName"))
    }

    private fun confirmUnlinkMarkdown() {
        AlertDialog.Builder(this)
            .setTitle("Unlink .md document?")
            .setMessage("This removes the attached Markdown file from \"$ownerTitle\".")
            .setPositiveButton("Unlink") { _, _ ->
                if (subTaskId != null) {
                    repo.updateSubTaskMarkdown(taskId, subTaskId!!, "", "", bucketId = bucketId)
                } else {
                    repo.updateTaskMarkdown(taskId, "", "", bucketId = bucketId)
                }
                isDirty = false
                Toast.makeText(this, "Markdown unlinked", Toast.LENGTH_SHORT).show()
                finish()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_OPEN_MD -> {
                val maxImportBytes = 4 * 1024 * 1024
                val content = runCatching {
                    contentResolver.openInputStream(uri)?.use { stream ->
                        val limited = ByteArray(maxImportBytes + 1)
                        var total = 0
                        while (total < limited.size) {
                            val r = stream.read(limited, total, limited.size - total)
                            if (r <= 0) break
                            total += r
                        }
                        if (total > maxImportBytes) null else String(limited, 0, total, StandardCharsets.UTF_8)
                    }
                }.getOrNull()
                if (content == null) {
                    Toast.makeText(this, "Could not read .md file (or file exceeds 4 MB)", Toast.LENGTH_SHORT).show()
                    return
                }
                val displayName = resolveDisplayName(uri) ?: MarkdownFileStore.defaultFileName(ownerTitle)
                pushUndoSnapshot(editorInput.text?.toString().orEmpty())
                suppressWatcher = true
                filenameInput.setText(MarkdownFileStore.sanitizeFileName(displayName, ownerTitle))
                editorInput.setText(content)
                suppressWatcher = false
                lastSnapshot = content
                applyEditorSyntaxSpans(editorInput.text)
                updateStats()
                saveDocument(showToast = true)
                renderPreview()
            }
            REQ_EXPORT_MD -> {
                val content = editorInput.text?.toString().orEmpty()
                val ok = runCatching {
                    contentResolver.openOutputStream(uri)?.use {
                        it.write(content.toByteArray(StandardCharsets.UTF_8))
                    }
                }.isSuccess
                Toast.makeText(
                    this,
                    if (ok) "Exported .md file" else "Failed to export .md file",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun resolveDisplayName(uri: Uri): String? {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }

    companion object {
        const val EXTRA_BUCKET_ID = "extra_bucket_id"
        const val EXTRA_TASK_ID = "extra_task_id"
        const val EXTRA_SUBTASK_ID = "extra_subtask_id"

        private const val REQ_OPEN_MD = 501
        private const val REQ_EXPORT_MD = 502

        private val REGEX_INLINE_CODE = Regex("""`[^`\n]+`""")
        private val REGEX_BOLD = Regex("""\*\*[^*\n]+\*\*""")
        private val REGEX_STRIKE = Regex("""~~[^~\n]+~~""")
        private val REGEX_LINK = Regex("""\[[^\]\n]+\]\([^)\n]+\)""")

        fun createIntent(
            context: Context,
            bucketId: String,
            taskId: String,
            subTaskId: String? = null
        ): Intent {
            return Intent(context, MarkdownEditorActivity::class.java).apply {
                putExtra(EXTRA_BUCKET_ID, bucketId)
                putExtra(EXTRA_TASK_ID, taskId)
                if (!subTaskId.isNullOrBlank()) {
                    putExtra(EXTRA_SUBTASK_ID, subTaskId)
                }
            }
        }
    }
}
