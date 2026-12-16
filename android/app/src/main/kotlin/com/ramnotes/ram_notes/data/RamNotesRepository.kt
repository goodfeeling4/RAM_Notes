package com.ramnotes.ram_notes.data

import android.content.Context
import com.ramnotes.ram_notes.RamNotesWidgetProvider
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

data class CaptureResult(
    val state: HotState,
    val savedAsKeeper: Boolean,
    val savedItem: CaptureItem?
)

class RamNotesRepository(
    private val hotStore: HotStateStore,
    private val archiveStore: ArchiveStore,
    private val onMutated: () -> Unit = {},
    private val nowProvider: () -> Long = { System.currentTimeMillis() }
) {
    private val seq = AtomicInteger(0)

    private fun nextId(prefix: String, nowMs: Long): String {
        val count = seq.incrementAndGet()
        return "${prefix}_${nowMs}_$count"
    }

    fun addListener(listener: (HotState) -> Unit) = hotStore.addListener(listener)

    fun removeListener(listener: (HotState) -> Unit) = hotStore.removeListener(listener)

    fun loadAndSync(): HotState = hotStore.read(archiveStore)

    fun setMode(mode: AppMode): HotState = mutate { state, _ ->
        if (state.mode == mode) state else state.copy(mode = mode)
    }

    fun setThemePreference(preference: AppThemePreference): HotState = mutate { state, _ ->
        if (state.themePreference == preference) state else state.copy(themePreference = preference)
    }

    fun dismissOemHint(): HotState = mutate { state, _ ->
        if (state.hasDismissedOemHint) state else state.copy(hasDismissedOemHint = true)
    }

    fun updateNowTitle(title: String): HotState = mutate { state, nowMs ->
        state.copy(
            nowCard = state.nowCard.copy(
                title = title.trim(),
                updatedAtMs = nowMs
            )
        )
    }

    fun addNowStep(rawText: String): HotState {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return loadAndSync()
        return mutate { state, nowMs ->
            if (state.nowCard.steps.size >= NowCard.MAX_STEPS) {
                return@mutate state
            }
            val nextSteps = state.nowCard.steps + NowStep(
                id = nextId("step", nowMs),
                text = trimmed,
                done = false
            )
            state.copy(
                nowCard = state.nowCard.copy(
                    steps = nextSteps,
                    updatedAtMs = nowMs
                )
            )
        }
    }

    fun toggleNowStep(stepId: String): HotState = mutate { state, nowMs ->
        val nextSteps = state.nowCard.steps.map { step ->
            if (step.id == stepId) step.copy(done = !step.done) else step
        }
        state.copy(
            nowCard = state.nowCard.copy(
                steps = nextSteps,
                updatedAtMs = nowMs
            )
        )
    }

    fun toggleNowStepByIndex(index: Int): HotState = mutate { state, nowMs ->
        if (index !in state.nowCard.steps.indices) return@mutate state
        val nextSteps = state.nowCard.steps.mapIndexed { idx, step ->
            if (idx == index) step.copy(done = !step.done) else step
        }
        state.copy(
            nowCard = state.nowCard.copy(
                steps = nextSteps,
                updatedAtMs = nowMs
            )
        )
    }

    fun removeNowStep(stepId: String): HotState = mutate { state, nowMs ->
        val nextSteps = state.nowCard.steps.filterNot { it.id == stepId }
        state.copy(
            nowCard = state.nowCard.copy(
                steps = nextSteps,
                updatedAtMs = nowMs
            )
        )
    }

    fun updateResumeStrip(stoppedAt: String, nextStep: String): HotState = mutate { state, nowMs ->
        state.copy(
            nowCard = state.nowCard.copy(
                resumeStoppedAt = stoppedAt.trim(),
                resumeNextStep = nextStep.trim(),
                updatedAtMs = nowMs
            )
        )
    }

    fun overwriteNowCard(): HotState = mutate { state, nowMs ->
        state.copy(
            nowCard = state.nowCard.copy(
                title = "",
                steps = emptyList(),
                updatedAtMs = nowMs
            )
        )
    }

    fun setTimerPreset(minutes: Int): HotState = mutate { state, nowMs ->
        state.copy(
            nowCard = state.nowCard.copy(
                timer = state.nowCard.timer.reset(newDurationMinutes = minutes),
                updatedAtMs = nowMs
            )
        )
    }

    fun toggleTimerRunning(): HotState = mutate { state, nowMs ->
        val timer = state.nowCard.timer
        val nextTimer = if (timer.isRunning) timer.pause(nowMs) else timer.start(nowMs)
        state.copy(
            nowCard = state.nowCard.copy(
                timer = nextTimer,
                updatedAtMs = nowMs
            )
        )
    }

    fun resetTimer(): HotState = mutate { state, nowMs ->
        state.copy(
            nowCard = state.nowCard.copy(
                timer = state.nowCard.timer.reset(),
                updatedAtMs = nowMs
            )
        )
    }

    fun addCapture(
        rawText: String,
        kind: CaptureKind = CaptureKind.parkingLot,
        title: String = ""
    ): CaptureResult {
        val parsed = parseCaptureInput(rawText)
        if (parsed.text.isEmpty()) {
            return CaptureResult(loadAndSync(), savedAsKeeper = false, savedItem = null)
        }
        val nowMs = nowProvider()
        if (parsed.isKeeper) {
            val keeper = CaptureItem(
                id = nextId("cap", nowMs),
                kind = kind,
                title = title.trim(),
                text = parsed.text,
                createdAtMs = nowMs,
                updatedAtMs = nowMs,
                stage = LifecycleStage.keeper,
                archivedAtMs = nowMs
            )
            archiveStore.insertOrUpdate(keeper)
            val state = hotStore.read(archiveStore)
            return CaptureResult(state, savedAsKeeper = true, savedItem = keeper)
        }

        var saved: CaptureItem? = null
        val updated = mutate { state, lockNowMs ->
            val item = CaptureItem(
                id = nextId("cap", lockNowMs),
                kind = kind,
                title = title.trim(),
                text = parsed.text,
                createdAtMs = lockNowMs,
                updatedAtMs = lockNowMs,
                stage = LifecycleStage.active,
                archivedAtMs = null
            )
            saved = item
            state.copy(activeItems = listOf(item) + state.activeItems)
        }
        return CaptureResult(updated, savedAsKeeper = false, savedItem = saved)
    }

    fun keepActiveItem(itemId: String): HotState = archiveActiveItem(itemId, LifecycleStage.keeper)

    fun dismissActiveItem(itemId: String): HotState = archiveActiveItem(itemId, LifecycleStage.coldBuffer)

    private fun archiveActiveItem(itemId: String, targetStage: LifecycleStage): HotState {
        return mutate { state, nowMs ->
            val target = state.activeItems.firstOrNull { it.id == itemId } ?: return@mutate state
            val archived = target.copy(
                stage = targetStage,
                updatedAtMs = nowMs,
                archivedAtMs = nowMs
            )
            archiveStore.insertOrUpdate(archived)
            state.copy(activeItems = state.activeItems.filterNot { it.id == itemId })
        }
    }

    fun promoteToNow(itemId: String): HotState = mutate { state, nowMs ->
        val target = state.activeItems.firstOrNull { it.id == itemId } ?: return@mutate state
        val archived = target.copy(
            stage = LifecycleStage.coldBuffer,
            updatedAtMs = nowMs,
            archivedAtMs = nowMs
        )
        archiveStore.insertOrUpdate(archived)
        state.copy(
            nowCard = state.nowCard.copy(
                title = target.text,
                steps = emptyList(),
                updatedAtMs = nowMs
            ),
            activeItems = state.activeItems.filterNot { it.id == itemId }
        )
    }

    fun updateSynthesis(topic: String, lines: List<String>): HotState = mutate { state, nowMs ->
        val cleanedLines = lines.map { it.trim() }.filter { it.isNotEmpty() }.take(SynthesisCard.MAX_LINES)
        state.copy(
            study = state.study.copy(
                synthesis = state.study.synthesis.copy(
                    topic = topic.trim(),
                    lines = cleanedLines,
                    updatedAtMs = nowMs
                )
            )
        )
    }

    fun clearSynthesis(): HotState = mutate { state, nowMs ->
        state.copy(
            study = state.study.copy(
                synthesis = SynthesisCard.empty(nowMs)
            )
        )
    }

    fun keepSynthesis(): CaptureResult {
        val state = loadAndSync()
        val synth = state.study.synthesis
        if (synth.isEmpty) {
            return CaptureResult(state, savedAsKeeper = false, savedItem = null)
        }
        val nowMs = nowProvider()
        val keeper = CaptureItem(
            id = nextId("synth", nowMs),
            kind = CaptureKind.studyScaffold,
            title = synth.topic.ifBlank { "Synthesis" },
            text = synth.lines.joinToString("\n").ifBlank { synth.topic },
            createdAtMs = nowMs,
            updatedAtMs = nowMs,
            stage = LifecycleStage.keeper,
            archivedAtMs = nowMs
        )
        archiveStore.insertOrUpdate(keeper)
        return CaptureResult(state, savedAsKeeper = true, savedItem = keeper)
    }

    fun upsertRecallPrompt(id: String? = null, question: String, answer: String): HotState {
        val q = question.trim()
        val a = answer.trim()
        if (q.isEmpty()) return loadAndSync()
        return mutate { state, nowMs ->
            val current = state.study.recallPrompts
            val existingIdx = if (id != null) current.indexOfFirst { it.id == id } else -1
            val nextPrompts = if (existingIdx >= 0) {
                current.toMutableList().apply {
                    this[existingIdx] = RecallPrompt(id = id!!, question = q, answer = a, updatedAtMs = nowMs)
                }
            } else if (current.size < StudyState.MAX_RECALL_PROMPTS) {
                current + RecallPrompt(
                    id = nextId("recall", nowMs),
                    question = q,
                    answer = a,
                    updatedAtMs = nowMs
                )
            } else {
                current
            }
            state.copy(study = state.study.copy(recallPrompts = nextPrompts))
        }
    }

    fun deleteRecallPrompt(id: String): HotState = mutate { state, _ ->
        state.copy(
            study = state.study.copy(
                recallPrompts = state.study.recallPrompts.filterNot { it.id == id }
            )
        )
    }

    fun addScaffold(title: String, body: String): HotState {
        val cleanTitle = title.trim()
        val cleanBody = body.trim()
        if (cleanTitle.isEmpty() && cleanBody.isEmpty()) return loadAndSync()
        return mutate { state, nowMs ->
            val item = CaptureItem(
                id = nextId("scaf", nowMs),
                kind = CaptureKind.studyScaffold,
                title = cleanTitle,
                text = cleanBody.ifEmpty { cleanTitle },
                createdAtMs = nowMs,
                updatedAtMs = nowMs,
                stage = LifecycleStage.active,
                archivedAtMs = null
            )
            state.copy(activeItems = listOf(item) + state.activeItems)
        }
    }

    fun searchKeepers(query: String, limit: Int = 50): List<CaptureItem> {
        return archiveStore.searchKeepers(query, limit)
    }

    fun searchColdBuffer(query: String, limit: Int = 50): List<CaptureItem> {
        return archiveStore.searchColdBuffer(query, limit)
    }

    fun countKeepers(): Int = archiveStore.countByStage(LifecycleStage.keeper)

    fun countColdBuffer(): Int = archiveStore.countByStage(LifecycleStage.coldBuffer)

    fun restoreFromArchive(itemId: String): HotState {
        val archived = archiveStore.findById(itemId) ?: return loadAndSync()
        archiveStore.deleteById(itemId)
        return mutate { state, nowMs ->
            val restored = archived.copy(
                stage = LifecycleStage.active,
                createdAtMs = nowMs,
                updatedAtMs = nowMs,
                archivedAtMs = null
            )
            state.copy(activeItems = listOf(restored) + state.activeItems)
        }
    }

    fun deleteArchivedItem(itemId: String) {
        archiveStore.deleteById(itemId)
    }

    private fun mutate(transform: (HotState, Long) -> HotState): HotState {
        val updated = hotStore.update(archiveStore, transform = transform)
        onMutated()
        return updated
    }

    companion object {
        val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()

        @Volatile
        private var instance: RamNotesRepository? = null

        fun getInstance(context: Context): RamNotesRepository {
            val appCtx = context.applicationContext
            return instance ?: synchronized(this) {
                instance ?: RamNotesRepository(
                    hotStore = HotStateStore(appCtx.filesDir),
                    archiveStore = ArchiveDatabaseHelper.getInstance(appCtx),
                    onMutated = { RamNotesWidgetProvider.updateAllWidgets(appCtx) }
                ).also { instance = it }
            }
        }
    }
}
