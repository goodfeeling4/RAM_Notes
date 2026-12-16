package com.ramnotes.ram_notes.data

import android.content.Context
import com.ramnotes.ram_notes.RamNotesWidgetProvider
import com.ramnotes.ram_notes.TimerWidgetProvider
import java.util.concurrent.atomic.AtomicInteger

class RamNotesRepository(
    private val hotStore: HotStateStore,
    private val onTasksMutated: () -> Unit = {},
    private val onTimerMutated: () -> Unit = {},
    private val nowProvider: () -> Long = { System.currentTimeMillis() }
) {
    private val seq = AtomicInteger(0)

    private fun nextId(prefix: String, nowMs: Long): String {
        val count = seq.incrementAndGet()
        return "${prefix}_${nowMs}_$count"
    }

    private fun normalizeSubTasks(raw: List<SubTask>, nowMs: Long): List<SubTask> {
        return raw.mapNotNull { sub ->
            val cleanTitle = sub.title.trim()
            if (cleanTitle.isEmpty()) {
                null
            } else {
                SubTask(
                    id = sub.id.ifBlank { nextId("sub", nowMs) },
                    title = cleanTitle,
                    takeTimeMinutes = sub.takeTimeMinutes.coerceAtLeast(1),
                    done = sub.done,
                    createdAtMs = if (sub.createdAtMs > 0L) sub.createdAtMs else nowMs
                )
            }
        }
    }

    fun addListener(listener: (HotState) -> Unit) = hotStore.addListener(listener)

    fun removeListener(listener: (HotState) -> Unit) = hotStore.removeListener(listener)

    fun loadState(): HotState = hotStore.read()

    fun addTask(
        title: String,
        description: String = "",
        takeTimeMinutes: Int = TaskNote.DEFAULT_TAKE_TIME_MINUTES,
        deadlineAtMs: Long,
        subtasks: List<SubTask> = emptyList()
    ): HotState {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return loadState()
        val cleanDesc = description.trim()
        val cleanMinutes = takeTimeMinutes.coerceAtLeast(1)
        return mutate { state, nowMs ->
            val note = TaskNote(
                id = nextId("task", nowMs),
                title = cleanTitle,
                description = cleanDesc,
                takeTimeMinutes = cleanMinutes,
                deadlineAtMs = deadlineAtMs,
                createdAtMs = nowMs,
                updatedAtMs = nowMs,
                isSubNotesVisible = false,
                subtasks = normalizeSubTasks(subtasks, nowMs)
            )
            state.copy(tasks = state.tasks + note)
        }
    }

    fun updateTask(
        taskId: String,
        title: String,
        description: String,
        takeTimeMinutes: Int,
        deadlineAtMs: Long,
        subtasks: List<SubTask> = emptyList()
    ): HotState {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return loadState()
        val cleanDesc = description.trim()
        val cleanMinutes = takeTimeMinutes.coerceAtLeast(1)
        return mutate { state, nowMs ->
            val nextTasks = state.tasks.map { task ->
                if (task.id == taskId) {
                    task.copy(
                        title = cleanTitle,
                        description = cleanDesc,
                        takeTimeMinutes = cleanMinutes,
                        deadlineAtMs = deadlineAtMs,
                        updatedAtMs = nowMs,
                        subtasks = normalizeSubTasks(subtasks, nowMs)
                    )
                } else {
                    task
                }
            }
            state.copy(tasks = nextTasks)
        }
    }

    fun deleteTask(taskId: String): HotState = mutate { state, _ ->
        state.copy(tasks = state.tasks.filterNot { it.id == taskId })
    }

    fun toggleTaskSubNotes(taskId: String): HotState = mutate { state, _ ->
        val nextTasks = state.tasks.map { task ->
            if (task.id == taskId && task.hasSubNotes) {
                task.copy(isSubNotesVisible = !task.isSubNotesVisible)
            } else {
                task
            }
        }
        state.copy(tasks = nextTasks)
    }

    fun toggleSubTaskDone(taskId: String, subTaskId: String): HotState = mutate { state, nowMs ->
        val nextTasks = state.tasks.map { task ->
            if (task.id == taskId) {
                val nextSubs = task.subtasks.map { sub ->
                    if (sub.id == subTaskId) sub.copy(done = !sub.done) else sub
                }
                task.copy(subtasks = nextSubs, updatedAtMs = nowMs)
            } else {
                task
            }
        }
        state.copy(tasks = nextTasks)
    }

    fun setTimerPreset(minutes: Int): HotState = mutateTimer { state, _ ->
        state.copy(timer = state.timer.reset(newDurationMinutes = minutes))
    }

    fun startTimerWithDuration(minutes: Int): HotState = mutateTimer { state, nowMs ->
        state.copy(timer = RunwayTimerState.initial(minutes.coerceAtLeast(1)).start(nowMs))
    }

    fun toggleTimerRunning(): HotState = mutateTimer { state, nowMs ->
        val timer = state.timer
        val nextTimer = if (timer.isRunning) {
            timer.pause(nowMs)
        } else {
            timer.start(nowMs)
        }
        state.copy(timer = nextTimer)
    }

    fun resetTimer(): HotState = mutateTimer { state, _ ->
        state.copy(timer = state.timer.reset())
    }

    fun completeTimerIfExpired(): HotState = mutateTimer { state, nowMs ->
        if (state.timer.isRunning && state.timer.isCompleted(nowMs)) {
            state.copy(timer = state.timer.pause(nowMs))
        } else {
            state
        }
    }

    private fun mutate(transform: (HotState, Long) -> HotState): HotState {
        val updated = hotStore.update(transform = transform)
        onTasksMutated()
        return updated
    }

    private fun mutateTimer(transform: (HotState, Long) -> HotState): HotState {
        val updated = hotStore.update(transform = transform)
        onTimerMutated()
        return updated
    }

    companion object {
        @Volatile
        private var instance: RamNotesRepository? = null

        fun getInstance(context: Context): RamNotesRepository {
            val appCtx = context.applicationContext
            return instance ?: synchronized(this) {
                instance ?: RamNotesRepository(
                    hotStore = HotStateStore(appCtx.filesDir),
                    onTasksMutated = { RamNotesWidgetProvider.updateTaskListWidgets(appCtx) },
                    onTimerMutated = { TimerWidgetProvider.updateTimerWidgets(appCtx) }
                ).also { instance = it }
            }
        }
    }
}
