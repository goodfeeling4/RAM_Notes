package com.ramnotes.ram_notes.data

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.pow
import kotlin.math.roundToInt

fun formatMinutesLabel(minutes: Int): String {
    val mins = minutes.coerceAtLeast(1)
    return when {
        mins < 60 -> "${mins}m"
        mins % 60 == 0 -> "${mins / 60}h"
        else -> "${mins / 60}h ${mins % 60}m"
    }
}

data class RunwayTimerState(
    val durationMinutes: Int,
    val remainingSeconds: Int,
    val isRunning: Boolean,
    val endsAtMs: Long? = null,
    val hasStarted: Boolean = false
) {
    val totalSeconds: Int get() = durationMinutes * 60

    fun effectiveRemainingSeconds(nowMs: Long): Int {
        if (isRunning && endsAtMs != null) {
            val diffMs = endsAtMs - nowMs
            if (diffMs <= 0L) return 0
            return ((diffMs + 999L) / 1000L).toInt().coerceIn(0, totalSeconds)
        }
        return remainingSeconds.coerceIn(0, totalSeconds)
    }

    fun progress(nowMs: Long): Float {
        if (totalSeconds <= 0) return 0f
        return effectiveRemainingSeconds(nowMs).toFloat() / totalSeconds.toFloat()
    }

    fun isFinalFiveMinutes(nowMs: Long): Boolean {
        if (!hasStarted) return false
        val remaining = effectiveRemainingSeconds(nowMs)
        return remaining in 1..FINAL_EXIT_CUE_SECONDS
    }

    fun isCompleted(nowMs: Long): Boolean {
        return hasStarted && effectiveRemainingSeconds(nowMs) == 0
    }

    fun formattedRemaining(nowMs: Long): String {
        val sec = effectiveRemainingSeconds(nowMs)
        val hours = sec / 3600
        val minutes = (sec % 3600) / 60
        val seconds = sec % 60
        return if (hours > 0) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%02d:%02d".format(minutes, seconds)
        }
    }

    fun start(nowMs: Long): RunwayTimerState {
        var currentRemaining = effectiveRemainingSeconds(nowMs)
        if (currentRemaining <= 0) {
            currentRemaining = totalSeconds
        }
        return RunwayTimerState(
            durationMinutes = durationMinutes,
            remainingSeconds = currentRemaining,
            isRunning = true,
            endsAtMs = nowMs + currentRemaining * 1000L,
            hasStarted = true
        )
    }

    fun pause(nowMs: Long): RunwayTimerState {
        val currentRemaining = effectiveRemainingSeconds(nowMs)
        return RunwayTimerState(
            durationMinutes = durationMinutes,
            remainingSeconds = currentRemaining,
            isRunning = false,
            endsAtMs = null,
            hasStarted = hasStarted
        )
    }

    fun reset(newDurationMinutes: Int? = null): RunwayTimerState {
        val minutes = (newDurationMinutes ?: durationMinutes).coerceAtLeast(1)
        return RunwayTimerState(
            durationMinutes = minutes,
            remainingSeconds = minutes * 60,
            isRunning = false,
            endsAtMs = null,
            hasStarted = false
        )
    }

    fun toJson(): JSONObject = JSONObject()
        .put("durationMinutes", durationMinutes)
        .put("remainingSeconds", remainingSeconds)
        .put("isRunning", isRunning)
        .put("endsAtMs", endsAtMs ?: JSONObject.NULL)
        .put("hasStarted", hasStarted)

    companion object {
        val PRESETS_MINUTES = listOf(15, 25, 45, 60)
        const val FINAL_EXIT_CUE_SECONDS = 300

        fun initial(durationMinutes: Int = 25): RunwayTimerState = RunwayTimerState(
            durationMinutes = durationMinutes,
            remainingSeconds = durationMinutes * 60,
            isRunning = false,
            endsAtMs = null,
            hasStarted = false
        )

        fun fromJson(json: JSONObject): RunwayTimerState {
            val duration = json.optInt("durationMinutes", 25).let { if (it > 0) it else 25 }
            val endsAtVal = if (json.isNull("endsAtMs")) null else json.optLong("endsAtMs")
            return RunwayTimerState(
                durationMinutes = duration,
                remainingSeconds = json.optInt("remainingSeconds", duration * 60),
                isRunning = json.optBoolean("isRunning", false),
                endsAtMs = endsAtVal,
                hasStarted = json.optBoolean("hasStarted", false)
            )
        }
    }
}

/**
 * A checkable subtask belonging to a parent TaskNote.
 * Has no independent deadline (inherits deadline urgency from its main task)
 * and sorts unchecked-first, then by takeTimeMinutes ascending.
 */
data class SubTask(
    val id: String,
    val title: String,
    val takeTimeMinutes: Int = DEFAULT_TAKE_TIME_MINUTES,
    val done: Boolean = false,
    val createdAtMs: Long = 0L
) {
    fun formattedTakeTime(): String = formatMinutesLabel(takeTimeMinutes)

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("takeTimeMinutes", takeTimeMinutes)
        .put("done", done)
        .put("createdAtMs", createdAtMs)

    companion object {
        const val DEFAULT_TAKE_TIME_MINUTES = 10

        fun fromJson(json: JSONObject): SubTask = SubTask(
            id = json.optString("id", ""),
            title = json.optString("title", ""),
            takeTimeMinutes = json.optInt("takeTimeMinutes", DEFAULT_TAKE_TIME_MINUTES).coerceAtLeast(1),
            done = json.optBoolean("done", false),
            createdAtMs = json.optLong("createdAtMs", 0L)
        )
    }
}

data class TaskNote(
    val id: String,
    val title: String,
    val description: String = "",
    val takeTimeMinutes: Int = DEFAULT_TAKE_TIME_MINUTES,
    val deadlineAtMs: Long,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val isSubNotesVisible: Boolean = false,
    val subtasks: List<SubTask> = emptyList()
) {
    val hasSubNotes: Boolean
        get() = description.trim().isNotEmpty() || subtasks.isNotEmpty()

    val totalSubTasksMinutes: Int
        get() = subtasks.sumOf { it.takeTimeMinutes }

    /**
     * Subtasks sorted with unchecked items first (ordered by time required ascending)
     * and checked items moved to the bottom (also ordered by time required ascending).
     */
    val orderedSubTasks: List<SubTask>
        get() = subtasks.sortedWith(
            compareBy<SubTask>(
                { it.done },
                { it.takeTimeMinutes },
                { it.createdAtMs },
                { it.title.lowercase() }
            )
        )

    fun formattedTakeTime(): String = formatMinutesLabel(takeTimeMinutes)

    fun formattedDeadline(nowMs: Long): String {
        val formatted = SimpleDateFormat("MMM d, h:mm a", Locale.getDefault()).format(Date(deadlineAtMs))
        return if (deadlineAtMs <= nowMs) {
            "Overdue · $formatted"
        } else {
            "Due $formatted"
        }
    }

    /**
     * Returns 0.0 (far from deadline -> clear background) to 1.0 (at/past deadline -> full blue).
     */
    fun deadlineUrgency(nowMs: Long): Float {
        val remainingMs = deadlineAtMs - nowMs
        if (remainingMs <= 0L) return 1.0f
        val ratio = (remainingMs.toDouble() / DEADLINE_HORIZON_MS.toDouble()).coerceIn(0.0, 1.0)
        return (1.0 - ratio.pow(0.45)).toFloat().coerceIn(0.0f, 1.0f)
    }

    /**
     * Discrete 0..10 bucket for widget RemoteViews rounded-rectangle blue backgrounds.
     */
    fun deadlineColorLevel(nowMs: Long): Int {
        return (deadlineUrgency(nowMs) * 10f).roundToInt().coerceIn(0, 10)
    }

    /**
     * Smooth ARGB blue background color from clear (alpha=0) to full blue (alpha=255).
     */
    fun deadlineFillColorArgb(nowMs: Long): Int {
        val alpha = (deadlineUrgency(nowMs) * 255f).roundToInt().coerceIn(0, 255)
        return (alpha shl 24) or (BLUE_R shl 16) or (BLUE_G shl 8) or BLUE_B
    }

    fun deadlineStrokeColorArgb(nowMs: Long): Int {
        val urgency = deadlineUrgency(nowMs)
        val alpha = (77 + urgency * 178f).roundToInt().coerceIn(77, 255)
        return (alpha shl 24) or (BLUE_R shl 16) or (BLUE_G shl 8) or BLUE_B
    }

    fun usesLightTextOnCard(nowMs: Long): Boolean {
        return deadlineColorLevel(nowMs) >= 5
    }

    fun toJson(): JSONObject {
        val subtasksArr = JSONArray()
        subtasks.forEach { subtasksArr.put(it.toJson()) }
        return JSONObject()
            .put("id", id)
            .put("title", title)
            .put("description", description)
            .put("takeTimeMinutes", takeTimeMinutes)
            .put("deadlineAtMs", deadlineAtMs)
            .put("createdAtMs", createdAtMs)
            .put("updatedAtMs", updatedAtMs)
            .put("isSubNotesVisible", isSubNotesVisible)
            .put("subtasks", subtasksArr)
    }

    companion object {
        const val DEFAULT_TAKE_TIME_MINUTES = 25
        const val DEADLINE_HORIZON_MS = 7L * 24L * 60L * 60L * 1000L // 7 days

        const val BLUE_R = 37
        const val BLUE_G = 99
        const val BLUE_B = 235

        fun fromJson(json: JSONObject): TaskNote {
            val rawSubtasks = json.optJSONArray("subtasks")
            val parsedSubtasks = mutableListOf<SubTask>()
            if (rawSubtasks != null) {
                for (i in 0 until rawSubtasks.length()) {
                    val obj = rawSubtasks.optJSONObject(i) ?: continue
                    val sub = SubTask.fromJson(obj)
                    if (sub.id.isNotBlank() && sub.title.isNotBlank()) {
                        parsedSubtasks.add(sub)
                    }
                }
            }
            return TaskNote(
                id = json.optString("id", ""),
                title = json.optString("title", ""),
                description = json.optString("description", ""),
                takeTimeMinutes = json.optInt("takeTimeMinutes", DEFAULT_TAKE_TIME_MINUTES).coerceAtLeast(1),
                deadlineAtMs = json.optLong("deadlineAtMs", 0L),
                createdAtMs = json.optLong("createdAtMs", 0L),
                updatedAtMs = json.optLong("updatedAtMs", 0L),
                isSubNotesVisible = json.optBoolean("isSubNotesVisible", false),
                subtasks = parsedSubtasks
            )
        }
    }
}

data class TaskBucket(
    val id: String,
    val name: String,
    val tasks: List<TaskNote> = emptyList(),
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L
) {
    /**
     * Ordered bucket of tasks sorted by assigned task take-time ascending, then deadline, then creation.
     */
    val orderedTasks: List<TaskNote>
        get() = tasks.sortedWith(
            compareBy<TaskNote>(
                { it.takeTimeMinutes },
                { it.deadlineAtMs },
                { it.createdAtMs }
            )
        )

    fun toJson(): JSONObject {
        val arr = JSONArray()
        tasks.forEach { arr.put(it.toJson()) }
        return JSONObject()
            .put("id", id)
            .put("name", name)
            .put("tasks", arr)
            .put("createdAtMs", createdAtMs)
            .put("updatedAtMs", updatedAtMs)
    }

    companion object {
        const val DEFAULT_BUCKET_ID = "bucket_default"
        const val DEFAULT_BUCKET_NAME = "Task Bucket"

        fun default(tasks: List<TaskNote> = emptyList()): TaskBucket = TaskBucket(
            id = DEFAULT_BUCKET_ID,
            name = DEFAULT_BUCKET_NAME,
            tasks = tasks,
            createdAtMs = 0L,
            updatedAtMs = 0L
        )

        fun fromJson(json: JSONObject): TaskBucket {
            val rawTasks = json.optJSONArray("tasks")
            val parsedTasks = mutableListOf<TaskNote>()
            if (rawTasks != null) {
                for (i in 0 until rawTasks.length()) {
                    val obj = rawTasks.optJSONObject(i) ?: continue
                    val note = TaskNote.fromJson(obj)
                    if (note.id.isNotBlank() && note.title.isNotBlank()) {
                        parsedTasks.add(note)
                    }
                }
            }
            val cleanId = json.optString("id", "").ifBlank { DEFAULT_BUCKET_ID }
            val cleanName = json.optString("name", "").trim().ifBlank { DEFAULT_BUCKET_NAME }
            return TaskBucket(
                id = cleanId,
                name = cleanName,
                tasks = parsedTasks,
                createdAtMs = json.optLong("createdAtMs", 0L),
                updatedAtMs = json.optLong("updatedAtMs", 0L)
            )
        }
    }
}

data class DeletedTaskEntry(
    val task: TaskNote,
    val bucketId: String,
    val bucketName: String,
    val deletedAtMs: Long
) {
    fun isExpired(nowMs: Long): Boolean = (nowMs - deletedAtMs) >= RETENTION_MS

    fun daysRemaining(nowMs: Long): Int {
        val remainingMs = (deletedAtMs + RETENTION_MS) - nowMs
        if (remainingMs <= 0L) return 0
        return ((remainingMs + DAY_MS - 1L) / DAY_MS).toInt().coerceIn(1, RETENTION_DAYS)
    }

    fun formattedDeletedMeta(nowMs: Long): String {
        val formatted = SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(deletedAtMs))
        val daysLeft = daysRemaining(nowMs)
        return "Deleted $formatted · ${daysLeft}d left"
    }

    fun toJson(): JSONObject = JSONObject()
        .put("task", task.toJson())
        .put("bucketId", bucketId)
        .put("bucketName", bucketName)
        .put("deletedAtMs", deletedAtMs)

    companion object {
        const val RETENTION_DAYS = 30
        const val DAY_MS = 24L * 60L * 60L * 1000L
        const val RETENTION_MS = RETENTION_DAYS * DAY_MS

        fun fromJson(json: JSONObject): DeletedTaskEntry? {
            val taskObj = json.optJSONObject("task") ?: return null
            val task = TaskNote.fromJson(taskObj)
            if (task.id.isBlank() || task.title.isBlank()) return null
            val bucketId = json.optString("bucketId", "").ifBlank { TaskBucket.DEFAULT_BUCKET_ID }
            val bucketName = json.optString("bucketName", "").trim().ifBlank { TaskBucket.DEFAULT_BUCKET_NAME }
            val deletedAtMs = json.optLong("deletedAtMs", 0L)
            if (deletedAtMs <= 0L) return null
            return DeletedTaskEntry(
                task = task,
                bucketId = bucketId,
                bucketName = bucketName,
                deletedAtMs = deletedAtMs
            )
        }
    }
}

data class DeletedBucketGroup(
    val bucketId: String,
    val bucketName: String,
    val entries: List<DeletedTaskEntry>
)

data class DeletedBucketTombstone(
    val id: String,
    val deletedAtMs: Long
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("deletedAtMs", deletedAtMs)

    companion object {
        fun fromJson(json: JSONObject): DeletedBucketTombstone? {
            val id = json.optString("id", "")
            val deletedAtMs = json.optLong("deletedAtMs", 0L)
            if (id.isBlank() || deletedAtMs <= 0L) return null
            return DeletedBucketTombstone(id = id, deletedAtMs = deletedAtMs)
        }
    }
}

data class PurgedTaskTombstone(
    val taskId: String,
    val purgedAtMs: Long
) {
    fun toJson(): JSONObject = JSONObject()
        .put("taskId", taskId)
        .put("purgedAtMs", purgedAtMs)

    companion object {
        fun fromJson(json: JSONObject): PurgedTaskTombstone? {
            val taskId = json.optString("taskId", "")
            val purgedAtMs = json.optLong("purgedAtMs", 0L)
            if (taskId.isBlank() || purgedAtMs <= 0L) return null
            return PurgedTaskTombstone(taskId = taskId, purgedAtMs = purgedAtMs)
        }
    }
}

data class HotState(
    val version: Int = CURRENT_VERSION,
    val buckets: List<TaskBucket> = listOf(TaskBucket.default()),
    val widgetBucketMap: Map<Int, String> = emptyMap(),
    val timer: RunwayTimerState = RunwayTimerState.initial(),
    val deletedHistory: List<DeletedTaskEntry> = emptyList(),
    val deletedBuckets: List<DeletedBucketTombstone> = emptyList(),
    val purgedTasks: List<PurgedTaskTombstone> = emptyList()
) {
    /**
     * Convenience accessor for the default/first bucket's tasks.
     */
    val tasks: List<TaskNote>
        get() = buckets.firstOrNull()?.tasks.orEmpty()

    /**
     * Convenience accessor for the default/first bucket's ordered tasks.
     */
    val orderedTasks: List<TaskNote>
        get() = buckets.firstOrNull()?.orderedTasks.orEmpty()

    fun bucketById(bucketId: String?): TaskBucket? {
        if (bucketId.isNullOrBlank()) return null
        return buckets.firstOrNull { it.id == bucketId }
    }

    fun bucketOrDefault(bucketId: String?): TaskBucket {
        return bucketById(bucketId) ?: buckets.firstOrNull() ?: TaskBucket.default()
    }

    fun bucketForWidget(appWidgetId: Int): TaskBucket {
        val mappedBucketId = widgetBucketMap[appWidgetId]
        return bucketOrDefault(mappedBucketId)
    }

    fun findBucketContainingTask(taskId: String): TaskBucket? {
        return buckets.firstOrNull { bucket -> bucket.tasks.any { it.id == taskId } }
    }

    /**
     * Last-write-wins merge for direct hotspot / LAN sync between Android and Linux.
     */
    fun mergeWith(remote: HotState, nowMs: Long): HotState {
        val delBucketsMap = mutableMapOf<String, Long>()
        for (src in listOf(this, remote)) {
            for (db in src.deletedBuckets) {
                if (nowMs - db.deletedAtMs >= DeletedTaskEntry.RETENTION_MS) continue
                val prev = delBucketsMap[db.id]
                if (prev == null || db.deletedAtMs > prev) {
                    delBucketsMap[db.id] = db.deletedAtMs
                }
            }
        }

        val purgedMap = mutableMapOf<String, Long>()
        for (src in listOf(this, remote)) {
            for (pt in src.purgedTasks) {
                if (nowMs - pt.purgedAtMs >= DeletedTaskEntry.RETENTION_MS) continue
                val prev = purgedMap[pt.taskId]
                if (prev == null || pt.purgedAtMs > prev) {
                    purgedMap[pt.taskId] = pt.purgedAtMs
                }
            }
        }

        val bucketMeta = linkedMapOf<String, Triple<String, Long, Long>>()
        fun registerBucket(b: TaskBucket) {
            val effUpdated = maxOf(b.updatedAtMs, b.createdAtMs)
            val delAt = delBucketsMap[b.id]
            if (delAt != null && delAt >= effUpdated) return
            val existing = bucketMeta[b.id]
            if (existing == null) {
                bucketMeta[b.id] = Triple(b.name, b.createdAtMs, effUpdated)
            } else if (effUpdated > existing.third) {
                bucketMeta[b.id] = Triple(b.name, existing.second, effUpdated)
            }
        }
        for (b in buckets) registerBucket(b)
        for (b in remote.buckets) registerBucket(b)

        data class ActiveWinner(val bucketId: String, val bucketName: String, val task: TaskNote, val ts: Long)
        data class DeletedWinner(val entry: DeletedTaskEntry, val ts: Long)

        val activeWinners = mutableMapOf<String, ActiveWinner>()
        val deletedWinners = mutableMapOf<String, DeletedWinner>()

        fun considerSource(src: HotState) {
            for (b in src.buckets) {
                val delAt = delBucketsMap[b.id]
                if (delAt != null && delAt >= maxOf(b.updatedAtMs, b.createdAtMs)) continue
                for (t in b.tasks) {
                    val ts = maxOf(t.updatedAtMs, t.createdAtMs)
                    val purgedAt = purgedMap[t.id]
                    if (purgedAt != null && purgedAt >= ts) continue
                    val prevActive = activeWinners[t.id]
                    val prevDeleted = deletedWinners[t.id]
                    val winsOverActive = prevActive == null || ts > prevActive.ts
                    val winsOverDeleted = prevDeleted == null || ts >= prevDeleted.ts
                    if (winsOverActive && winsOverDeleted) {
                        activeWinners[t.id] = ActiveWinner(b.id, b.name, t, ts)
                        deletedWinners.remove(t.id)
                    }
                }
            }
            for (d in src.deletedHistory) {
                if (d.isExpired(nowMs)) continue
                val ts = d.deletedAtMs
                val purgedAt = purgedMap[d.task.id]
                if (purgedAt != null && purgedAt >= ts) continue
                val prevActive = activeWinners[d.task.id]
                val prevDeleted = deletedWinners[d.task.id]
                val winsOverActive = prevActive == null || ts > prevActive.ts
                val winsOverDeleted = prevDeleted == null || ts > prevDeleted.ts
                if (winsOverActive && winsOverDeleted) {
                    deletedWinners[d.task.id] = DeletedWinner(d, ts)
                    activeWinners.remove(d.task.id)
                }
            }
        }

        considerSource(this)
        considerSource(remote)

        val mergedBuckets = bucketMeta.entries.map { (id, meta) ->
            TaskBucket(
                id = id,
                name = meta.first,
                tasks = emptyList(),
                createdAtMs = meta.second,
                updatedAtMs = meta.third
            )
        }.toMutableList()

        for (winner in activeWinners.values) {
            val idx = mergedBuckets.indexOfFirst { it.id == winner.bucketId }
            if (idx >= 0) {
                val b = mergedBuckets[idx]
                mergedBuckets[idx] = b.copy(tasks = b.tasks + winner.task)
            } else {
                mergedBuckets.add(
                    TaskBucket(
                        id = winner.bucketId,
                        name = winner.bucketName,
                        tasks = listOf(winner.task),
                        createdAtMs = nowMs,
                        updatedAtMs = nowMs
                    )
                )
            }
        }

        val mergedHistory = deletedWinners.values
            .map { it.entry }
            .sortedByDescending { it.deletedAtMs }

        val mergedDelBuckets = delBucketsMap.entries
            .map { DeletedBucketTombstone(it.key, it.value) }
            .sortedBy { it.id }

        val mergedPurged = purgedMap.entries
            .map { PurgedTaskTombstone(it.key, it.value) }
            .sortedBy { it.taskId }

        val mergedTimer = when {
            timer.isRunning && !remote.timer.isRunning -> timer
            remote.timer.isRunning && !timer.isRunning -> remote.timer
            else -> timer
        }

        return HotState(
            version = maxOf(version, remote.version, CURRENT_VERSION),
            buckets = if (mergedBuckets.isEmpty()) listOf(TaskBucket.default()) else mergedBuckets,
            widgetBucketMap = widgetBucketMap,
            timer = mergedTimer,
            deletedHistory = mergedHistory,
            deletedBuckets = mergedDelBuckets,
            purgedTasks = mergedPurged
        )
    }

    fun activeDeletedHistory(nowMs: Long): List<DeletedTaskEntry> {
        return deletedHistory.filterNot { it.isExpired(nowMs) }
    }

    fun deletedBucketGroups(nowMs: Long): List<DeletedBucketGroup> {
        val active = activeDeletedHistory(nowMs)
        if (active.isEmpty()) return emptyList()

        val grouped = linkedMapOf<String, MutableList<DeletedTaskEntry>>()
        for (entry in active) {
            grouped.getOrPut(entry.bucketId) { mutableListOf() }.add(entry)
        }

        val orderedBucketIds = mutableListOf<String>()
        for (bucket in buckets) {
            if (grouped.containsKey(bucket.id)) {
                orderedBucketIds.add(bucket.id)
            }
        }
        val remainingIds = grouped.keys
            .filterNot { it in orderedBucketIds }
            .sortedByDescending { id -> grouped[id]?.maxOfOrNull { it.deletedAtMs } ?: 0L }
        orderedBucketIds.addAll(remainingIds)

        return orderedBucketIds.map { id ->
            val entries = grouped[id].orEmpty().sortedByDescending { it.deletedAtMs }
            val resolvedName = bucketById(id)?.name ?: entries.first().bucketName
            DeletedBucketGroup(
                bucketId = id,
                bucketName = resolvedName,
                entries = entries
            )
        }
    }

    fun toJson(): JSONObject {
        val bucketsArr = JSONArray()
        buckets.forEach { bucketsArr.put(it.toJson()) }
        val bindingsObj = JSONObject()
        for ((widgetId, bucketId) in widgetBucketMap) {
            bindingsObj.put(widgetId.toString(), bucketId)
        }
        val historyArr = JSONArray()
        deletedHistory.forEach { historyArr.put(it.toJson()) }
        val delBucketsArr = JSONArray()
        deletedBuckets.forEach { delBucketsArr.put(it.toJson()) }
        val purgedArr = JSONArray()
        purgedTasks.forEach { purgedArr.put(it.toJson()) }
        return JSONObject()
            .put("version", version)
            .put("buckets", bucketsArr)
            .put("widgetBindings", bindingsObj)
            .put("timer", timer.toJson())
            .put("deletedHistory", historyArr)
            .put("deletedBuckets", delBucketsArr)
            .put("purgedTasks", purgedArr)
    }

    companion object {
        const val CURRENT_VERSION = 4

        fun initial(): HotState = HotState(
            version = CURRENT_VERSION,
            buckets = listOf(TaskBucket.default()),
            widgetBucketMap = emptyMap(),
            timer = RunwayTimerState.initial()
        )

        fun fromJson(json: JSONObject): HotState {
            val parsedBuckets = mutableListOf<TaskBucket>()
            val rawBuckets = json.optJSONArray("buckets")
            if (rawBuckets != null) {
                for (i in 0 until rawBuckets.length()) {
                    val obj = rawBuckets.optJSONObject(i) ?: continue
                    parsedBuckets.add(TaskBucket.fromJson(obj))
                }
            } else {
                // Migrate v3 single-bucket top-level "tasks" array into default bucket
                val rawTasks = json.optJSONArray("tasks")
                val parsedTasks = mutableListOf<TaskNote>()
                if (rawTasks != null) {
                    for (i in 0 until rawTasks.length()) {
                        val obj = rawTasks.optJSONObject(i) ?: continue
                        val note = TaskNote.fromJson(obj)
                        if (note.id.isNotBlank() && note.title.isNotBlank()) {
                            parsedTasks.add(note)
                        }
                    }
                }
                parsedBuckets.add(TaskBucket.default(parsedTasks))
            }

            if (parsedBuckets.isEmpty()) {
                parsedBuckets.add(TaskBucket.default())
            }

            val parsedBindings = mutableMapOf<Int, String>()
            val bindingsObj = json.optJSONObject("widgetBindings")
            if (bindingsObj != null) {
                val keys = bindingsObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val widgetId = key.toIntOrNull() ?: continue
                    val bucketId = bindingsObj.optString(key, "")
                    if (bucketId.isNotBlank()) {
                        parsedBindings[widgetId] = bucketId
                    }
                }
            }

            val parsedHistory = mutableListOf<DeletedTaskEntry>()
            val rawHistory = json.optJSONArray("deletedHistory")
            if (rawHistory != null) {
                for (i in 0 until rawHistory.length()) {
                    val obj = rawHistory.optJSONObject(i) ?: continue
                    val entry = DeletedTaskEntry.fromJson(obj)
                    if (entry != null) {
                        parsedHistory.add(entry)
                    }
                }
            }

            val parsedDelBuckets = mutableListOf<DeletedBucketTombstone>()
            val rawDelBuckets = json.optJSONArray("deletedBuckets")
            if (rawDelBuckets != null) {
                for (i in 0 until rawDelBuckets.length()) {
                    val obj = rawDelBuckets.optJSONObject(i) ?: continue
                    DeletedBucketTombstone.fromJson(obj)?.let { parsedDelBuckets.add(it) }
                }
            }

            val parsedPurged = mutableListOf<PurgedTaskTombstone>()
            val rawPurged = json.optJSONArray("purgedTasks")
            if (rawPurged != null) {
                for (i in 0 until rawPurged.length()) {
                    val obj = rawPurged.optJSONObject(i) ?: continue
                    PurgedTaskTombstone.fromJson(obj)?.let { parsedPurged.add(it) }
                }
            }

            val timerObj = json.optJSONObject("timer")
                ?: json.optJSONObject("nowCard")?.optJSONObject("timer")
            return HotState(
                version = CURRENT_VERSION,
                buckets = parsedBuckets,
                widgetBucketMap = parsedBindings,
                timer = if (timerObj != null) RunwayTimerState.fromJson(timerObj) else RunwayTimerState.initial(),
                deletedHistory = parsedHistory,
                deletedBuckets = parsedDelBuckets,
                purgedTasks = parsedPurged
            )
        }
    }
}
