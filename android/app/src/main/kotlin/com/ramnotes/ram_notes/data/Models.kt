package com.ramnotes.ram_notes.data

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max

enum class AppMode {
    focus,
    study;

    companion object {
        fun fromWire(value: String?): AppMode =
            entries.firstOrNull { it.name == value } ?: focus
    }
}

enum class AppThemePreference {
    system,
    light,
    dark;

    companion object {
        fun fromWire(value: String?): AppThemePreference =
            entries.firstOrNull { it.name == value } ?: system
    }
}

enum class CaptureKind {
    parkingLot,
    studyGap,
    studyScaffold;

    companion object {
        fun fromWire(value: String?): CaptureKind =
            entries.firstOrNull { it.name == value } ?: parkingLot
    }
}

enum class LifecycleStage {
    active,
    coldBuffer,
    keeper;

    companion object {
        fun fromWire(value: String?): LifecycleStage =
            entries.firstOrNull { it.name == value } ?: active
    }
}

data class ParsedCapture(
    val text: String,
    val isKeeper: Boolean
)

private val KEEP_PREFIX_REGEX = Regex("^keep\\s*:\\s*", RegexOption.IGNORE_CASE)

/** Parses inline `!` or `keep:` prefixes used for opt-in permanent archiving. */
fun parseCaptureInput(raw: String): ParsedCapture {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) {
        return ParsedCapture(text = "", isKeeper = false)
    }
    if (trimmed.startsWith("!")) {
        return ParsedCapture(text = trimmed.substring(1).trim(), isKeeper = true)
    }
    val match = KEEP_PREFIX_REGEX.find(trimmed)
    if (match != null) {
        return ParsedCapture(
            text = trimmed.substring(match.range.last + 1).trim(),
            isKeeper = true
        )
    }
    return ParsedCapture(text = trimmed, isKeeper = false)
}

data class NowStep(
    val id: String,
    val text: String,
    val done: Boolean
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("text", text)
        .put("done", done)

    companion object {
        fun fromJson(json: JSONObject): NowStep = NowStep(
            id = json.optString("id", ""),
            text = json.optString("text", ""),
            done = json.optBoolean("done", false)
        )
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
        val minutes = sec / 60
        val seconds = sec % 60
        return "%02d:%02d".format(minutes, seconds)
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

data class NowCard(
    val id: String = "now_active",
    val title: String = "",
    val steps: List<NowStep> = emptyList(),
    val resumeStoppedAt: String = "",
    val resumeNextStep: String = "",
    val timer: RunwayTimerState = RunwayTimerState.initial(),
    val updatedAtMs: Long = 0L
) {
    val isEmpty: Boolean
        get() = title.trim().isEmpty() &&
            steps.isEmpty() &&
            resumeStoppedAt.trim().isEmpty() &&
            resumeNextStep.trim().isEmpty()

    val formattedResumeLine: String
        get() {
            val stopped = resumeStoppedAt.trim()
            val next = resumeNextStep.trim()
            if (stopped.isEmpty() && next.isEmpty()) return ""
            if (stopped.isNotEmpty() && next.isNotEmpty()) {
                return "Stopped at $stopped → Next tiny step: $next"
            }
            if (stopped.isNotEmpty()) {
                return "Stopped at $stopped"
            }
            return "Next tiny step: $next"
        }

    fun toJson(): JSONObject {
        val arr = JSONArray()
        steps.take(MAX_STEPS).forEach { arr.put(it.toJson()) }
        return JSONObject()
            .put("id", id)
            .put("title", title)
            .put("steps", arr)
            .put("resumeStoppedAt", resumeStoppedAt)
            .put("resumeNextStep", resumeNextStep)
            .put("timer", timer.toJson())
            .put("updatedAtMs", updatedAtMs)
    }

    companion object {
        const val MAX_STEPS = 3

        private val STOPPED_AT_REGEX = Regex("^stopped\\s+at\\s*:?\\s*", RegexOption.IGNORE_CASE)
        private val NEXT_STEP_REGEX = Regex("^next(\\s+tiny)?\\s+step\\s*:?\\s*", RegexOption.IGNORE_CASE)

        fun empty(nowMs: Long): NowCard = NowCard(
            id = "now_active",
            title = "",
            steps = emptyList(),
            resumeStoppedAt = "",
            resumeNextStep = "",
            timer = RunwayTimerState.initial(),
            updatedAtMs = nowMs
        )

        fun parseResumeLine(raw: String): Pair<String, String> {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return "" to ""
            val arrowIdx = trimmed.indexOf('→')
            val asciiArrowIdx = trimmed.indexOf("->")
            val splitIdx = if (arrowIdx >= 0) arrowIdx else asciiArrowIdx
            if (splitIdx >= 0) {
                val sepLen = if (arrowIdx >= 0) 1 else 2
                var left = trimmed.substring(0, splitIdx).trim()
                var right = trimmed.substring(splitIdx + sepLen).trim()
                left = left.replaceFirst(STOPPED_AT_REGEX, "")
                right = right.replaceFirst(NEXT_STEP_REGEX, "")
                return left.trim() to right.trim()
            }
            return trimmed to ""
        }

        fun fromJson(json: JSONObject): NowCard {
            val rawSteps = json.optJSONArray("steps")
            val parsedSteps = mutableListOf<NowStep>()
            if (rawSteps != null) {
                for (i in 0 until minOf(MAX_STEPS, rawSteps.length())) {
                    val obj = rawSteps.optJSONObject(i) ?: continue
                    parsedSteps.add(NowStep.fromJson(obj))
                }
            }
            val timerObj = json.optJSONObject("timer")
            return NowCard(
                id = json.optString("id", "now_active"),
                title = json.optString("title", ""),
                steps = parsedSteps,
                resumeStoppedAt = json.optString("resumeStoppedAt", ""),
                resumeNextStep = json.optString("resumeNextStep", ""),
                timer = if (timerObj != null) RunwayTimerState.fromJson(timerObj) else RunwayTimerState.initial(),
                updatedAtMs = json.optLong("updatedAtMs", 0L)
            )
        }
    }
}

data class CaptureItem(
    val id: String,
    val kind: CaptureKind,
    val title: String = "",
    val text: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val stage: LifecycleStage,
    val archivedAtMs: Long? = null
) {
    fun elapsedDays(nowMs: Long): Int {
        val diff = nowMs - createdAtMs
        return max(0L, diff / DAY_MS).toInt()
    }

    fun displayDay(nowMs: Long): Int = elapsedDays(nowMs) + 1

    fun isDimmed(nowMs: Long): Boolean {
        if (stage != LifecycleStage.active) return false
        val days = elapsedDays(nowMs)
        return days in DIM_START_ELAPSED_DAYS until COLD_BUFFER_START_ELAPSED_DAYS
    }

    fun shouldMoveToColdBuffer(nowMs: Long): Boolean {
        return stage == LifecycleStage.active && elapsedDays(nowMs) >= COLD_BUFFER_START_ELAPSED_DAYS
    }

    fun shouldAutoPurge(nowMs: Long): Boolean {
        return stage != LifecycleStage.keeper && elapsedDays(nowMs) >= AUTO_PURGE_ELAPSED_DAYS
    }

    fun daysUntilPurge(nowMs: Long): Int {
        return (AUTO_PURGE_ELAPSED_DAYS - elapsedDays(nowMs)).coerceIn(0, AUTO_PURGE_ELAPSED_DAYS)
    }

    fun ageLabel(nowMs: Long): String {
        if (stage == LifecycleStage.keeper) return "Keeper"
        val elapsed = elapsedDays(nowMs)
        return when {
            elapsed == 0 -> "Today"
            elapsed == 1 -> "Day 2"
            elapsed < COLD_BUFFER_START_ELAPSED_DAYS -> "Day ${elapsed + 1} · Fading"
            elapsed < AUTO_PURGE_ELAPSED_DAYS -> "Cold · ${daysUntilPurge(nowMs)}d left"
            else -> "Purging"
        }
    }

    fun matchesQuery(normalizedQuery: String): Boolean {
        if (normalizedQuery.isEmpty()) return false
        return title.lowercase().contains(normalizedQuery) ||
            text.lowercase().contains(normalizedQuery)
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("kind", kind.name)
        .put("title", title)
        .put("text", text)
        .put("createdAtMs", createdAtMs)
        .put("updatedAtMs", updatedAtMs)
        .put("stage", stage.name)
        .put("archivedAtMs", archivedAtMs ?: JSONObject.NULL)

    companion object {
        const val DAY_MS = 86_400_000L
        const val DIM_START_ELAPSED_DAYS = 2
        const val COLD_BUFFER_START_ELAPSED_DAYS = 5
        const val AUTO_PURGE_ELAPSED_DAYS = 30

        fun fromJson(json: JSONObject): CaptureItem {
            val archivedVal = if (json.isNull("archivedAtMs")) null else json.optLong("archivedAtMs")
            return CaptureItem(
                id = json.optString("id", ""),
                kind = CaptureKind.fromWire(json.optString("kind", "parkingLot")),
                title = json.optString("title", ""),
                text = json.optString("text", ""),
                createdAtMs = json.optLong("createdAtMs", 0L),
                updatedAtMs = json.optLong("updatedAtMs", 0L),
                stage = LifecycleStage.fromWire(json.optString("stage", "active")),
                archivedAtMs = archivedVal
            )
        }
    }
}

data class SynthesisCard(
    val id: String = "synthesis_active",
    val topic: String = "",
    val lines: List<String> = emptyList(),
    val updatedAtMs: Long = 0L
) {
    val isEmpty: Boolean get() = topic.trim().isEmpty() && lines.isEmpty()

    fun toJson(): JSONObject {
        val arr = JSONArray()
        lines.take(MAX_LINES).forEach { arr.put(it) }
        return JSONObject()
            .put("id", id)
            .put("topic", topic)
            .put("lines", arr)
            .put("updatedAtMs", updatedAtMs)
    }

    companion object {
        const val MAX_LINES = 5

        fun empty(nowMs: Long): SynthesisCard = SynthesisCard(
            id = "synthesis_active",
            topic = "",
            lines = emptyList(),
            updatedAtMs = nowMs
        )

        fun fromJson(json: JSONObject): SynthesisCard {
            val rawLines = json.optJSONArray("lines")
            val parsed = mutableListOf<String>()
            if (rawLines != null) {
                for (i in 0 until rawLines.length()) {
                    val line = rawLines.optString(i, "").trim()
                    if (line.isNotEmpty()) {
                        parsed.add(line)
                        if (parsed.size >= MAX_LINES) break
                    }
                }
            }
            return SynthesisCard(
                id = json.optString("id", "synthesis_active"),
                topic = json.optString("topic", ""),
                lines = parsed,
                updatedAtMs = json.optLong("updatedAtMs", 0L)
            )
        }
    }
}

data class RecallPrompt(
    val id: String,
    val question: String,
    val answer: String,
    val updatedAtMs: Long
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("question", question)
        .put("answer", answer)
        .put("updatedAtMs", updatedAtMs)

    companion object {
        fun fromJson(json: JSONObject): RecallPrompt = RecallPrompt(
            id = json.optString("id", ""),
            question = json.optString("question", ""),
            answer = json.optString("answer", ""),
            updatedAtMs = json.optLong("updatedAtMs", 0L)
        )
    }
}

data class StudyState(
    val synthesis: SynthesisCard,
    val recallPrompts: List<RecallPrompt>
) {
    fun toJson(): JSONObject {
        val arr = JSONArray()
        recallPrompts.take(MAX_RECALL_PROMPTS).forEach { arr.put(it.toJson()) }
        return JSONObject()
            .put("synthesis", synthesis.toJson())
            .put("recallPrompts", arr)
    }

    companion object {
        const val MAX_RECALL_PROMPTS = 2

        fun initial(nowMs: Long): StudyState = StudyState(
            synthesis = SynthesisCard.empty(nowMs),
            recallPrompts = emptyList()
        )

        fun fromJson(json: JSONObject, nowMs: Long): StudyState {
            val synthObj = json.optJSONObject("synthesis")
            val rawPrompts = json.optJSONArray("recallPrompts")
            val parsed = mutableListOf<RecallPrompt>()
            if (rawPrompts != null) {
                for (i in 0 until minOf(MAX_RECALL_PROMPTS, rawPrompts.length())) {
                    val obj = rawPrompts.optJSONObject(i) ?: continue
                    parsed.add(RecallPrompt.fromJson(obj))
                }
            }
            return StudyState(
                synthesis = if (synthObj != null) SynthesisCard.fromJson(synthObj) else SynthesisCard.empty(nowMs),
                recallPrompts = parsed
            )
        }
    }
}

data class HotState(
    val version: Int = CURRENT_VERSION,
    val mode: AppMode = AppMode.focus,
    val themePreference: AppThemePreference = AppThemePreference.system,
    val hasDismissedOemHint: Boolean = false,
    val lastSweepDayEpoch: Long = 0L,
    val nowCard: NowCard = NowCard(),
    val activeItems: List<CaptureItem> = emptyList(),
    val study: StudyState = StudyState.initial(0L)
) {
    fun activeItemsOfKind(kind: CaptureKind): List<CaptureItem> {
        return activeItems
            .filter { it.kind == kind && it.stage == LifecycleStage.active }
            .sortedByDescending { it.createdAtMs }
    }

    val activeParkingLot: List<CaptureItem>
        get() = activeItemsOfKind(CaptureKind.parkingLot)

    val visibleParkingLot: List<CaptureItem>
        get() = activeParkingLot.take(MAX_VISIBLE_PARKING_ITEMS)

    val parkingOverflowCount: Int
        get() = max(0, activeParkingLot.size - MAX_VISIBLE_PARKING_ITEMS)

    val activeStudyGaps: List<CaptureItem>
        get() = activeItemsOfKind(CaptureKind.studyGap)

    val activeStudyScaffolds: List<CaptureItem>
        get() = activeItemsOfKind(CaptureKind.studyScaffold)

    val visibleFocusCardCount: Int
        get() = (if (nowCard.isEmpty) 0 else 1) + visibleParkingLot.size

    fun toJson(): JSONObject {
        val itemsArr = JSONArray()
        activeItems.forEach { itemsArr.put(it.toJson()) }
        return JSONObject()
            .put("version", version)
            .put("mode", mode.name)
            .put("themePreference", themePreference.name)
            .put("hasDismissedOemHint", hasDismissedOemHint)
            .put("lastSweepDayEpoch", lastSweepDayEpoch)
            .put("nowCard", nowCard.toJson())
            .put("activeItems", itemsArr)
            .put("study", study.toJson())
    }

    companion object {
        const val CURRENT_VERSION = 2
        const val MAX_VISIBLE_PARKING_ITEMS = 4
        const val MAX_VISIBLE_STUDY_GAPS = 4
        const val MAX_VISIBLE_STUDY_SCAFFOLDS = 1

        fun initial(nowMs: Long): HotState = HotState(
            version = CURRENT_VERSION,
            mode = AppMode.focus,
            themePreference = AppThemePreference.system,
            hasDismissedOemHint = false,
            lastSweepDayEpoch = nowMs / CaptureItem.DAY_MS,
            nowCard = NowCard.empty(nowMs),
            activeItems = emptyList(),
            study = StudyState.initial(nowMs)
        )

        fun fromJson(json: JSONObject, nowMs: Long): HotState {
            val nowObj = json.optJSONObject("nowCard")
            val studyObj = json.optJSONObject("study")
            val rawItems = json.optJSONArray("activeItems")
            val parsedItems = mutableListOf<CaptureItem>()
            if (rawItems != null) {
                for (i in 0 until rawItems.length()) {
                    val obj = rawItems.optJSONObject(i) ?: continue
                    val item = CaptureItem.fromJson(obj)
                    if (item.stage == LifecycleStage.active) {
                        parsedItems.add(item)
                    }
                }
            }
            return HotState(
                version = json.optInt("version", CURRENT_VERSION),
                mode = AppMode.fromWire(json.optString("mode", "focus")),
                themePreference = AppThemePreference.fromWire(json.optString("themePreference", "system")),
                hasDismissedOemHint = json.optBoolean("hasDismissedOemHint", false),
                lastSweepDayEpoch = json.optLong("lastSweepDayEpoch", 0L),
                nowCard = if (nowObj != null) NowCard.fromJson(nowObj) else NowCard.empty(nowMs),
                activeItems = parsedItems,
                study = if (studyObj != null) StudyState.fromJson(studyObj, nowMs) else StudyState.initial(nowMs)
            )
        }
    }
}
