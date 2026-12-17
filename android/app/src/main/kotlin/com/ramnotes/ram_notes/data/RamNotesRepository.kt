package com.ramnotes.ram_notes.data

import android.content.Context
import com.ramnotes.ram_notes.RamNotesWidgetProvider
import com.ramnotes.ram_notes.TimerWidgetProvider
import java.util.concurrent.atomic.AtomicInteger

class RamNotesRepository(
    private val hotStore: HotStateStore,
    private val dbHelper: RamNotesDbHelper? = null,
    private val onTasksMutated: () -> Unit = {},
    private val onTimerMutated: () -> Unit = {},
    private val onLocalAutoSync: () -> Unit = {},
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
                createdAtMs = nowMs,
                updatedAtMs = nowMs
            )
            createdBucket = bucket
            state.copy(buckets = state.buckets + bucket)
        }
        return updated to (createdBucket ?: updated.buckets.last())
    }

    fun renameBucket(bucketId: String, newName: String): HotState {
        val cleanName = newName.trim()
        if (cleanName.isEmpty()) return loadState()
        return mutate { state, nowMs ->
            var changed = false
            val nextBuckets = state.buckets.map { bucket ->
                if (bucket.id == bucketId && bucket.name != cleanName) {
                    changed = true
                    bucket.copy(name = cleanName, updatedAtMs = nowMs)
                } else {
                    bucket
                }
            }
            if (changed) state.copy(buckets = nextBuckets) else state
        }
    }

    fun deleteBucket(bucketId: String): HotState = mutate { state, nowMs ->
        if (state.buckets.size <= 1) return@mutate state
        val targetBucket = state.bucketById(bucketId) ?: return@mutate state
        val nextBuckets = state.buckets.filterNot { it.id == bucketId }
        val nextBindings = state.widgetBucketMap.filterValues { it != bucketId }
        val archivedEntries = targetBucket.tasks.map { task ->
            DeletedTaskEntry(
                task = task.copy(isSubNotesVisible = false),
                bucketId = targetBucket.id,
                bucketName = targetBucket.name,
                deletedAtMs = nowMs
            )
        }
        val nextHistory = state.activeDeletedHistory(nowMs) + archivedEntries
        val nextDelBuckets = state.deletedBuckets.filterNot { it.id == bucketId } +
            DeletedBucketTombstone(id = bucketId, deletedAtMs = nowMs)
        state.copy(
            buckets = nextBuckets,
            widgetBucketMap = nextBindings,
            deletedHistory = nextHistory,
            deletedBuckets = nextDelBuckets
        )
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

    fun deleteTask(taskId: String, bucketId: String? = null): HotState = mutate { state, nowMs ->
        val newlyDeleted = mutableListOf<DeletedTaskEntry>()
        val nextBuckets = state.buckets.map { bucket ->
            if (bucketId == null || bucket.id == bucketId) {
                val remaining = mutableListOf<TaskNote>()
                for (task in bucket.tasks) {
                    if (task.id == taskId) {
                        newlyDeleted.add(
                            DeletedTaskEntry(
                                task = task.copy(isSubNotesVisible = false),
                                bucketId = bucket.id,
                                bucketName = bucket.name,
                                deletedAtMs = nowMs
                            )
                        )
                    } else {
                        remaining.add(task)
                    }
                }
                bucket.copy(tasks = remaining)
            } else {
                bucket
            }
        }
        val activeHistory = state.activeDeletedHistory(nowMs)
        val nextHistory = if (newlyDeleted.isEmpty()) {
            activeHistory
        } else {
            val newIds = newlyDeleted.map { it.task.id }.toSet()
            activeHistory.filterNot { it.task.id in newIds } + newlyDeleted
        }
        state.copy(buckets = nextBuckets, deletedHistory = nextHistory)
    }

    fun restoreDeletedTask(taskId: String): HotState = mutate { state, nowMs ->
        val activeHistory = state.activeDeletedHistory(nowMs)
        val entry = activeHistory.firstOrNull { it.task.id == taskId } ?: return@mutate state
        val restoredTask = entry.task.copy(updatedAtMs = nowMs, isSubNotesVisible = false)
        val existingBucket = state.bucketById(entry.bucketId)
        val nextBuckets = if (existingBucket != null) {
            state.buckets.map { bucket ->
                if (bucket.id == existingBucket.id) {
                    val deduped = bucket.tasks.filterNot { it.id == restoredTask.id }
                    bucket.copy(tasks = deduped + restoredTask)
                } else {
                    bucket
                }
            }
        } else {
            state.buckets + TaskBucket(
                id = entry.bucketId.ifBlank { nextId("bucket", nowMs) },
                name = entry.bucketName.ifBlank { TaskBucket.DEFAULT_BUCKET_NAME },
                tasks = listOf(restoredTask),
                createdAtMs = nowMs
            )
        }
        state.copy(
            buckets = nextBuckets,
            deletedHistory = activeHistory.filterNot { it.task.id == taskId }
        )
    }

    fun permanentlyDeleteHistoryTask(taskId: String): HotState = mutate { state, nowMs ->
        val activeHistory = state.activeDeletedHistory(nowMs)
        val nextHistory = activeHistory.filterNot { it.task.id == taskId }
        if (nextHistory.size == state.deletedHistory.size) {
            state
        } else {
            val nextPurged = state.purgedTasks.filterNot { it.taskId == taskId } +
                PurgedTaskTombstone(taskId = taskId, purgedAtMs = nowMs)
            state.copy(deletedHistory = nextHistory, purgedTasks = nextPurged)
        }
    }

    fun clearDeletedHistory(bucketId: String? = null): HotState = mutate { state, nowMs ->
        val activeHistory = state.activeDeletedHistory(nowMs)
        val removedIds = activeHistory
            .filter { bucketId == null || it.bucketId == bucketId }
            .map { it.task.id }
            .toSet()
        val nextHistory = if (bucketId == null) {
            emptyList()
        } else {
            activeHistory.filterNot { it.bucketId == bucketId }
        }
        val nextPurged = state.purgedTasks.filterNot { it.taskId in removedIds } +
            removedIds.map { PurgedTaskTombstone(taskId = it, purgedAtMs = nowMs) }
        state.copy(deletedHistory = nextHistory, purgedTasks = nextPurged)
    }

    fun toggleDeletedTaskSubNotes(taskId: String): HotState = mutate { state, nowMs ->
        val activeHistory = state.activeDeletedHistory(nowMs)
        val nextHistory = activeHistory.map { entry ->
            if (entry.task.id == taskId && entry.task.hasSubNotes) {
                entry.copy(task = entry.task.copy(isSubNotesVisible = !entry.task.isSubNotesVisible))
            } else {
                entry
            }
        }
        state.copy(deletedHistory = nextHistory)
    }

    fun pruneExpiredDeletedHistory(): HotState = mutate { state, nowMs ->
        val activeHistory = state.activeDeletedHistory(nowMs)
        if (activeHistory.size == state.deletedHistory.size) {
            state
        } else {
            state.copy(deletedHistory = activeHistory)
        }
    }

    fun getMeta(key: String): String? = dbHelper?.getMeta(key)

    fun setMeta(key: String, value: String) {
        dbHelper?.setMeta(key, value)
    }

    fun listTrustedPeers(): List<RamNotesDbHelper.TrustedPeer> =
        dbHelper?.listTrustedPeers().orEmpty()

    fun getTrustedPeerKeys(deviceId: String): Pair<String, String>? =
        dbHelper?.getTrustedPeerKeys(deviceId)

    fun getTrustedPeerPubKey(deviceId: String): String? =
        dbHelper?.getTrustedPeerPubKey(deviceId)

    fun upsertTrustedPeer(peer: RamNotesDbHelper.TrustedPeer) {
        dbHelper?.upsertTrustedPeer(peer)
    }

    fun revokeTrustedPeer(deviceId: String) {
        dbHelper?.revokeTrustedPeer(deviceId)
    }

    fun regenerateDeviceKeys() {
        dbHelper?.clearTrustedPeers()
        DeviceIdentity.regenerate()
    }

    fun checkAndRecordNonce(nonce: String, nowMs: Long, ttlMs: Long): Boolean =
        dbHelper?.checkAndRecordNonce(nonce, nowMs, ttlMs) ?: true

    fun mergeRemoteState(remote: HotState): HotState {
        val updated = hotStore.update { state, nowMs ->
            state.mergeWith(remote, nowMs)
        }
        onTasksMutated()
        onTimerMutated()
        return updated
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
        onLocalAutoSync()
        return updated
    }

    private fun mutateTimer(transform: (HotState, Long) -> HotState): HotState {
        val updated = hotStore.update(transform = transform)
        onTimerMutated()
        onLocalAutoSync()
        return updated
    }

    companion object {
        @Volatile
        private var instance: RamNotesRepository? = null

        fun getInstance(context: Context): RamNotesRepository {
            val appCtx = context.applicationContext
            return instance ?: synchronized(this) {
                instance ?: run {
                    lateinit var repoRef: RamNotesRepository
                    val dbHelper = RamNotesDbHelper(appCtx)
                    repoRef = RamNotesRepository(
                        hotStore = HotStateStore(appCtx.filesDir, dbHelper = dbHelper),
                        dbHelper = dbHelper,
                        onTasksMutated = { RamNotesWidgetProvider.updateTaskListWidgets(appCtx) },
                        onTimerMutated = { TimerWidgetProvider.updateTimerWidgets(appCtx) },
                        onLocalAutoSync = { LanSyncManager.triggerAutoPush(appCtx, repoRef) }
                    )
                    repoRef
                }.also { instance = it }
            }
        }
    }
}
