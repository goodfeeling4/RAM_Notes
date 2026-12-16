package com.ramnotes.ram_notes.data

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.pow
import kotlin.math.roundToInt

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

data class TaskNote(
    val id: String,
    val title: String,
    val description: String = "",
    val takeTimeMinutes: Int = DEFAULT_TAKE_TIME_MINUTES,
    val deadlineAtMs: Long,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val isSubNotesVisible: Boolean = false
) {
    val hasSubNotes: Boolean
        get() = description.trim().isNotEmpty()

    fun formattedTakeTime(): String {
        val mins = takeTimeMinutes.coerceAtLeast(1)
        return when {
            mins < 60 -> "${mins}m"
            mins % 60 == 0 -> "${mins / 60}h"
            else -> "${mins / 60}h ${mins % 60}m"
        }
    }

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

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("description", description)
        .put("takeTimeMinutes", takeTimeMinutes)
        .put("deadlineAtMs", deadlineAtMs)
        .put("createdAtMs", createdAtMs)
        .put("updatedAtMs", updatedAtMs)
        .put("isSubNotesVisible", isSubNotesVisible)

    companion object {
        const val DEFAULT_TAKE_TIME_MINUTES = 25
        const val DEADLINE_HORIZON_MS = 7L * 24L * 60L * 60L * 1000L // 7 days

        const val BLUE_R = 37
        const val BLUE_G = 99
        const val BLUE_B = 235

        fun fromJson(json: JSONObject): TaskNote = TaskNote(
            id = json.optString("id", ""),
            title = json.optString("title", ""),
            description = json.optString("description", ""),
            takeTimeMinutes = json.optInt("takeTimeMinutes", DEFAULT_TAKE_TIME_MINUTES).coerceAtLeast(1),
            deadlineAtMs = json.optLong("deadlineAtMs", 0L),
            createdAtMs = json.optLong("createdAtMs", 0L),
            updatedAtMs = json.optLong("updatedAtMs", 0L),
            isSubNotesVisible = json.optBoolean("isSubNotesVisible", false)
        )
    }
}

data class HotState(
    val version: Int = CURRENT_VERSION,
    val tasks: List<TaskNote> = emptyList(),
    val timer: RunwayTimerState = RunwayTimerState.initial()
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
            .put("version", version)
            .put("tasks", arr)
            .put("timer", timer.toJson())
    }

    companion object {
        const val CURRENT_VERSION = 3

        fun initial(): HotState = HotState(
            version = CURRENT_VERSION,
            tasks = emptyList(),
            timer = RunwayTimerState.initial()
        )

        fun fromJson(json: JSONObject): HotState {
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
            val timerObj = json.optJSONObject("timer")
                ?: json.optJSONObject("nowCard")?.optJSONObject("timer")
            return HotState(
                version = CURRENT_VERSION,
                tasks = parsedTasks,
                timer = if (timerObj != null) RunwayTimerState.fromJson(timerObj) else RunwayTimerState.initial()
            )
        }
    }
}
