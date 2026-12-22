package com.ramnotes.ram_notes.data

import android.content.Context
import com.ramnotes.ram_notes.RamNotesWidgetProvider
import com.ramnotes.ram_notes.TimerWidgetProvider
import org.json.JSONObject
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
    private val fallbackMeta = mutableMapOf<String, String>()

    private fun nextId(prefix: String, nowMs: Long): String {
        val count = seq.incrementAndGet()
        return "${prefix}_${nowMs}_$count"
    }

    private fun normalizeSubTasks(
        raw: List<SubTask>,
        nowMs: Long,
        existingSubs: Map<String, SubTask> = emptyMap()
    ): List<SubTask> {
        return raw.mapNotNull { sub ->
            val cleanTitle = sub.title.trim()
            if (cleanTitle.isEmpty()) {
                null
            } else {
                val resolvedId = sub.id.ifBlank { nextId("sub", nowMs) }
                val cleanMins = sub.takeTimeMinutes.coerceAtLeast(1)
                val prev = existingSubs[resolvedId]
                if (prev == null) {
                    val created = if (sub.createdAtMs > 0L) sub.createdAtMs else nowMs
                    SubTask(
                        id = resolvedId,
                        title = cleanTitle,
                        takeTimeMinutes = cleanMins,
                        done = sub.done,
                        createdAtMs = created,
                        updatedAtMs = nowMs,
                        titleUpdatedAtMs = nowMs,
                        takeTimeUpdatedAtMs = nowMs,
                        doneUpdatedAtMs = nowMs,
                        mdFileName = sub.mdFileName,
                        mdContent = sub.mdContent,
                        mdUpdatedAtMs = sub.mdUpdatedAtMs
                    )
                } else {
                    val titleTs = if (cleanTitle != prev.title) nowMs else prev.effectiveTitleTs()
                    val timeTs = if (cleanMins != prev.takeTimeMinutes) nowMs else prev.effectiveTakeTimeTs()
                    val doneTs = if (sub.done != prev.done) nowMs else prev.effectiveDoneTs()
                    val (mdName, mdBody, mdTs) = if (sub.mdUpdatedAtMs > prev.mdUpdatedAtMs) {
                        Triple(sub.mdFileName, sub.mdContent, sub.mdUpdatedAtMs)
                    } else {
                        Triple(prev.mdFileName, prev.mdContent, prev.mdUpdatedAtMs)
                    }
                    val updatedTs = maxOf(prev.updatedAtMs, titleTs, timeTs, doneTs, mdTs)
                    SubTask(
                        id = resolvedId,
                        title = cleanTitle,
                        takeTimeMinutes = cleanMins,
                        done = sub.done,
                        createdAtMs = if (prev.createdAtMs > 0L) prev.createdAtMs else nowMs,
                        updatedAtMs = updatedTs,
                        titleUpdatedAtMs = titleTs,
                        takeTimeUpdatedAtMs = timeTs,
                        doneUpdatedAtMs = doneTs,
                        mdFileName = mdName,
                        mdContent = mdBody,
                        mdUpdatedAtMs = mdTs
                    )
                }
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
            val hasExplicitOrder = state.buckets.any { it.orderUpdatedAtMs > 0L }
            val nextSortOrder = if (hasExplicitOrder) {
                (state.buckets.maxOfOrNull { it.sortOrder } ?: -1) + 1
            } else {
                0
            }
            val bucket = TaskBucket(
                id = nextId("bucket", nowMs),
                name = resolvedName,
                tasks = emptyList(),
                createdAtMs = nowMs,
                updatedAtMs = nowMs,
                nameUpdatedAtMs = nowMs,
                sortOrder = nextSortOrder,
                orderUpdatedAtMs = if (hasExplicitOrder) nowMs else 0L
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
                    bucket.copy(
                        name = cleanName,
                        updatedAtMs = maxOf(bucket.updatedAtMs, nowMs),
                        nameUpdatedAtMs = nowMs
                    )
                } else {
                    bucket
                }
            }
            if (changed) state.copy(buckets = nextBuckets) else state
        }
    }

    fun reorderBuckets(orderedBucketIds: List<String>): HotState {
        return mutate { state, nowMs ->
            val byId = state.buckets.associateBy { it.id }
            val next = mutableListOf<TaskBucket>()
            val seen = mutableSetOf<String>()
            for (id in orderedBucketIds) {
                val bucket = byId[id] ?: continue
                if (seen.add(id)) {
                    next.add(bucket)
                }
            }
            for (bucket in state.buckets) {
                if (seen.add(bucket.id)) {
                    next.add(bucket)
                }
            }
            if (next.map { it.id } == state.buckets.map { it.id }) {
                return@mutate state
            }
            val stamped = next.mapIndexed { idx, bucket ->
                bucket.copy(
                    sortOrder = idx,
                    orderUpdatedAtMs = nowMs,
                    updatedAtMs = maxOf(bucket.updatedAtMs, nowMs)
                )
            }
            state.copy(buckets = stamped)
        }
    }

    fun deleteBucket(bucketId: String): HotState = mutate { state, nowMs ->
        if (state.buckets.size <= 1) return@mutate state
        val targetBucket = state.bucketById(bucketId) ?: return@mutate state
        if (targetBucket.tasks.any { it.isPinned }) return@mutate state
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
        bucketId: String? = null,
        manualTakeTime: Boolean = false,
        isImportant: Boolean = false,
        isPinned: Boolean = false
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
                manualTakeTime = manualTakeTime,
                deadlineAtMs = deadlineAtMs,
                createdAtMs = nowMs,
                updatedAtMs = nowMs,
                titleUpdatedAtMs = nowMs,
                descriptionUpdatedAtMs = nowMs,
                takeTimeUpdatedAtMs = nowMs,
                deadlineUpdatedAtMs = nowMs,
                bucketUpdatedAtMs = nowMs,
                isImportant = isImportant,
                importantUpdatedAtMs = nowMs,
                isPinned = isPinned,
                pinnedUpdatedAtMs = nowMs,
                isSubNotesVisible = false,
                subtasks = normalizeSubTasks(subtasks, nowMs)
            )
            val nextBuckets = state.buckets.map { bucket ->
                if (bucket.id == targetBucket.id) {
                    bucket.copy(
                        tasks = bucket.tasks + note,
                        updatedAtMs = maxOf(bucket.updatedAtMs, nowMs)
                    )
                } else {
                    bucket
                }
            }
            state.copy(
                buckets = nextBuckets,
                deletedBuckets = state.deletedBuckets.filterNot { it.id == targetBucket.id }
            )
        }
    }

    fun updateTask(
        taskId: String,
        title: String,
        description: String,
        takeTimeMinutes: Int,
        deadlineAtMs: Long,
        subtasks: List<SubTask> = emptyList(),
        targetBucketId: String? = null,
        manualTakeTime: Boolean? = null,
        isImportant: Boolean? = null,
        isPinned: Boolean? = null
    ): HotState {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return loadState()
        val cleanDesc = description.trim()
        val cleanMinutes = takeTimeMinutes.coerceAtLeast(1)
        return mutate { state, nowMs ->
            val sourceBucket = state.findBucketContainingTask(taskId) ?: return@mutate state
            val resolvedTargetId = targetBucketId?.takeIf { state.bucketById(it) != null } ?: sourceBucket.id
            val existingTask = sourceBucket.tasks.firstOrNull { it.id == taskId } ?: return@mutate state

            val resolvedManual = manualTakeTime ?: existingTask.manualTakeTime
            val resolvedImportant = isImportant ?: existingTask.isImportant
            val resolvedPinned = isPinned ?: existingTask.isPinned
            val titleTs = if (cleanTitle != existingTask.title) nowMs else existingTask.effectiveTitleTs()
            val descTs = if (cleanDesc != existingTask.description) nowMs else existingTask.effectiveDescriptionTs()
            val timeTs = if (cleanMinutes != existingTask.takeTimeMinutes || resolvedManual != existingTask.manualTakeTime) {
                nowMs
            } else {
                existingTask.effectiveTakeTimeTs()
            }
            val deadlineTs = if (deadlineAtMs != existingTask.deadlineAtMs) nowMs else existingTask.effectiveDeadlineTs()
            val bucketTs = if (resolvedTargetId != sourceBucket.id) nowMs else existingTask.effectiveBucketTs()
            val importantTs = if (resolvedImportant != existingTask.isImportant) nowMs else existingTask.effectiveImportantTs()
            val pinnedTs = if (resolvedPinned != existingTask.isPinned) nowMs else existingTask.effectivePinnedTs()

            val prevSubsMap = existingTask.subtasks.associateBy { it.id }
            val nextSubtasks = normalizeSubTasks(subtasks, nowMs, prevSubsMap)
            val keptSubIds = nextSubtasks.map { it.id }.toSet()
            val delSubsMap = existingTask.deletedSubtasks
                .filterNot { it.id in keptSubIds }
                .associate { it.id to it.deletedAtMs }
                .toMutableMap()
            for (oldSub in existingTask.subtasks) {
                if (oldSub.id !in keptSubIds) {
                    val prevDel = delSubsMap[oldSub.id]
                    delSubsMap[oldSub.id] = if (prevDel == null) nowMs else maxOf(prevDel, nowMs)
                }
            }
            val nextDelSubtasks = delSubsMap.entries
                .map { DeletedSubTaskTombstone(it.key, it.value) }
                .sortedBy { it.id }

            var nextUpdated = maxOf(
                existingTask.updatedAtMs,
                titleTs,
                descTs,
                timeTs,
                deadlineTs,
                bucketTs,
                importantTs,
                pinnedTs,
                existingTask.subNotesVisibleUpdatedAtMs,
                existingTask.mdUpdatedAtMs
            )
            for (s in nextSubtasks) nextUpdated = maxOf(nextUpdated, s.effectiveUpdatedAtMs())
            for (ds in nextDelSubtasks) nextUpdated = maxOf(nextUpdated, ds.deletedAtMs)

            val updatedTask = existingTask.copy(
                title = cleanTitle,
                description = cleanDesc,
                takeTimeMinutes = cleanMinutes,
                manualTakeTime = resolvedManual,
                deadlineAtMs = deadlineAtMs,
                updatedAtMs = nextUpdated,
                titleUpdatedAtMs = titleTs,
                descriptionUpdatedAtMs = descTs,
                takeTimeUpdatedAtMs = timeTs,
                deadlineUpdatedAtMs = deadlineTs,
                bucketUpdatedAtMs = bucketTs,
                isImportant = resolvedImportant,
                importantUpdatedAtMs = importantTs,
                isPinned = resolvedPinned,
                pinnedUpdatedAtMs = pinnedTs,
                subtasks = nextSubtasks,
                deletedSubtasks = nextDelSubtasks
            )

            val nextBuckets = if (resolvedTargetId == sourceBucket.id) {
                state.buckets.map { bucket ->
                    if (bucket.id == sourceBucket.id) {
                        bucket.copy(
                            tasks = bucket.tasks.map { if (it.id == taskId) updatedTask else it },
                            updatedAtMs = maxOf(bucket.updatedAtMs, nowMs)
                        )
                    } else {
                        bucket
                    }
                }
            } else {
                state.buckets.map { bucket ->
                    when (bucket.id) {
                        sourceBucket.id -> bucket.copy(tasks = bucket.tasks.filterNot { it.id == taskId })
                        resolvedTargetId -> bucket.copy(
                            tasks = bucket.tasks + updatedTask,
                            updatedAtMs = maxOf(bucket.updatedAtMs, nowMs)
                        )
                        else -> bucket
                    }
                }
            }
            state.copy(
                buckets = nextBuckets,
                deletedBuckets = state.deletedBuckets.filterNot { it.id == resolvedTargetId }
            )
        }
    }

    fun deleteTask(taskId: String, bucketId: String? = null): HotState = mutate { state, nowMs ->
        val newlyDeleted = mutableListOf<DeletedTaskEntry>()
        val nextBuckets = state.buckets.map { bucket ->
            if (bucketId == null || bucket.id == bucketId) {
                val remaining = mutableListOf<TaskNote>()
                for (task in bucket.tasks) {
                    if (task.id == taskId && !task.isPinned) {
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
        val restoredTask = entry.task.copy(
            updatedAtMs = maxOf(entry.task.updatedAtMs, nowMs),
            bucketUpdatedAtMs = maxOf(entry.task.bucketUpdatedAtMs, nowMs),
            isSubNotesVisible = false,
            subNotesVisibleUpdatedAtMs = nowMs
        )
        val existingBucket = state.bucketById(entry.bucketId)
        val nextBuckets = if (existingBucket != null) {
            state.buckets.map { bucket ->
                if (bucket.id == existingBucket.id) {
                    val deduped = bucket.tasks.filterNot { it.id == restoredTask.id }
                    bucket.copy(
                        tasks = deduped + restoredTask,
                        updatedAtMs = maxOf(bucket.updatedAtMs, nowMs)
                    )
                } else {
                    bucket
                }
            }
        } else {
            val hasExplicitOrder = state.buckets.any { it.orderUpdatedAtMs > 0L }
            val nextSortOrder = if (hasExplicitOrder) {
                (state.buckets.maxOfOrNull { it.sortOrder } ?: -1) + 1
            } else {
                0
            }
            state.buckets + TaskBucket(
                id = entry.bucketId.ifBlank { nextId("bucket", nowMs) },
                name = entry.bucketName.ifBlank { TaskBucket.DEFAULT_BUCKET_NAME },
                tasks = listOf(restoredTask),
                createdAtMs = nowMs,
                updatedAtMs = nowMs,
                nameUpdatedAtMs = nowMs,
                sortOrder = nextSortOrder,
                orderUpdatedAtMs = if (hasExplicitOrder) nowMs else 0L
            )
        }
        state.copy(
            buckets = nextBuckets,
            deletedHistory = activeHistory.filterNot { it.task.id == taskId },
            deletedBuckets = state.deletedBuckets.filterNot { it.id == entry.bucketId }
        )
    }

    fun permanentlyDeleteHistoryTask(taskId: String): HotState = mutate { state, nowMs ->
        val activeHistory = state.activeDeletedHistory(nowMs)
        val target = activeHistory.firstOrNull { it.task.id == taskId }
        if (target == null || target.task.isPinned) {
            return@mutate state
        }
        val nextHistory = activeHistory.filterNot { it.task.id == taskId }
        val nextPurged = state.purgedTasks.filterNot { it.taskId == taskId } +
            PurgedTaskTombstone(taskId = taskId, purgedAtMs = nowMs)
        state.copy(deletedHistory = nextHistory, purgedTasks = nextPurged)
    }

    fun clearDeletedHistory(bucketId: String? = null): HotState = mutate { state, nowMs ->
        val activeHistory = state.activeDeletedHistory(nowMs)
        val removedIds = activeHistory
            .filter { !it.task.isPinned && (bucketId == null || it.bucketId == bucketId) }
            .map { it.task.id }
            .toSet()
        if (removedIds.isEmpty()) {
            return@mutate state
        }
        val nextHistory = activeHistory.filterNot { it.task.id in removedIds }
        val nextPurged = state.purgedTasks.filterNot { it.taskId in removedIds } +
            removedIds.map { PurgedTaskTombstone(taskId = it, purgedAtMs = nowMs) }
        state.copy(deletedHistory = nextHistory, purgedTasks = nextPurged)
    }

    fun toggleTaskPinned(taskId: String, bucketId: String? = null): HotState = mutate(
        syncMdToDisk = false,
        fastDbWrite = { db, st -> db.updateTaskPinnedFast(taskId, st) }
    ) { state, nowMs ->
        val touchedBucketIds = mutableSetOf<String>()
        val nextBuckets = state.buckets.map { bucket ->
            if (bucketId == null || bucket.id == bucketId) {
                var matched = false
                val nextTasks = bucket.tasks.map { task ->
                    if (task.id == taskId) {
                        matched = true
                        task.copy(
                            isPinned = !task.isPinned,
                            pinnedUpdatedAtMs = nowMs,
                            updatedAtMs = maxOf(task.updatedAtMs, nowMs)
                        )
                    } else {
                        task
                    }
                }
                if (matched) {
                    touchedBucketIds.add(bucket.id)
                    bucket.copy(tasks = nextTasks, updatedAtMs = maxOf(bucket.updatedAtMs, nowMs))
                } else {
                    bucket
                }
            } else {
                bucket
            }
        }
        if (touchedBucketIds.isEmpty()) {
            state
        } else {
            state.copy(
                buckets = nextBuckets,
                deletedBuckets = state.deletedBuckets.filterNot { it.id in touchedBucketIds }
            )
        }
    }

    fun toggleDeletedTaskPinned(taskId: String): HotState = mutate { state, nowMs ->
        val activeHistory = state.activeDeletedHistory(nowMs)
        var changed = false
        val nextHistory = activeHistory.map { entry ->
            if (entry.task.id == taskId) {
                changed = true
                entry.copy(
                    task = entry.task.copy(
                        isPinned = !entry.task.isPinned,
                        pinnedUpdatedAtMs = nowMs,
                        updatedAtMs = maxOf(entry.task.updatedAtMs, nowMs)
                    )
                )
            } else {
                entry
            }
        }
        if (changed) state.copy(deletedHistory = nextHistory) else state
    }

    fun toggleDeletedTaskSubNotes(taskId: String): HotState = mutate(syncMdToDisk = false) { state, nowMs ->
        val activeHistory = state.activeDeletedHistory(nowMs)
        var changed = false
        val nextHistory = activeHistory.map { entry ->
            if (entry.task.id == taskId && entry.task.hasSubNotes) {
                changed = true
                entry.copy(
                    task = entry.task.copy(
                        isSubNotesVisible = !entry.task.isSubNotesVisible,
                        subNotesVisibleUpdatedAtMs = nowMs,
                        updatedAtMs = maxOf(entry.task.updatedAtMs, nowMs)
                    )
                )
            } else {
                entry
            }
        }
        if (changed) state.copy(deletedHistory = nextHistory) else state
    }

    fun pruneExpiredDeletedHistory(): HotState = mutate { state, nowMs ->
        val activeHistory = state.activeDeletedHistory(nowMs)
        val activeDelBuckets = state.deletedBuckets.filter { nowMs - it.deletedAtMs < DeletedTaskEntry.RETENTION_MS }
        val activePurgedTasks = state.purgedTasks.filter { nowMs - it.purgedAtMs < DeletedTaskEntry.RETENTION_MS }
        val activeUnlinkedMd = state.activeUnlinkedMdHistory(nowMs)
        val activePurgedUnlinked = state.purgedUnlinkedMd.filter { nowMs - it.purgedAtMs < DeletedTaskEntry.RETENTION_MS }
        if (activeHistory.size == state.deletedHistory.size &&
            activeDelBuckets.size == state.deletedBuckets.size &&
            activePurgedTasks.size == state.purgedTasks.size &&
            activeUnlinkedMd.size == state.unlinkedMdHistory.size &&
            activePurgedUnlinked.size == state.purgedUnlinkedMd.size
        ) {
            state
        } else {
            state.copy(
                deletedHistory = activeHistory,
                deletedBuckets = activeDelBuckets,
                purgedTasks = activePurgedTasks,
                unlinkedMdHistory = activeUnlinkedMd,
                purgedUnlinkedMd = activePurgedUnlinked
            )
        }
    }

    private fun mdFileStem(fileName: String): String {
        val trimmed = fileName.trim()
        val lower = trimmed.lowercase()
        val stem = when {
            lower.endsWith(".markdown") -> trimmed.dropLast(".markdown".length)
            lower.endsWith(".md") -> trimmed.dropLast(".md".length)
            else -> trimmed
        }.trim()
        return stem.ifBlank { "Restored Note" }
    }

    private fun buildUnlinkedMdEntry(
        fileName: String,
        content: String,
        bucketId: String,
        bucketName: String,
        taskId: String,
        taskTitle: String,
        subtaskId: String = "",
        subtaskTitle: String = "",
        nowMs: Long
    ): UnlinkedMdEntry {
        val fallbackTitle = subtaskTitle.ifBlank { taskTitle }
        val cleanName = MarkdownFileStore.sanitizeFileName(fileName, fallbackTitle)
        return UnlinkedMdEntry(
            id = nextId("umd", nowMs),
            fileName = cleanName,
            content = content,
            bucketId = bucketId,
            bucketName = bucketName,
            taskId = taskId,
            taskTitle = taskTitle,
            subtaskId = subtaskId,
            subtaskTitle = subtaskTitle,
            isPinned = false,
            pinnedUpdatedAtMs = 0L,
            unlinkedAtMs = nowMs
        )
    }

    fun toggleUnlinkedMdPinned(id: String): HotState = mutate { state, nowMs ->
        val active = state.activeUnlinkedMdHistory(nowMs)
        var changed = false
        val next = active.map { entry ->
            if (entry.id == id) {
                changed = true
                entry.copy(
                    isPinned = !entry.isPinned,
                    pinnedUpdatedAtMs = nowMs
                )
            } else {
                entry
            }
        }
        if (changed) state.copy(unlinkedMdHistory = next) else state
    }

    fun permanentlyDeleteUnlinkedMd(id: String): HotState = mutate { state, nowMs ->
        val active = state.activeUnlinkedMdHistory(nowMs)
        val target = active.firstOrNull { it.id == id }
        if (target == null || target.isPinned) {
            return@mutate state
        }
        val next = active.filterNot { it.id == id }
        val nextPurged = state.purgedUnlinkedMd.filterNot { it.id == id } +
            PurgedUnlinkedMdTombstone(id = id, purgedAtMs = nowMs)
        state.copy(unlinkedMdHistory = next, purgedUnlinkedMd = nextPurged)
    }

    fun restoreUnlinkedMd(id: String): HotState = mutate { state, nowMs ->
        val active = state.activeUnlinkedMdHistory(nowMs)
        val entry = active.firstOrNull { it.id == id } ?: return@mutate state
        var nextUnlinked = active.filterNot { it.id == id }
        val nextPurged = state.purgedUnlinkedMd.filterNot { it.id == id } +
            PurgedUnlinkedMdTombstone(id = id, purgedAtMs = nowMs)

        val targetBucket = state.bucketById(entry.bucketId)?.takeIf { b ->
            b.tasks.any { it.id == entry.taskId }
        } ?: state.buckets.firstOrNull { b ->
            b.tasks.any { it.id == entry.taskId }
        }

        if (targetBucket != null) {
            val displaced = mutableListOf<UnlinkedMdEntry>()
            val nextBuckets = state.buckets.map { bucket ->
                if (bucket.id != targetBucket.id) {
                    bucket
                } else {
                    val nextTasks = bucket.tasks.map { task ->
                        if (task.id != entry.taskId) {
                            task
                        } else if (entry.subtaskId.isBlank()) {
                            if (task.hasMarkdown) {
                                displaced.add(
                                    buildUnlinkedMdEntry(
                                        fileName = task.mdFileName,
                                        content = task.mdContent,
                                        bucketId = bucket.id,
                                        bucketName = bucket.name,
                                        taskId = task.id,
                                        taskTitle = task.title,
                                        nowMs = nowMs
                                    )
                                )
                            }
                            task.copy(
                                mdFileName = entry.fileName,
                                mdContent = entry.content,
                                mdUpdatedAtMs = nowMs,
                                updatedAtMs = maxOf(task.updatedAtMs, nowMs)
                            )
                        } else {
                            val existingSub = task.subtasks.firstOrNull { it.id == entry.subtaskId }
                            val nextSubs = if (existingSub != null) {
                                task.subtasks.map { sub ->
                                    if (sub.id == entry.subtaskId) {
                                        if (sub.hasMarkdown) {
                                            displaced.add(
                                                buildUnlinkedMdEntry(
                                                    fileName = sub.mdFileName,
                                                    content = sub.mdContent,
                                                    bucketId = bucket.id,
                                                    bucketName = bucket.name,
                                                    taskId = task.id,
                                                    taskTitle = task.title,
                                                    subtaskId = sub.id,
                                                    subtaskTitle = sub.title,
                                                    nowMs = nowMs
                                                )
                                            )
                                        }
                                        sub.copy(
                                            mdFileName = entry.fileName,
                                            mdContent = entry.content,
                                            mdUpdatedAtMs = nowMs,
                                            updatedAtMs = maxOf(sub.updatedAtMs, nowMs)
                                        )
                                    } else {
                                        sub
                                    }
                                }
                            } else {
                                val subTitle = entry.subtaskTitle.trim().ifBlank { mdFileStem(entry.fileName) }
                                task.subtasks + SubTask(
                                    id = entry.subtaskId,
                                    title = subTitle,
                                    takeTimeMinutes = SubTask.DEFAULT_TAKE_TIME_MINUTES,
                                    done = false,
                                    createdAtMs = nowMs,
                                    updatedAtMs = nowMs,
                                    titleUpdatedAtMs = nowMs,
                                    takeTimeUpdatedAtMs = nowMs,
                                    doneUpdatedAtMs = nowMs,
                                    mdFileName = entry.fileName,
                                    mdContent = entry.content,
                                    mdUpdatedAtMs = nowMs
                                )
                            }
                            task.copy(
                                subtasks = nextSubs,
                                deletedSubtasks = task.deletedSubtasks.filterNot { it.id == entry.subtaskId },
                                updatedAtMs = maxOf(task.updatedAtMs, nowMs)
                            ).enforceTimeConstraints()
                        }
                    }
                    bucket.copy(tasks = nextTasks, updatedAtMs = maxOf(bucket.updatedAtMs, nowMs))
                }
            }
            if (displaced.isNotEmpty()) {
                nextUnlinked = displaced + nextUnlinked
            }
            return@mutate state.copy(
                buckets = nextBuckets,
                deletedBuckets = state.deletedBuckets.filterNot { it.id == targetBucket.id },
                unlinkedMdHistory = nextUnlinked,
                purgedUnlinkedMd = nextPurged
            )
        }

        val fallbackTitle = entry.subtaskTitle.trim().ifBlank {
            entry.taskTitle.trim().ifBlank { mdFileStem(entry.fileName) }
        }
        val restoredTask = TaskNote(
            id = nextId("task", nowMs),
            title = fallbackTitle,
            description = "",
            takeTimeMinutes = TaskNote.DEFAULT_TAKE_TIME_MINUTES,
            manualTakeTime = false,
            deadlineAtMs = nowMs + TaskNote.DEADLINE_HORIZON_MS,
            createdAtMs = nowMs,
            updatedAtMs = nowMs,
            titleUpdatedAtMs = nowMs,
            descriptionUpdatedAtMs = nowMs,
            takeTimeUpdatedAtMs = nowMs,
            deadlineUpdatedAtMs = nowMs,
            bucketUpdatedAtMs = nowMs,
            isImportant = false,
            importantUpdatedAtMs = nowMs,
            isPinned = false,
            pinnedUpdatedAtMs = nowMs,
            isSubNotesVisible = false,
            subNotesVisibleUpdatedAtMs = nowMs,
            mdFileName = entry.fileName,
            mdContent = entry.content,
            mdUpdatedAtMs = nowMs
        )
        val existingBucket = state.bucketById(entry.bucketId)
        val nextBuckets = if (existingBucket != null) {
            state.buckets.map { bucket ->
                if (bucket.id == existingBucket.id) {
                    bucket.copy(
                        tasks = bucket.tasks + restoredTask,
                        updatedAtMs = maxOf(bucket.updatedAtMs, nowMs)
                    )
                } else {
                    bucket
                }
            }
        } else {
            val hasExplicitOrder = state.buckets.any { it.orderUpdatedAtMs > 0L }
            val nextSortOrder = if (hasExplicitOrder) {
                (state.buckets.maxOfOrNull { it.sortOrder } ?: -1) + 1
            } else {
                0
            }
            state.buckets + TaskBucket(
                id = entry.bucketId.ifBlank { nextId("bucket", nowMs) },
                name = entry.bucketName.ifBlank { TaskBucket.DEFAULT_BUCKET_NAME },
                tasks = listOf(restoredTask),
                createdAtMs = nowMs,
                updatedAtMs = nowMs,
                nameUpdatedAtMs = nowMs,
                sortOrder = nextSortOrder,
                orderUpdatedAtMs = if (hasExplicitOrder) nowMs else 0L
            )
        }
        state.copy(
            buckets = nextBuckets,
            deletedBuckets = state.deletedBuckets.filterNot { it.id == entry.bucketId },
            unlinkedMdHistory = nextUnlinked,
            purgedUnlinkedMd = nextPurged
        )
    }

    fun getMeta(key: String): String? = dbHelper?.getMeta(key) ?: synchronized(fallbackMeta) { fallbackMeta[key] }

    fun setMeta(key: String, value: String) {
        if (dbHelper != null) {
            dbHelper.setMeta(key, value)
        } else {
            synchronized(fallbackMeta) { fallbackMeta[key] = value }
        }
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
        val (updated, changed) = hotStore.updateWithChangeStatus { state, nowMs ->
            state.mergeWith(remote, nowMs)
        }
        if (changed) {
            onTasksMutated()
            onTimerMutated()
        }
        return updated
    }

    fun toggleTaskSubNotes(taskId: String, bucketId: String? = null): HotState = mutate(
        syncMdToDisk = false,
        fastDbWrite = { db, st -> db.updateTaskSubNotesVisibleFast(taskId, st) }
    ) { state, nowMs ->
        val touchedBucketIds = mutableSetOf<String>()
        val nextBuckets = state.buckets.map { bucket ->
            if (bucketId == null || bucket.id == bucketId) {
                var matched = false
                val nextTasks = bucket.tasks.map { task ->
                    if (task.id == taskId && task.hasSubNotes) {
                        matched = true
                        task.copy(
                            isSubNotesVisible = !task.isSubNotesVisible,
                            subNotesVisibleUpdatedAtMs = nowMs,
                            updatedAtMs = maxOf(task.updatedAtMs, nowMs)
                        )
                    } else {
                        task
                    }
                }
                if (matched) {
                    touchedBucketIds.add(bucket.id)
                    bucket.copy(tasks = nextTasks, updatedAtMs = maxOf(bucket.updatedAtMs, nowMs))
                } else {
                    bucket
                }
            } else {
                bucket
            }
        }
        if (touchedBucketIds.isEmpty()) {
            state
        } else {
            state.copy(
                buckets = nextBuckets,
                deletedBuckets = state.deletedBuckets.filterNot { it.id in touchedBucketIds }
            )
        }
    }

    fun toggleSubTaskDone(
        taskId: String,
        subTaskId: String,
        bucketId: String? = null
    ): HotState = mutate(
        syncMdToDisk = false,
        fastDbWrite = { db, st -> db.updateSubTaskDoneFast(taskId, subTaskId, st) }
    ) { state, nowMs ->
        val touchedBucketIds = mutableSetOf<String>()
        val nextBuckets = state.buckets.map { bucket ->
            if (bucketId == null || bucket.id == bucketId) {
                var taskMatched = false
                val nextTasks = bucket.tasks.map { task ->
                    if (task.id == taskId) {
                        taskMatched = true
                        val nextSubs = task.subtasks.map { sub ->
                            if (sub.id == subTaskId) {
                                sub.copy(
                                    done = !sub.done,
                                    updatedAtMs = maxOf(sub.updatedAtMs, nowMs),
                                    doneUpdatedAtMs = nowMs
                                )
                            } else {
                                sub
                            }
                        }
                        task.copy(subtasks = nextSubs, updatedAtMs = maxOf(task.updatedAtMs, nowMs))
                    } else {
                        task
                    }
                }
                if (taskMatched) {
                    touchedBucketIds.add(bucket.id)
                    bucket.copy(tasks = nextTasks, updatedAtMs = maxOf(bucket.updatedAtMs, nowMs))
                } else {
                    bucket
                }
            } else {
                bucket
            }
        }
        state.copy(
            buckets = nextBuckets,
            deletedBuckets = state.deletedBuckets.filterNot { it.id in touchedBucketIds }
        )
    }

    fun updateTaskMarkdown(
        taskId: String,
        fileName: String,
        content: String,
        bucketId: String? = null
    ): HotState {
        val isUnlink = fileName.isBlank() && content.isBlank()
        return mutate(
            syncMdToDisk = true,
            fastDbWrite = { db, st ->
                if (isUnlink) false else db.updateTaskMarkdownFast(taskId, st)
            }
        ) { state, nowMs ->
            val resolvedBucketId = bucketId?.takeIf { bid ->
                state.bucketById(bid)?.tasks?.any { it.id == taskId } == true
            }
            val touchedBucketIds = mutableSetOf<String>()
            val newlyUnlinked = mutableListOf<UnlinkedMdEntry>()
            val nextBuckets = state.buckets.map { bucket ->
                if (resolvedBucketId == null || bucket.id == resolvedBucketId) {
                    var matched = false
                    val nextTasks = bucket.tasks.map { task ->
                        if (task.id == taskId) {
                            matched = true
                            if (isUnlink && task.hasMarkdown) {
                                newlyUnlinked.add(
                                    buildUnlinkedMdEntry(
                                        fileName = task.mdFileName,
                                        content = task.mdContent,
                                        bucketId = bucket.id,
                                        bucketName = bucket.name,
                                        taskId = task.id,
                                        taskTitle = task.title,
                                        nowMs = nowMs
                                    )
                                )
                            }
                            task.copy(
                                mdFileName = fileName,
                                mdContent = content,
                                mdUpdatedAtMs = nowMs,
                                updatedAtMs = maxOf(task.updatedAtMs, nowMs)
                            )
                        } else {
                            task
                        }
                    }
                    if (matched) {
                        touchedBucketIds.add(bucket.id)
                        bucket.copy(tasks = nextTasks, updatedAtMs = maxOf(bucket.updatedAtMs, nowMs))
                    } else {
                        bucket
                    }
                } else {
                    bucket
                }
            }
            if (touchedBucketIds.isEmpty()) {
                state
            } else {
                val activeUnlinked = state.activeUnlinkedMdHistory(nowMs)
                state.copy(
                    buckets = nextBuckets,
                    deletedBuckets = state.deletedBuckets.filterNot { it.id in touchedBucketIds },
                    unlinkedMdHistory = if (newlyUnlinked.isEmpty()) activeUnlinked else newlyUnlinked + activeUnlinked
                )
            }
        }
    }

    fun updateSubTaskMarkdown(
        taskId: String,
        subTaskId: String,
        fileName: String,
        content: String,
        bucketId: String? = null
    ): HotState {
        val isUnlink = fileName.isBlank() && content.isBlank()
        return mutate(
            syncMdToDisk = true,
            fastDbWrite = { db, st ->
                if (isUnlink) false else db.updateSubTaskMarkdownFast(taskId, subTaskId, st)
            }
        ) { state, nowMs ->
            val resolvedBucketId = bucketId?.takeIf { bid ->
                state.bucketById(bid)?.tasks?.any { it.id == taskId } == true
            }
            val touchedBucketIds = mutableSetOf<String>()
            val newlyUnlinked = mutableListOf<UnlinkedMdEntry>()
            val nextBuckets = state.buckets.map { bucket ->
                if (resolvedBucketId == null || bucket.id == resolvedBucketId) {
                    var taskMatched = false
                    val nextTasks = bucket.tasks.map { task ->
                        if (task.id == taskId) {
                            var subMatched = false
                            val nextSubs = task.subtasks.map { sub ->
                                if (sub.id == subTaskId) {
                                    subMatched = true
                                    if (isUnlink && sub.hasMarkdown) {
                                        newlyUnlinked.add(
                                            buildUnlinkedMdEntry(
                                                fileName = sub.mdFileName,
                                                content = sub.mdContent,
                                                bucketId = bucket.id,
                                                bucketName = bucket.name,
                                                taskId = task.id,
                                                taskTitle = task.title,
                                                subtaskId = sub.id,
                                                subtaskTitle = sub.title,
                                                nowMs = nowMs
                                            )
                                        )
                                    }
                                    sub.copy(
                                        mdFileName = fileName,
                                        mdContent = content,
                                        mdUpdatedAtMs = nowMs,
                                        updatedAtMs = maxOf(sub.updatedAtMs, nowMs)
                                    )
                                } else {
                                    sub
                                }
                            }
                            if (subMatched) {
                                taskMatched = true
                                task.copy(subtasks = nextSubs, updatedAtMs = maxOf(task.updatedAtMs, nowMs))
                            } else {
                                task
                            }
                        } else {
                            task
                        }
                    }
                    if (taskMatched) {
                        touchedBucketIds.add(bucket.id)
                        bucket.copy(tasks = nextTasks, updatedAtMs = maxOf(bucket.updatedAtMs, nowMs))
                    } else {
                        bucket
                    }
                } else {
                    bucket
                }
            }
            if (touchedBucketIds.isEmpty()) {
                state
            } else {
                val activeUnlinked = state.activeUnlinkedMdHistory(nowMs)
                state.copy(
                    buckets = nextBuckets,
                    deletedBuckets = state.deletedBuckets.filterNot { it.id in touchedBucketIds },
                    unlinkedMdHistory = if (newlyUnlinked.isEmpty()) activeUnlinked else newlyUnlinked + activeUnlinked
                )
            }
        }
    }

    fun setTimerPreset(minutes: Int, recordUsage: Boolean = false): HotState {
        val cleanMinutes = minutes.coerceAtLeast(1)
        if (recordUsage) {
            recordTimerUsage(cleanMinutes)
        }
        return mutateTimer { state, nowMs ->
            state.copy(timer = state.timer.reset(newDurationMinutes = cleanMinutes, nowMs = nowMs))
        }
    }

    fun startTimerWithDuration(minutes: Int, recordUsage: Boolean = true): HotState {
        val cleanMinutes = minutes.coerceAtLeast(1)
        if (recordUsage) {
            recordTimerUsage(cleanMinutes)
        }
        return mutateTimer { state, nowMs ->
            state.copy(timer = RunwayTimerState.initial(cleanMinutes).start(nowMs))
        }
    }

    fun extendTimerMinutes(extraMinutes: Int = 5): HotState = mutateTimer { state, nowMs ->
        state.copy(timer = state.timer.extendByMinutes(extraMinutes, nowMs))
    }

    fun recordTimerUsage(minutes: Int) {
        val cleanMinutes = minutes.coerceAtLeast(1)
        val prevCurrent = getMeta(META_TIMER_CURRENT_MINUTES)?.toIntOrNull()?.takeIf { it > 0 }
        if (prevCurrent != null && prevCurrent != cleanMinutes) {
            setMeta(META_TIMER_LAST_MINUTES, prevCurrent.toString())
        }
        setMeta(META_TIMER_CURRENT_MINUTES, cleanMinutes.toString())

        val raw = getMeta(META_TIMER_FREQ_JSON)
        val obj = try {
            if (raw.isNullOrBlank()) JSONObject() else JSONObject(raw)
        } catch (_: Exception) {
            JSONObject()
        }
        val key = cleanMinutes.toString()
        val prevCount = obj.optInt(key, 0)
        obj.put(key, prevCount + 1)
        setMeta(META_TIMER_FREQ_JSON, obj.toString())
    }

    /**
     * Returns `(lastUsedMinutes, currentUsedMinutes)` where `lastUsedMinutes` is the
     * previous distinct duration before the current one (null if none recorded yet).
     */
    fun getLastAndCurrentTimerMinutes(): Pair<Int?, Int> {
        val current = getMeta(META_TIMER_CURRENT_MINUTES)?.toIntOrNull()?.takeIf { it > 0 }
            ?: loadState().timer.durationMinutes.coerceAtLeast(1)
        val last = getMeta(META_TIMER_LAST_MINUTES)?.toIntOrNull()?.takeIf { it > 0 }
        return last to current
    }

    /**
     * Returns the top [limit] most frequently used timer durations (in minutes),
     * falling back to [RunwayTimerState.PRESETS_MINUTES] to fill remaining slots.
     */
    fun getFrequentTimerPresets(limit: Int = 4): List<Int> {
        val counts = mutableListOf<Pair<Int, Int>>()
        val raw = getMeta(META_TIMER_FREQ_JSON)
        if (!raw.isNullOrBlank()) {
            try {
                val obj = JSONObject(raw)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val mins = k.toIntOrNull() ?: continue
                    val count = obj.optInt(k, 0)
                    if (mins > 0 && count > 0) {
                        counts.add(mins to count)
                    }
                }
            } catch (_: Exception) {
            }
        }
        val result = counts
            .sortedWith(compareByDescending<Pair<Int, Int>> { it.second }.thenBy { it.first })
            .map { it.first }
            .distinct()
            .take(limit)
            .toMutableList()
        for (fallback in RunwayTimerState.PRESETS_MINUTES) {
            if (result.size >= limit) break
            if (fallback !in result) {
                result.add(fallback)
            }
        }
        return result.take(limit)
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

    fun resetTimer(): HotState = mutateTimer { state, nowMs ->
        state.copy(timer = state.timer.reset(nowMs = nowMs))
    }

    fun completeTimerIfExpired(): HotState = mutateTimer { state, nowMs ->
        if (state.timer.isRunning && state.timer.isCompleted(nowMs)) {
            state.copy(timer = state.timer.pause(nowMs))
        } else {
            state
        }
    }

    private fun mutate(
        syncMdToDisk: Boolean = true,
        fastDbWrite: ((RamNotesDbHelper, HotState) -> Boolean)? = null,
        transform: (HotState, Long) -> HotState
    ): HotState {
        val (updated, changed) = hotStore.updateWithChangeStatus(
            syncMdToDisk = syncMdToDisk,
            fastDbWrite = fastDbWrite,
            transform = transform
        )
        if (changed) {
            onTasksMutated()
            onLocalAutoSync()
        }
        return updated
    }

    private fun mutateLocalOnly(
        syncMdToDisk: Boolean = true,
        fastDbWrite: ((RamNotesDbHelper, HotState) -> Boolean)? = null,
        transform: (HotState, Long) -> HotState
    ): HotState {
        val (updated, changed) = hotStore.updateWithChangeStatus(
            syncMdToDisk = syncMdToDisk,
            fastDbWrite = fastDbWrite,
            transform = transform
        )
        if (changed) {
            onTasksMutated()
        }
        return updated
    }

    private fun mutateTimer(transform: (HotState, Long) -> HotState): HotState {
        val (updated, changed) = hotStore.updateWithChangeStatus(
            syncMdToDisk = false,
            fastDbWrite = { db, st -> db.writeTimerFast(st) },
            transform = transform
        )
        if (changed) {
            onTimerMutated()
            onLocalAutoSync()
        }
        return updated
    }

    companion object {
        private const val META_TIMER_FREQ_JSON = "timer_freq_json"
        private const val META_TIMER_LAST_MINUTES = "timer_last_minutes"
        private const val META_TIMER_CURRENT_MINUTES = "timer_current_minutes"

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
