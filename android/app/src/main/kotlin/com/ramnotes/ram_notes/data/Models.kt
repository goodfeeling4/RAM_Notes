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

private fun pickFieldTs(explicit: Long, fallbackA: Long, fallbackB: Long): Long =
    if (explicit > 0L) explicit else maxOf(fallbackA, fallbackB)

private fun minNonZero(a: Long, b: Long): Long = when {
    a > 0L && b > 0L -> minOf(a, b)
    a > 0L -> a
    b > 0L -> b
    else -> 0L
}

data class RunwayTimerState(
    val durationMinutes: Int,
    val remainingSeconds: Int,
    val isRunning: Boolean,
    val endsAtMs: Long? = null,
    val hasStarted: Boolean = false,
    val updatedAtMs: Long = 0L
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
            hasStarted = true,
            updatedAtMs = nowMs
        )
    }

    fun pause(nowMs: Long): RunwayTimerState {
        val currentRemaining = effectiveRemainingSeconds(nowMs)
        return RunwayTimerState(
            durationMinutes = durationMinutes,
            remainingSeconds = currentRemaining,
            isRunning = false,
            endsAtMs = null,
            hasStarted = hasStarted,
            updatedAtMs = nowMs
        )
    }

    fun reset(newDurationMinutes: Int? = null, nowMs: Long = 0L): RunwayTimerState {
        val minutes = (newDurationMinutes ?: durationMinutes).coerceAtLeast(1)
        return RunwayTimerState(
            durationMinutes = minutes,
            remainingSeconds = minutes * 60,
            isRunning = false,
            endsAtMs = null,
            hasStarted = false,
            updatedAtMs = nowMs
        )
    }

    fun extendByMinutes(extraMinutes: Int, nowMs: Long): RunwayTimerState {
        val addMins = extraMinutes.coerceAtLeast(1)
        val addSecs = addMins * 60
        val currentRemaining = effectiveRemainingSeconds(nowMs)
        val nextRemaining = currentRemaining + addSecs
        val nextDuration = maxOf(durationMinutes + addMins, (nextRemaining + 59) / 60)
        return if (isRunning) {
            RunwayTimerState(
                durationMinutes = nextDuration,
                remainingSeconds = nextRemaining,
                isRunning = true,
                endsAtMs = nowMs + nextRemaining * 1000L,
                hasStarted = true,
                updatedAtMs = nowMs
            )
        } else {
            RunwayTimerState(
                durationMinutes = nextDuration,
                remainingSeconds = nextRemaining,
                isRunning = false,
                endsAtMs = null,
                hasStarted = hasStarted,
                updatedAtMs = nowMs
            )
        }
    }

    fun mergeWith(other: RunwayTimerState): RunwayTimerState {
        val pickSelf = when {
            updatedAtMs > other.updatedAtMs -> true
            updatedAtMs < other.updatedAtMs -> false
            else -> {
                val cmp = compareValuesBy(
                    this,
                    other,
                    { it.isRunning },
                    { it.hasStarted },
                    { it.endsAtMs ?: 0L },
                    { it.durationMinutes },
                    { it.remainingSeconds }
                )
                cmp >= 0
            }
        }
        return if (pickSelf) this else other
    }

    fun toJson(): JSONObject = JSONObject()
        .put("durationMinutes", durationMinutes)
        .put("remainingSeconds", remainingSeconds)
        .put("isRunning", isRunning)
        .put("endsAtMs", endsAtMs ?: JSONObject.NULL)
        .put("hasStarted", hasStarted)
        .put("updatedAtMs", updatedAtMs)

    companion object {
        val PRESETS_MINUTES = listOf(15, 25, 45, 60)
        const val FINAL_EXIT_CUE_SECONDS = 300

        fun initial(durationMinutes: Int = 25): RunwayTimerState = RunwayTimerState(
            durationMinutes = durationMinutes,
            remainingSeconds = durationMinutes * 60,
            isRunning = false,
            endsAtMs = null,
            hasStarted = false,
            updatedAtMs = 0L
        )

        fun fromJson(json: JSONObject): RunwayTimerState {
            val duration = json.optInt("durationMinutes", 25).let { if (it > 0) it else 25 }
            val endsAtVal = if (json.isNull("endsAtMs")) null else json.optLong("endsAtMs")
            return RunwayTimerState(
                durationMinutes = duration,
                remainingSeconds = json.optInt("remainingSeconds", duration * 60),
                isRunning = json.optBoolean("isRunning", false),
                endsAtMs = endsAtVal,
                hasStarted = json.optBoolean("hasStarted", false),
                updatedAtMs = json.optLong("updatedAtMs", 0L)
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
    val takeTimeMinutes: Int = 0,
    val done: Boolean = false,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val titleUpdatedAtMs: Long = 0L,
    val takeTimeUpdatedAtMs: Long = 0L,
    val doneUpdatedAtMs: Long = 0L,
    val mdFileName: String = "",
    val mdContent: String = "",
    val mdUpdatedAtMs: Long = 0L
) {
    val hasTakeTime: Boolean
        get() = takeTimeMinutes > 0

    val hasMarkdown: Boolean
        get() = mdContent.trim().isNotEmpty() || mdFileName.trim().isNotEmpty()

    fun formattedTakeTime(): String = if (takeTimeMinutes <= 0) "" else formatMinutesLabel(takeTimeMinutes)

    fun effectiveTitleTs(): Long = pickFieldTs(titleUpdatedAtMs, updatedAtMs, createdAtMs)

    fun effectiveTakeTimeTs(): Long = pickFieldTs(takeTimeUpdatedAtMs, updatedAtMs, createdAtMs)

    fun effectiveDoneTs(): Long = pickFieldTs(doneUpdatedAtMs, updatedAtMs, createdAtMs)

    fun effectiveMdTs(): Long = mdUpdatedAtMs

    fun effectiveUpdatedAtMs(): Long = maxOf(
        updatedAtMs,
        createdAtMs,
        titleUpdatedAtMs,
        takeTimeUpdatedAtMs,
        doneUpdatedAtMs,
        mdUpdatedAtMs
    )

    fun mergeWith(other: SubTask): SubTask {
        val aTitleTs = effectiveTitleTs()
        val bTitleTs = other.effectiveTitleTs()
        val (mergedTitle, mergedTitleTs) = if (aTitleTs > bTitleTs || (aTitleTs == bTitleTs && title >= other.title)) {
            title to aTitleTs
        } else {
            other.title to bTitleTs
        }

        val aTimeTs = effectiveTakeTimeTs()
        val bTimeTs = other.effectiveTakeTimeTs()
        val (mergedTime, mergedTimeTs) = if (aTimeTs > bTimeTs || (aTimeTs == bTimeTs && takeTimeMinutes >= other.takeTimeMinutes)) {
            takeTimeMinutes.coerceAtLeast(0) to aTimeTs
        } else {
            other.takeTimeMinutes.coerceAtLeast(0) to bTimeTs
        }

        val aDoneTs = effectiveDoneTs()
        val bDoneTs = other.effectiveDoneTs()
        val (mergedDone, mergedDoneTs) = if (aDoneTs > bDoneTs || (aDoneTs == bDoneTs && (done || !other.done))) {
            done to aDoneTs
        } else {
            other.done to bDoneTs
        }

        val aMdTs = effectiveMdTs()
        val bMdTs = other.effectiveMdTs()
        val mdTieWin = mdContent > other.mdContent ||
            (mdContent == other.mdContent && mdFileName >= other.mdFileName)
        val (mergedMdName, mergedMdContent, mergedMdTs) = if (aMdTs > bMdTs || (aMdTs == bMdTs && mdTieWin)) {
            Triple(mdFileName, mdContent, aMdTs)
        } else {
            Triple(other.mdFileName, other.mdContent, bMdTs)
        }

        val mergedCreated = minNonZero(createdAtMs, other.createdAtMs)
        val mergedUpdated = maxOf(updatedAtMs, other.updatedAtMs, mergedTitleTs, mergedTimeTs, mergedDoneTs, mergedMdTs)
        return SubTask(
            id = id,
            title = mergedTitle,
            takeTimeMinutes = mergedTime,
            done = mergedDone,
            createdAtMs = mergedCreated,
            updatedAtMs = mergedUpdated,
            titleUpdatedAtMs = mergedTitleTs,
            takeTimeUpdatedAtMs = mergedTimeTs,
            doneUpdatedAtMs = mergedDoneTs,
            mdFileName = mergedMdName,
            mdContent = mergedMdContent,
            mdUpdatedAtMs = mergedMdTs
        )
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("takeTimeMinutes", takeTimeMinutes)
        .put("done", done)
        .put("createdAtMs", createdAtMs)
        .put("updatedAtMs", updatedAtMs)
        .put("titleUpdatedAtMs", titleUpdatedAtMs)
        .put("takeTimeUpdatedAtMs", takeTimeUpdatedAtMs)
        .put("doneUpdatedAtMs", doneUpdatedAtMs)
        .put("mdFileName", mdFileName)
        .put("mdContent", mdContent)
        .put("mdUpdatedAtMs", mdUpdatedAtMs)

    companion object {
        const val DEFAULT_TAKE_TIME_MINUTES = 10

        fun fromJson(json: JSONObject): SubTask = SubTask(
            id = json.optString("id", ""),
            title = json.optString("title", ""),
            takeTimeMinutes = json.optInt("takeTimeMinutes", 0).coerceAtLeast(0),
            done = json.optBoolean("done", false),
            createdAtMs = json.optLong("createdAtMs", 0L),
            updatedAtMs = json.optLong("updatedAtMs", 0L),
            titleUpdatedAtMs = json.optLong("titleUpdatedAtMs", 0L),
            takeTimeUpdatedAtMs = json.optLong("takeTimeUpdatedAtMs", 0L),
            doneUpdatedAtMs = json.optLong("doneUpdatedAtMs", 0L),
            mdFileName = json.optString("mdFileName", ""),
            mdContent = json.optString("mdContent", ""),
            mdUpdatedAtMs = json.optLong("mdUpdatedAtMs", 0L)
        )
    }
}

data class DeletedSubTaskTombstone(
    val id: String,
    val deletedAtMs: Long
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("deletedAtMs", deletedAtMs)

    companion object {
        fun fromJson(json: JSONObject): DeletedSubTaskTombstone? {
            val id = json.optString("id", "")
            val deletedAtMs = json.optLong("deletedAtMs", 0L)
            if (id.isBlank() || deletedAtMs <= 0L) return null
            return DeletedSubTaskTombstone(id = id, deletedAtMs = deletedAtMs)
        }
    }
}

data class TaskNote(
    val id: String,
    val title: String,
    val description: String = "",
    val takeTimeMinutes: Int = 0,
    val manualTakeTime: Boolean = false,
    val deadlineAtMs: Long = 0L,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val titleUpdatedAtMs: Long = 0L,
    val descriptionUpdatedAtMs: Long = 0L,
    val takeTimeUpdatedAtMs: Long = 0L,
    val deadlineUpdatedAtMs: Long = 0L,
    val bucketUpdatedAtMs: Long = 0L,
    val isImportant: Boolean = false,
    val importantUpdatedAtMs: Long = 0L,
    val isPinned: Boolean = false,
    val pinnedUpdatedAtMs: Long = 0L,
    val isSubNotesVisible: Boolean = false,
    val subNotesVisibleUpdatedAtMs: Long = 0L,
    val mdFileName: String = "",
    val mdContent: String = "",
    val mdUpdatedAtMs: Long = 0L,
    val subtasks: List<SubTask> = emptyList(),
    val deletedSubtasks: List<DeletedSubTaskTombstone> = emptyList()
) {
    val hasTakeTime: Boolean
        get() = takeTimeMinutes > 0

    val hasDeadline: Boolean
        get() = deadlineAtMs > 0L

    val hasMarkdown: Boolean
        get() = mdContent.trim().isNotEmpty() || mdFileName.trim().isNotEmpty()

    val hasSubNotes: Boolean
        get() = description.trim().isNotEmpty() || subtasks.isNotEmpty()

    val totalSubTasksMinutes: Int
        get() = subtasks.sumOf { it.takeTimeMinutes }

    /**
     * Subtasks sorted with unchecked items first (ordered by time required ascending, unset last)
     * and checked items moved to the bottom (also ordered by time required ascending, unset last).
     */
    val orderedSubTasks: List<SubTask>
        get() = subtasks.sortedWith(
            compareBy<SubTask>(
                { it.done },
                { if (it.takeTimeMinutes <= 0) Int.MAX_VALUE else it.takeTimeMinutes },
                { it.createdAtMs },
                { it.title.lowercase() }
            )
        )

    fun formattedTakeTime(): String = if (takeTimeMinutes <= 0) "" else formatMinutesLabel(takeTimeMinutes)

    fun isOverdue(nowMs: Long): Boolean = deadlineAtMs > 0L && deadlineAtMs <= nowMs

    fun formattedDeadline(nowMs: Long): String {
        if (deadlineAtMs <= 0L) return ""
        val formatted = DEADLINE_FMT.get()!!.format(Date(deadlineAtMs))
        return if (isOverdue(nowMs)) {
            formatted
        } else {
            "Due $formatted"
        }
    }

    /**
     * Returns 0.0 (no deadline or far from deadline -> clear background) to 1.0 (at/past deadline -> full white).
     */
    fun deadlineUrgency(nowMs: Long): Float {
        if (deadlineAtMs <= 0L) return 0.0f
        val remainingMs = deadlineAtMs - nowMs
        if (remainingMs <= 0L) return 1.0f
        val ratio = (remainingMs.toDouble() / DEADLINE_HORIZON_MS.toDouble()).coerceIn(0.0, 1.0)
        return (1.0 - ratio.pow(0.45)).toFloat().coerceIn(0.0f, 1.0f)
    }

    /**
     * Discrete 0..10 bucket for widget RemoteViews rounded-rectangle white urgency backgrounds.
     */
    fun deadlineColorLevel(nowMs: Long): Int {
        return (deadlineUrgency(nowMs) * 10f).roundToInt().coerceIn(0, 10)
    }

    /**
     * Smooth ARGB white background color from clear (alpha=0) to full white (alpha=255).
     */
    fun deadlineFillColorArgb(nowMs: Long): Int {
        val alpha = (deadlineUrgency(nowMs) * 255f).roundToInt().coerceIn(0, 255)
        return (alpha shl 24) or (URGENT_R shl 16) or (URGENT_G shl 8) or URGENT_B
    }

    fun deadlineStrokeColorArgb(nowMs: Long): Int {
        val urgency = deadlineUrgency(nowMs)
        val alpha = (77 + urgency * 178f).roundToInt().coerceIn(77, 255)
        return (alpha shl 24) or (URGENT_R shl 16) or (URGENT_G shl 8) or URGENT_B
    }

    fun usesDarkTextOnCard(nowMs: Long): Boolean {
        return deadlineColorLevel(nowMs) >= 5
    }

    fun effectiveTitleTs(): Long = pickFieldTs(titleUpdatedAtMs, updatedAtMs, createdAtMs)

    fun effectiveDescriptionTs(): Long = pickFieldTs(descriptionUpdatedAtMs, updatedAtMs, createdAtMs)

    fun effectiveTakeTimeTs(): Long = pickFieldTs(takeTimeUpdatedAtMs, updatedAtMs, createdAtMs)

    fun effectiveDeadlineTs(): Long = pickFieldTs(deadlineUpdatedAtMs, updatedAtMs, createdAtMs)

    fun effectiveBucketTs(): Long = pickFieldTs(bucketUpdatedAtMs, updatedAtMs, createdAtMs)

    fun effectiveImportantTs(): Long = pickFieldTs(importantUpdatedAtMs, updatedAtMs, createdAtMs)

    fun effectivePinnedTs(): Long = pickFieldTs(pinnedUpdatedAtMs, updatedAtMs, createdAtMs)

    fun effectiveMdTs(): Long = mdUpdatedAtMs

    fun effectiveSubNotesVisibleTs(): Long = subNotesVisibleUpdatedAtMs

    fun effectiveUpdatedAtMs(): Long {
        var maxTs = maxOf(
            updatedAtMs,
            createdAtMs,
            titleUpdatedAtMs,
            descriptionUpdatedAtMs,
            takeTimeUpdatedAtMs,
            deadlineUpdatedAtMs,
            bucketUpdatedAtMs,
            importantUpdatedAtMs,
            pinnedUpdatedAtMs,
            subNotesVisibleUpdatedAtMs,
            mdUpdatedAtMs
        )
        for (sub in subtasks) {
            maxTs = maxOf(maxTs, sub.effectiveUpdatedAtMs())
        }
        for (ds in deletedSubtasks) {
            maxTs = maxOf(maxTs, ds.deletedAtMs)
        }
        return maxTs
    }

    fun mergeFieldsWith(other: TaskNote, nowMs: Long): TaskNote {
        val aTitleTs = effectiveTitleTs()
        val bTitleTs = other.effectiveTitleTs()
        val (mergedTitle, mergedTitleTs) = if (aTitleTs > bTitleTs || (aTitleTs == bTitleTs && title >= other.title)) {
            title to aTitleTs
        } else {
            other.title to bTitleTs
        }

        val aDescTs = effectiveDescriptionTs()
        val bDescTs = other.effectiveDescriptionTs()
        val (mergedDesc, mergedDescTs) = if (aDescTs > bDescTs || (aDescTs == bDescTs && description >= other.description)) {
            description to aDescTs
        } else {
            other.description to bDescTs
        }

        val aTimeTs = effectiveTakeTimeTs()
        val bTimeTs = other.effectiveTakeTimeTs()
        val timeTieWin = takeTimeMinutes > other.takeTimeMinutes ||
            (takeTimeMinutes == other.takeTimeMinutes && (manualTakeTime || !other.manualTakeTime))
        val (mergedTime, mergedManual, mergedTimeTs) = if (aTimeTs > bTimeTs || (aTimeTs == bTimeTs && timeTieWin)) {
            Triple(takeTimeMinutes.coerceAtLeast(0), manualTakeTime, aTimeTs)
        } else {
            Triple(other.takeTimeMinutes.coerceAtLeast(0), other.manualTakeTime, bTimeTs)
        }

        val aDlTs = effectiveDeadlineTs()
        val bDlTs = other.effectiveDeadlineTs()
        val (mergedDeadline, mergedDlTs) = if (aDlTs > bDlTs || (aDlTs == bDlTs && deadlineAtMs >= other.deadlineAtMs)) {
            deadlineAtMs to aDlTs
        } else {
            other.deadlineAtMs to bDlTs
        }

        val mergedBucketTs = maxOf(effectiveBucketTs(), other.effectiveBucketTs())

        val aImpTs = effectiveImportantTs()
        val bImpTs = other.effectiveImportantTs()
        val (mergedImportant, mergedImpTs) = if (aImpTs > bImpTs || (aImpTs == bImpTs && (isImportant || !other.isImportant))) {
            isImportant to aImpTs
        } else {
            other.isImportant to bImpTs
        }

        val aPinTs = effectivePinnedTs()
        val bPinTs = other.effectivePinnedTs()
        val (mergedPinned, mergedPinTs) = if (aPinTs > bPinTs || (aPinTs == bPinTs && (isPinned || !other.isPinned))) {
            isPinned to aPinTs
        } else {
            other.isPinned to bPinTs
        }

        val aSubVisTs = effectiveSubNotesVisibleTs()
        val bSubVisTs = other.effectiveSubNotesVisibleTs()
        val (mergedSubVis, mergedSubVisTs) = if (aSubVisTs > bSubVisTs ||
            (aSubVisTs == bSubVisTs && (isSubNotesVisible || !other.isSubNotesVisible))
        ) {
            isSubNotesVisible to aSubVisTs
        } else {
            other.isSubNotesVisible to bSubVisTs
        }

        val aMdTs = effectiveMdTs()
        val bMdTs = other.effectiveMdTs()
        val mdTieWin = mdContent > other.mdContent ||
            (mdContent == other.mdContent && mdFileName >= other.mdFileName)
        val (mergedMdName, mergedMdContent, mergedMdTs) = if (aMdTs > bMdTs || (aMdTs == bMdTs && mdTieWin)) {
            Triple(mdFileName, mdContent, aMdTs)
        } else {
            Triple(other.mdFileName, other.mdContent, bMdTs)
        }

        val delSubsMap = mutableMapOf<String, Long>()
        for (src in listOf(this, other)) {
            for (ds in src.deletedSubtasks) {
                if (nowMs - ds.deletedAtMs >= DeletedTaskEntry.RETENTION_MS) continue
                val prev = delSubsMap[ds.id]
                if (prev == null || ds.deletedAtMs > prev) {
                    delSubsMap[ds.id] = ds.deletedAtMs
                }
            }
        }

        val mergedSubsMap = mutableMapOf<String, SubTask>()
        for (src in listOf(this, other)) {
            for (sub in src.subtasks) {
                val prev = mergedSubsMap[sub.id]
                mergedSubsMap[sub.id] = prev?.mergeWith(sub) ?: sub
            }
        }

        val mergedSubtasks = mutableListOf<SubTask>()
        for ((subId, sub) in mergedSubsMap) {
            val delAt = delSubsMap[subId]
            if (delAt != null && delAt > sub.effectiveUpdatedAtMs()) {
                continue
            }
            delSubsMap.remove(subId)
            mergedSubtasks.add(sub)
        }
        mergedSubtasks.sortWith(compareBy<SubTask>({ it.createdAtMs }, { it.id }))

        val mergedDelSubtasks = delSubsMap.entries
            .map { DeletedSubTaskTombstone(it.key, it.value) }
            .sortedBy { it.id }

        val mergedCreated = minNonZero(createdAtMs, other.createdAtMs)
        var mergedUpdated = maxOf(
            updatedAtMs,
            other.updatedAtMs,
            mergedTitleTs,
            mergedDescTs,
            mergedTimeTs,
            mergedDlTs,
            mergedBucketTs,
            mergedImpTs,
            mergedPinTs,
            mergedSubVisTs,
            mergedMdTs
        )
        for (sub in mergedSubtasks) {
            mergedUpdated = maxOf(mergedUpdated, sub.effectiveUpdatedAtMs())
        }
        for (ds in mergedDelSubtasks) {
            mergedUpdated = maxOf(mergedUpdated, ds.deletedAtMs)
        }

        return TaskNote(
            id = id,
            title = mergedTitle,
            description = mergedDesc,
            takeTimeMinutes = mergedTime,
            manualTakeTime = mergedManual,
            deadlineAtMs = mergedDeadline,
            createdAtMs = mergedCreated,
            updatedAtMs = mergedUpdated,
            titleUpdatedAtMs = mergedTitleTs,
            descriptionUpdatedAtMs = mergedDescTs,
            takeTimeUpdatedAtMs = mergedTimeTs,
            deadlineUpdatedAtMs = mergedDlTs,
            bucketUpdatedAtMs = mergedBucketTs,
            isImportant = mergedImportant,
            importantUpdatedAtMs = mergedImpTs,
            isPinned = mergedPinned,
            pinnedUpdatedAtMs = mergedPinTs,
            isSubNotesVisible = mergedSubVis,
            subNotesVisibleUpdatedAtMs = mergedSubVisTs,
            mdFileName = mergedMdName,
            mdContent = mergedMdContent,
            mdUpdatedAtMs = mergedMdTs,
            subtasks = mergedSubtasks,
            deletedSubtasks = mergedDelSubtasks
        )
    }

    fun toJson(): JSONObject {
        val subtasksArr = JSONArray()
        subtasks.forEach { subtasksArr.put(it.toJson()) }
        val delSubtasksArr = JSONArray()
        deletedSubtasks.forEach { delSubtasksArr.put(it.toJson()) }
        return JSONObject()
            .put("id", id)
            .put("title", title)
            .put("description", description)
            .put("takeTimeMinutes", takeTimeMinutes)
            .put("manualTakeTime", manualTakeTime)
            .put("deadlineAtMs", deadlineAtMs)
            .put("createdAtMs", createdAtMs)
            .put("updatedAtMs", updatedAtMs)
            .put("titleUpdatedAtMs", titleUpdatedAtMs)
            .put("descriptionUpdatedAtMs", descriptionUpdatedAtMs)
            .put("takeTimeUpdatedAtMs", takeTimeUpdatedAtMs)
            .put("deadlineUpdatedAtMs", deadlineUpdatedAtMs)
            .put("bucketUpdatedAtMs", bucketUpdatedAtMs)
            .put("isImportant", isImportant)
            .put("importantUpdatedAtMs", importantUpdatedAtMs)
            .put("isPinned", isPinned)
            .put("pinnedUpdatedAtMs", pinnedUpdatedAtMs)
            .put("isSubNotesVisible", isSubNotesVisible)
            .put("subNotesVisibleUpdatedAtMs", subNotesVisibleUpdatedAtMs)
            .put("mdFileName", mdFileName)
            .put("mdContent", mdContent)
            .put("mdUpdatedAtMs", mdUpdatedAtMs)
            .put("subtasks", subtasksArr)
            .put("deletedSubtasks", delSubtasksArr)
    }

    companion object {
        const val DEFAULT_TAKE_TIME_MINUTES = 25
        const val DEADLINE_HORIZON_MS = 7L * 24L * 60L * 60L * 1000L // 7 days

        const val URGENT_R = 255
        const val URGENT_G = 255
        const val URGENT_B = 255

        private val DEADLINE_FMT = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat =
                SimpleDateFormat("MMM d, h:mm a", Locale.getDefault())
        }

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
            val rawDelSubtasks = json.optJSONArray("deletedSubtasks")
            val parsedDelSubtasks = mutableListOf<DeletedSubTaskTombstone>()
            if (rawDelSubtasks != null) {
                for (i in 0 until rawDelSubtasks.length()) {
                    val obj = rawDelSubtasks.optJSONObject(i) ?: continue
                    DeletedSubTaskTombstone.fromJson(obj)?.let { parsedDelSubtasks.add(it) }
                }
            }
            return TaskNote(
                id = json.optString("id", ""),
                title = json.optString("title", ""),
                description = json.optString("description", ""),
                takeTimeMinutes = json.optInt("takeTimeMinutes", 0).coerceAtLeast(0),
                manualTakeTime = json.optBoolean("manualTakeTime", false),
                deadlineAtMs = json.optLong("deadlineAtMs", 0L),
                createdAtMs = json.optLong("createdAtMs", 0L),
                updatedAtMs = json.optLong("updatedAtMs", 0L),
                titleUpdatedAtMs = json.optLong("titleUpdatedAtMs", 0L),
                descriptionUpdatedAtMs = json.optLong("descriptionUpdatedAtMs", 0L),
                takeTimeUpdatedAtMs = json.optLong("takeTimeUpdatedAtMs", 0L),
                deadlineUpdatedAtMs = json.optLong("deadlineUpdatedAtMs", 0L),
                bucketUpdatedAtMs = json.optLong("bucketUpdatedAtMs", 0L),
                isImportant = json.optBoolean("isImportant", false),
                importantUpdatedAtMs = json.optLong("importantUpdatedAtMs", 0L),
                isPinned = json.optBoolean("isPinned", false),
                pinnedUpdatedAtMs = json.optLong("pinnedUpdatedAtMs", 0L),
                isSubNotesVisible = json.optBoolean("isSubNotesVisible", false),
                subNotesVisibleUpdatedAtMs = json.optLong("subNotesVisibleUpdatedAtMs", 0L),
                mdFileName = json.optString("mdFileName", ""),
                mdContent = json.optString("mdContent", ""),
                mdUpdatedAtMs = json.optLong("mdUpdatedAtMs", 0L),
                subtasks = parsedSubtasks,
                deletedSubtasks = parsedDelSubtasks
            )
        }
    }
}

data class TaskBucket(
    val id: String,
    val name: String,
    val tasks: List<TaskNote> = emptyList(),
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val nameUpdatedAtMs: Long = 0L,
    val sortOrder: Int = 0,
    val orderUpdatedAtMs: Long = 0L
) {
    fun effectiveNameTs(): Long = pickFieldTs(nameUpdatedAtMs, updatedAtMs, createdAtMs)

    /**
     * Ordered bucket of tasks sorted by assigned task take-time ascending (unset last), then deadline (unset last), then creation.
     */
    val orderedTasks: List<TaskNote>
        get() = tasks.sortedWith(
            compareBy<TaskNote>(
                { !it.isPinned },
                { if (it.takeTimeMinutes <= 0) Int.MAX_VALUE else it.takeTimeMinutes },
                { if (it.deadlineAtMs <= 0L) Long.MAX_VALUE else it.deadlineAtMs },
                { it.createdAtMs }
            )
        )

    fun activeTasks(nowMs: Long): List<TaskNote> =
        orderedTasks.filterNot { it.isOverdue(nowMs) }

    fun overdueTasks(nowMs: Long): List<TaskNote> =
        orderedTasks.filter { it.isOverdue(nowMs) }

    fun toJson(): JSONObject {
        val arr = JSONArray()
        tasks.forEach { arr.put(it.toJson()) }
        return JSONObject()
            .put("id", id)
            .put("name", name)
            .put("tasks", arr)
            .put("createdAtMs", createdAtMs)
            .put("updatedAtMs", updatedAtMs)
            .put("nameUpdatedAtMs", nameUpdatedAtMs)
            .put("sortOrder", sortOrder)
            .put("orderUpdatedAtMs", orderUpdatedAtMs)
    }

    companion object {
        const val DEFAULT_BUCKET_ID = "bucket_default"
        const val DEFAULT_BUCKET_NAME = "Task Bucket"

        fun default(tasks: List<TaskNote> = emptyList()): TaskBucket = TaskBucket(
            id = DEFAULT_BUCKET_ID,
            name = DEFAULT_BUCKET_NAME,
            tasks = tasks,
            createdAtMs = 0L,
            updatedAtMs = 0L,
            nameUpdatedAtMs = 0L,
            sortOrder = 0,
            orderUpdatedAtMs = 0L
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
                updatedAtMs = json.optLong("updatedAtMs", 0L),
                nameUpdatedAtMs = json.optLong("nameUpdatedAtMs", 0L),
                sortOrder = json.optInt("sortOrder", 0),
                orderUpdatedAtMs = json.optLong("orderUpdatedAtMs", 0L)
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
    fun isExpired(nowMs: Long): Boolean = !task.isPinned && (nowMs - deletedAtMs) >= RETENTION_MS

    fun daysRemaining(nowMs: Long): Int = retentionDaysRemaining(deletedAtMs, nowMs)

    fun formattedDeletedMeta(nowMs: Long): String =
        formatRetentionMeta("Deleted", deletedAtMs, task.isPinned, nowMs)

    fun toJson(): JSONObject = JSONObject()
        .put("task", task.toJson())
        .put("bucketId", bucketId)
        .put("bucketName", bucketName)
        .put("deletedAtMs", deletedAtMs)

    companion object {
        const val RETENTION_DAYS = 30
        const val DAY_MS = 24L * 60L * 60L * 1000L
        const val RETENTION_MS = RETENTION_DAYS * DAY_MS

        private val HISTORY_DATE_FMT = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat =
                SimpleDateFormat("MMM d", Locale.getDefault())
        }

        fun retentionDaysRemaining(timestampMs: Long, nowMs: Long): Int {
            val remainingMs = (timestampMs + RETENTION_MS) - nowMs
            if (remainingMs <= 0L) return 0
            return ((remainingMs + DAY_MS - 1L) / DAY_MS).toInt().coerceIn(1, RETENTION_DAYS)
        }

        fun formatRetentionMeta(prefix: String, timestampMs: Long, isPinned: Boolean, nowMs: Long): String {
            val formatted = HISTORY_DATE_FMT.get()!!.format(Date(timestampMs))
            if (isPinned) {
                return "$prefix $formatted · Pinned"
            }
            val daysLeft = retentionDaysRemaining(timestampMs, nowMs)
            return "$prefix $formatted · ${daysLeft}d left"
        }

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

data class UnlinkedMdEntry(
    val id: String,
    val fileName: String,
    val content: String = "",
    val bucketId: String = TaskBucket.DEFAULT_BUCKET_ID,
    val bucketName: String = TaskBucket.DEFAULT_BUCKET_NAME,
    val taskId: String = "",
    val taskTitle: String = "",
    val subtaskId: String = "",
    val subtaskTitle: String = "",
    val isPinned: Boolean = false,
    val pinnedUpdatedAtMs: Long = 0L,
    val unlinkedAtMs: Long
) {
    fun isExpired(nowMs: Long): Boolean =
        !isPinned && (nowMs - unlinkedAtMs) >= DeletedTaskEntry.RETENTION_MS

    fun daysRemaining(nowMs: Long): Int =
        DeletedTaskEntry.retentionDaysRemaining(unlinkedAtMs, nowMs)

    fun formattedUnlinkedMeta(nowMs: Long): String =
        DeletedTaskEntry.formatRetentionMeta("Unlinked", unlinkedAtMs, isPinned, nowMs)

    fun effectiveUpdatedAtMs(): Long = maxOf(unlinkedAtMs, pinnedUpdatedAtMs)

    fun sourceLabel(): String = when {
        subtaskTitle.isNotBlank() && taskTitle.isNotBlank() -> "$taskTitle › $subtaskTitle"
        subtaskTitle.isNotBlank() -> "Subtask: $subtaskTitle"
        taskTitle.isNotBlank() -> "Task: $taskTitle"
        else -> bucketName
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("fileName", fileName)
        .put("content", content)
        .put("bucketId", bucketId)
        .put("bucketName", bucketName)
        .put("taskId", taskId)
        .put("taskTitle", taskTitle)
        .put("subtaskId", subtaskId)
        .put("subtaskTitle", subtaskTitle)
        .put("isPinned", isPinned)
        .put("pinnedUpdatedAtMs", pinnedUpdatedAtMs)
        .put("unlinkedAtMs", unlinkedAtMs)

    companion object {
        fun fromJson(json: JSONObject): UnlinkedMdEntry? {
            val id = json.optString("id", "")
            val fileName = json.optString("fileName", "")
            val unlinkedAtMs = json.optLong("unlinkedAtMs", 0L)
            if (id.isBlank() || fileName.isBlank() || unlinkedAtMs <= 0L) return null
            return UnlinkedMdEntry(
                id = id,
                fileName = fileName,
                content = json.optString("content", ""),
                bucketId = json.optString("bucketId", "").ifBlank { TaskBucket.DEFAULT_BUCKET_ID },
                bucketName = json.optString("bucketName", "").trim().ifBlank { TaskBucket.DEFAULT_BUCKET_NAME },
                taskId = json.optString("taskId", ""),
                taskTitle = json.optString("taskTitle", ""),
                subtaskId = json.optString("subtaskId", ""),
                subtaskTitle = json.optString("subtaskTitle", ""),
                isPinned = json.optBoolean("isPinned", false),
                pinnedUpdatedAtMs = json.optLong("pinnedUpdatedAtMs", 0L),
                unlinkedAtMs = unlinkedAtMs
            )
        }
    }
}

data class PurgedUnlinkedMdTombstone(
    val id: String,
    val purgedAtMs: Long
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("purgedAtMs", purgedAtMs)

    companion object {
        fun fromJson(json: JSONObject): PurgedUnlinkedMdTombstone? {
            val id = json.optString("id", "")
            val purgedAtMs = json.optLong("purgedAtMs", 0L)
            if (id.isBlank() || purgedAtMs <= 0L) return null
            return PurgedUnlinkedMdTombstone(id = id, purgedAtMs = purgedAtMs)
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
    val purgedTasks: List<PurgedTaskTombstone> = emptyList(),
    val unlinkedMdHistory: List<UnlinkedMdEntry> = emptyList(),
    val purgedUnlinkedMd: List<PurgedUnlinkedMdTombstone> = emptyList()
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
     * Fine-grained CRDT / per-field LWW merge for direct hotspot / LAN sync between Android and Linux.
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

        data class BucketMeta(
            var name: String,
            var createdAtMs: Long,
            var updatedAtMs: Long,
            var nameUpdatedAtMs: Long,
            var sortOrder: Int,
            var orderUpdatedAtMs: Long
        )

        val bucketMeta = linkedMapOf<String, BucketMeta>()
        for (src in listOf(this, remote)) {
            for (b in src.buckets) {
                val bNameTs = b.effectiveNameTs()
                val bEffUpdated = maxOf(b.updatedAtMs, b.createdAtMs, bNameTs, b.orderUpdatedAtMs)
                val existing = bucketMeta[b.id]
                if (existing == null) {
                    bucketMeta[b.id] = BucketMeta(
                        name = b.name,
                        createdAtMs = b.createdAtMs,
                        updatedAtMs = bEffUpdated,
                        nameUpdatedAtMs = bNameTs,
                        sortOrder = b.sortOrder,
                        orderUpdatedAtMs = b.orderUpdatedAtMs
                    )
                } else {
                    if (bNameTs > existing.nameUpdatedAtMs ||
                        (bNameTs == existing.nameUpdatedAtMs && b.name >= existing.name)
                    ) {
                        existing.name = b.name
                        existing.nameUpdatedAtMs = bNameTs
                    }
                    if (b.orderUpdatedAtMs > existing.orderUpdatedAtMs ||
                        (b.orderUpdatedAtMs == existing.orderUpdatedAtMs && b.sortOrder < existing.sortOrder)
                    ) {
                        existing.sortOrder = b.sortOrder
                        existing.orderUpdatedAtMs = b.orderUpdatedAtMs
                    }
                    existing.createdAtMs = minNonZero(existing.createdAtMs, b.createdAtMs)
                    existing.updatedAtMs = maxOf(
                        existing.updatedAtMs,
                        bEffUpdated,
                        existing.nameUpdatedAtMs,
                        existing.orderUpdatedAtMs
                    )
                }
            }
        }

        data class ActiveCandidate(
            var bucketId: String,
            var bucketName: String,
            var bucketTs: Long,
            var task: TaskNote
        )

        val activeCandidates = linkedMapOf<String, ActiveCandidate>()
        for (src in listOf(this, remote)) {
            for (b in src.buckets) {
                for (t in b.tasks) {
                    val tBucketTs = t.effectiveBucketTs()
                    val existing = activeCandidates[t.id]
                    if (existing == null) {
                        activeCandidates[t.id] = ActiveCandidate(b.id, b.name, tBucketTs, t)
                    } else {
                        val mergedTask = existing.task.mergeFieldsWith(t, nowMs)
                        val pickNewBucket = tBucketTs > existing.bucketTs ||
                            (tBucketTs == existing.bucketTs &&
                                (b.id > existing.bucketId || (b.id == existing.bucketId && b.name >= existing.bucketName)))
                        if (pickNewBucket) {
                            existing.bucketId = b.id
                            existing.bucketName = b.name
                            existing.bucketTs = tBucketTs
                        }
                        existing.task = mergedTask
                    }
                }
            }
        }

        val deletedCandidates = linkedMapOf<String, DeletedTaskEntry>()
        for (src in listOf(this, remote)) {
            for (d in src.deletedHistory) {
                if (d.isExpired(nowMs)) continue
                val existing = deletedCandidates[d.task.id]
                if (existing == null) {
                    deletedCandidates[d.task.id] = d
                } else {
                    val mergedInner = existing.task.mergeFieldsWith(d.task, nowMs)
                    val pickNew = d.deletedAtMs > existing.deletedAtMs ||
                        (d.deletedAtMs == existing.deletedAtMs &&
                            (d.bucketId > existing.bucketId ||
                                (d.bucketId == existing.bucketId && d.bucketName >= existing.bucketName)))
                    deletedCandidates[d.task.id] = if (pickNew) {
                        d.copy(task = mergedInner)
                    } else {
                        existing.copy(task = mergedInner)
                    }
                }
            }
        }

        val allTaskIds = sortedSetOf<String>().apply {
            addAll(activeCandidates.keys)
            addAll(deletedCandidates.keys)
        }

        val activeByBucket = linkedMapOf<String, MutableList<TaskNote>>()
        val activeBucketNames = mutableMapOf<String, String>()
        val maxTaskTsByBucket = mutableMapOf<String, Long>()
        val mergedHistory = mutableListOf<DeletedTaskEntry>()

        for (taskId in allTaskIds) {
            val act = activeCandidates[taskId]
            val del = deletedCandidates[taskId]
            val purgedAt = purgedMap[taskId]

            if (act != null && del != null) {
                val actTs = act.task.effectiveUpdatedAtMs()
                val delTs = del.deletedAtMs
                val topTs = maxOf(actTs, delTs)
                if (purgedAt != null && purgedAt >= topTs) continue
                if (actTs >= delTs) {
                    activeBucketNames.putIfAbsent(act.bucketId, act.bucketName)
                    maxTaskTsByBucket[act.bucketId] = maxOf(maxTaskTsByBucket[act.bucketId] ?: 0L, actTs)
                    activeByBucket.getOrPut(act.bucketId) { mutableListOf() }.add(act.task)
                } else {
                    mergedHistory.add(del)
                }
            } else if (act != null) {
                val actTs = act.task.effectiveUpdatedAtMs()
                if (purgedAt != null && purgedAt >= actTs) continue
                activeBucketNames.putIfAbsent(act.bucketId, act.bucketName)
                maxTaskTsByBucket[act.bucketId] = maxOf(maxTaskTsByBucket[act.bucketId] ?: 0L, actTs)
                activeByBucket.getOrPut(act.bucketId) { mutableListOf() }.add(act.task)
            } else if (del != null) {
                if (purgedAt != null && purgedAt >= del.deletedAtMs) continue
                mergedHistory.add(del)
            }
        }

        val mergedBuckets = mutableListOf<TaskBucket>()
        for ((id, meta) in bucketMeta) {
            val tasks = activeByBucket.remove(id).orEmpty()
                .sortedWith(compareBy<TaskNote>({ it.createdAtMs }, { it.id }))
            val hasTasks = tasks.isNotEmpty()
            val effUpdated = maxOf(meta.updatedAtMs, meta.createdAtMs)
            val delAt = delBucketsMap[id]
            if (delAt != null) {
                if (delAt >= effUpdated && !hasTasks) {
                    continue
                }
                delBucketsMap.remove(id)
                val maxTaskTs = maxTaskTsByBucket[id] ?: 0L
                val revivedUpdated = maxOf(effUpdated, maxTaskTs, delAt + 1L)
                mergedBuckets.add(
                    TaskBucket(
                        id = id,
                        name = meta.name,
                        tasks = tasks,
                        createdAtMs = meta.createdAtMs,
                        updatedAtMs = revivedUpdated,
                        nameUpdatedAtMs = meta.nameUpdatedAtMs,
                        sortOrder = meta.sortOrder,
                        orderUpdatedAtMs = meta.orderUpdatedAtMs
                    )
                )
            } else {
                mergedBuckets.add(
                    TaskBucket(
                        id = id,
                        name = meta.name,
                        tasks = tasks,
                        createdAtMs = meta.createdAtMs,
                        updatedAtMs = meta.updatedAtMs,
                        nameUpdatedAtMs = meta.nameUpdatedAtMs,
                        sortOrder = meta.sortOrder,
                        orderUpdatedAtMs = meta.orderUpdatedAtMs
                    )
                )
            }
        }

        for ((bId, rawTasks) in activeByBucket) {
            if (rawTasks.isEmpty()) continue
            val tasks = rawTasks.sortedWith(compareBy<TaskNote>({ it.createdAtMs }, { it.id }))
            delBucketsMap.remove(bId)
            val bName = activeBucketNames[bId] ?: TaskBucket.DEFAULT_BUCKET_NAME
            val maxTaskTs = maxTaskTsByBucket[bId] ?: nowMs
            mergedBuckets.add(
                TaskBucket(
                    id = bId,
                    name = bName,
                    tasks = tasks,
                    createdAtMs = nowMs,
                    updatedAtMs = maxOf(maxTaskTs, nowMs),
                    nameUpdatedAtMs = nowMs
                )
            )
        }

        mergedBuckets.sortWith(
            compareBy<TaskBucket>(
                { if (it.orderUpdatedAtMs > 0L) 0 else 1 },
                { if (it.orderUpdatedAtMs > 0L) it.sortOrder else 0 },
                { it.createdAtMs },
                { it.id }
            )
        )
        mergedHistory.sortWith(compareByDescending<DeletedTaskEntry> { it.deletedAtMs }.thenBy { it.task.id })

        val mergedDelBuckets = delBucketsMap.entries
            .map { DeletedBucketTombstone(it.key, it.value) }
            .sortedBy { it.id }

        val mergedPurged = purgedMap.entries
            .map { PurgedTaskTombstone(it.key, it.value) }
            .sortedBy { it.taskId }

        val purgedUnlinkedMap = mutableMapOf<String, Long>()
        for (src in listOf(this, remote)) {
            for (pu in src.purgedUnlinkedMd) {
                if (nowMs - pu.purgedAtMs >= DeletedTaskEntry.RETENTION_MS) continue
                val prev = purgedUnlinkedMap[pu.id]
                if (prev == null || pu.purgedAtMs > prev) {
                    purgedUnlinkedMap[pu.id] = pu.purgedAtMs
                }
            }
        }

        val unlinkedCandidates = mutableMapOf<String, UnlinkedMdEntry>()
        for (src in listOf(this, remote)) {
            for (u in src.unlinkedMdHistory) {
                if (u.isExpired(nowMs)) continue
                val existing = unlinkedCandidates[u.id]
                if (existing == null) {
                    unlinkedCandidates[u.id] = u
                } else {
                    val aPinTs = existing.pinnedUpdatedAtMs
                    val bPinTs = u.pinnedUpdatedAtMs
                    val (mergedPinned, mergedPinTs) = if (bPinTs > aPinTs ||
                        (bPinTs == aPinTs && (u.isPinned && !existing.isPinned))
                    ) {
                        u.isPinned to bPinTs
                    } else {
                        existing.isPinned to aPinTs
                    }
                    val pickNew = u.unlinkedAtMs > existing.unlinkedAtMs ||
                        (u.unlinkedAtMs == existing.unlinkedAtMs &&
                            (u.content > existing.content ||
                                (u.content == existing.content && u.fileName >= existing.fileName)))
                    val base = if (pickNew) u else existing
                    unlinkedCandidates[u.id] = base.copy(
                        isPinned = mergedPinned,
                        pinnedUpdatedAtMs = mergedPinTs
                    )
                }
            }
        }

        val mergedUnlinkedMd = unlinkedCandidates.values
            .filter { u ->
                val pTs = purgedUnlinkedMap[u.id]
                pTs == null || pTs < u.effectiveUpdatedAtMs()
            }
            .sortedWith(compareByDescending<UnlinkedMdEntry> { it.unlinkedAtMs }.thenBy { it.id })

        val mergedPurgedUnlinked = purgedUnlinkedMap.entries
            .map { PurgedUnlinkedMdTombstone(it.key, it.value) }
            .sortedBy { it.id }

        val mergedTimer = timer.mergeWith(remote.timer)

        return HotState(
            version = maxOf(version, remote.version, CURRENT_VERSION),
            buckets = if (mergedBuckets.isEmpty()) listOf(TaskBucket.default()) else mergedBuckets,
            widgetBucketMap = widgetBucketMap,
            timer = mergedTimer,
            deletedHistory = mergedHistory,
            deletedBuckets = mergedDelBuckets,
            purgedTasks = mergedPurged,
            unlinkedMdHistory = mergedUnlinkedMd,
            purgedUnlinkedMd = mergedPurgedUnlinked
        )
    }

    fun activeDeletedHistory(nowMs: Long): List<DeletedTaskEntry> {
        return deletedHistory.filterNot { it.isExpired(nowMs) }
    }

    fun activeUnlinkedMdHistory(nowMs: Long): List<UnlinkedMdEntry> {
        return unlinkedMdHistory
            .filterNot { it.isExpired(nowMs) }
            .sortedWith(compareByDescending<UnlinkedMdEntry> { it.unlinkedAtMs }.thenBy { it.id })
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
        val unlinkedArr = JSONArray()
        unlinkedMdHistory.forEach { unlinkedArr.put(it.toJson()) }
        val purgedUnlinkedArr = JSONArray()
        purgedUnlinkedMd.forEach { purgedUnlinkedArr.put(it.toJson()) }
        return JSONObject()
            .put("version", version)
            .put("buckets", bucketsArr)
            .put("widgetBindings", bindingsObj)
            .put("timer", timer.toJson())
            .put("deletedHistory", historyArr)
            .put("deletedBuckets", delBucketsArr)
            .put("purgedTasks", purgedArr)
            .put("unlinkedMdHistory", unlinkedArr)
            .put("purgedUnlinkedMd", purgedUnlinkedArr)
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

            val parsedUnlinkedMd = mutableListOf<UnlinkedMdEntry>()
            val rawUnlinkedMd = json.optJSONArray("unlinkedMdHistory")
            if (rawUnlinkedMd != null) {
                for (i in 0 until rawUnlinkedMd.length()) {
                    val obj = rawUnlinkedMd.optJSONObject(i) ?: continue
                    UnlinkedMdEntry.fromJson(obj)?.let { parsedUnlinkedMd.add(it) }
                }
            }

            val parsedPurgedUnlinked = mutableListOf<PurgedUnlinkedMdTombstone>()
            val rawPurgedUnlinked = json.optJSONArray("purgedUnlinkedMd")
            if (rawPurgedUnlinked != null) {
                for (i in 0 until rawPurgedUnlinked.length()) {
                    val obj = rawPurgedUnlinked.optJSONObject(i) ?: continue
                    PurgedUnlinkedMdTombstone.fromJson(obj)?.let { parsedPurgedUnlinked.add(it) }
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
                purgedTasks = parsedPurged,
                unlinkedMdHistory = parsedUnlinkedMd,
                purgedUnlinkedMd = parsedPurgedUnlinked
            )
        }
    }
}
