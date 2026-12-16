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

    fun addBucket(name: String): HotState = createBucket(name).first

    fun createBucket(name: String): Pair<HotState, TaskBucket> {
        val cleanName = name.trim()
        var createdBucket: TaskBucket? = null
        val updated = mutate { state, nowMs ->
            val resolvedName = cleanName.ifEmpty { "Bucket ${state.buckets.size + 1}" }
            val bucket = TaskBucket(
                id = nextId("bucket", nowMs),
                name = resolvedName,
                tasks = emptyList(),
                createdAtMs = nowMs
            )
            createdBucket = bucket
            state.copy(buckets = state.buckets + bucket)
        }
        return updated to (createdBucket ?: updated.buckets.last())
    }

    fun renameBucket(bucketId: String, newName: String): HotState {
        val cleanName = newName.trim()
        if (cleanName.isEmpty()) return loadState()
        return mutate { state, _ ->
            var changed = false
            val nextBuckets = state.buckets.map { bucket ->
                if (bucket.id == bucketId && bucket.name != cleanName) {
                    changed = true
                    bucket.copy(name = cleanName)
                } else {
                    bucket
                }
            }
            if (changed) state.copy(buckets = nextBuckets) else state
        }
    }

    fun deleteBucket(bucketId: String): HotState = mutate { state, _ ->
        if (state.buckets.size <= 1) return@mutate state
        val nextBuckets = state.buckets.filterNot { it.id == bucketId }
        if (nextBuckets.size == state.buckets.size) return@mutate state
        val nextBindings = state.widgetBucketMap.filterValues { it != bucketId }
        state.copy(buckets = nextBuckets, widgetBucketMap = nextBindings)
    }

    fun bindWidgetToBucket(appWidgetId: Int, bucketId: String): HotState {
        if (appWidgetId == 0) return loadState()
        return mutate { state, _ ->
            if (state.bucketById(bucketId) == null) return@mutate state
            if (state.widgetBucketMap[appWidgetId] == bucketId) return@mutate state
            state.copy(widgetBucketMap = state.widgetBucketMap + (appWidgetId to bucketId))
        }
    }

    fun unbindWidgets(appWidgetIds: IntArray): HotState {
        if (appWidgetIds.isEmpty()) return loadState()
        val idSet = appWidgetIds.toSet()
        return mutate { state, _ ->
            val nextBindings = state.widgetBucketMap.filterKeys { it !in idSet }
            if (nextBindings.size == state.widgetBucketMap.size) state else state.copy(widgetBucketMap = nextBindings)
        }
    }

    fun addTask(
        title: String,
        description: String = "",
        takeTimeMinutes: Int = TaskNote.DEFAULT_TAKE_TIME_MINUTES,
        deadlineAtMs: Long,
        subtasks: List<SubTask> = emptyList(),
        bucketId: String? = null
    ): HotState {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return loadState()
        val cleanDesc = description.trim()
        val cleanMinutes = takeTimeMinutes.coerceAtLeast(1)
        return mutate { state, nowMs ->
            val targetBucket = state.bucketOrDefault(bucketId)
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
            val nextBuckets = state.buckets.map { bucket ->
                if (bucket.id == targetBucket.id) {
                    bucket.copy(tasks = bucket.tasks + note)
                } else {
                    bucket
                }
            }
            state.copy(buckets = nextBuckets)
        }
    }

    fun updateTask(
        taskId: String,
        title: String,
        description: String,
        takeTimeMinutes: Int,
        deadlineAtMs: Long,
        subtasks: List<SubTask> = emptyList(),
        targetBucketId: String? = null
    ): HotState {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return loadState()
        val cleanDesc = description.trim()
        val cleanMinutes = takeTimeMinutes.coerceAtLeast(1)
        return mutate { state, nowMs ->
            val sourceBucket = state.findBucketContainingTask(taskId) ?: return@mutate state
            val resolvedTargetId = targetBucketId?.takeIf { state.bucketById(it) != null } ?: sourceBucket.id
            val existingTask = sourceBucket.tasks.firstOrNull { it.id == taskId } ?: return@mutate state
            val updatedTask = existingTask.copy(
                title = cleanTitle,
                description = cleanDesc,
                takeTimeMinutes = cleanMinutes,
                deadlineAtMs = deadlineAtMs,
                updatedAtMs = nowMs,
                subtasks = normalizeSubTasks(subtasks, nowMs)
            )

            val nextBuckets = if (resolvedTargetId == sourceBucket.id) {
                state.buckets.map { bucket ->
                    if (bucket.id == sourceBucket.id) {
                        bucket.copy(tasks = bucket.tasks.map { if (it.id == taskId) updatedTask else it })
                    } else {
                        bucket
                    }
                }
            } else {
                state.buckets.map { bucket ->
                    when (bucket.id) {
                        sourceBucket.id -> bucket.copy(tasks = bucket.tasks.filterNot { it.id == taskId })
                        resolvedTargetId -> bucket.copy(tasks = bucket.tasks + updatedTask)
                        else -> bucket
                    }
                }
            }
            state.copy(buckets = nextBuckets)
        }
    }

    fun deleteTask(taskId: String, bucketId: String? = null): HotState = mutate { state, _ ->
        val nextBuckets = state.buckets.map { bucket ->
            if (bucketId == null || bucket.id == bucketId) {
                bucket.copy(tasks = bucket.tasks.filterNot { it.id == taskId })
            } else {
                bucket
            }
        }
        state.copy(buckets = nextBuckets)
    }

    fun toggleTaskSubNotes(taskId: String, bucketId: String? = null): HotState = mutate { state, _ ->
        val nextBuckets = state.buckets.map { bucket ->
            if (bucketId == null || bucket.id == bucketId) {
                val nextTasks = bucket.tasks.map { task ->
                    if (task.id == taskId && task.hasSubNotes) {
                        task.copy(isSubNotesVisible = !task.isSubNotesVisible)
                    } else {
                        task
                    }
                }
                bucket.copy(tasks = nextTasks)
            } else {
                bucket
            }
        }
        state.copy(buckets = nextBuckets)
    }

    fun toggleSubTaskDone(
        taskId: String,
        subTaskId: String,
        bucketId: String? = null
    ): HotState = mutate { state, nowMs ->
        val nextBuckets = state.buckets.map { bucket ->
            if (bucketId == null || bucket.id == bucketId) {
                val nextTasks = bucket.tasks.map { task ->
                    if (task.id == taskId) {
                        val nextSubs = task.subtasks.map { sub ->
                            if (sub.id == subTaskId) sub.copy(done = !sub.done) else sub
                        }
                        task.copy(subtasks = nextSubs, updatedAtMs = nowMs)
                    } else {
                        task
                    }
                }
                bucket.copy(tasks = nextTasks)
            } else {
                bucket
            }
        }
        state.copy(buckets = nextBuckets)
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
