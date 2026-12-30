package com.ramnotes.ram_notes.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RamNotesRepositoryTest {
    private lateinit var tempDir: File
    private var nowMs: Long = 1_764_579_600_000L
    private lateinit var hotStore: HotStateStore
    private lateinit var repo: RamNotesRepository

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("ram_notes_bucket_test_").toFile()
        nowMs = 1_764_579_600_000L
        hotStore = HotStateStore(tempDir) { nowMs }
        repo = RamNotesRepository(hotStore, nowProvider = { nowMs })
        repo.loadState()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun advanceHours(hours: Long) {
        nowMs += hours * 3_600_000L
    }

    private fun advanceMinutes(minutes: Int) {
        nowMs += minutes * 60_000L
    }

    @Test
    fun orderedTasks_sortsByTakeTimeThenDeadline() {
        val in3Days = nowMs + 3L * 86_400_000L
        val in1Day = nowMs + 1L * 86_400_000L

        repo.addTask("Long task", "details", takeTimeMinutes = 60, deadlineAtMs = in1Day)
        repo.addTask("Medium late", "", takeTimeMinutes = 25, deadlineAtMs = in3Days)
        repo.addTask("Quick task", "", takeTimeMinutes = 10, deadlineAtMs = in3Days)
        val state = repo.addTask("Medium early", "", takeTimeMinutes = 25, deadlineAtMs = in1Day)

        assertEquals(
            listOf("Quick task", "Medium early", "Medium late", "Long task"),
            state.orderedTasks.map { it.title }
        )
    }

    @Test
    fun subNotes_hiddenByDefault_andToggledOnlyWhenHasSubNotes() {
        val deadline = nowMs + 86_400_000L
        var state = repo.addTask("With notes", "Step A\nStep B", takeTimeMinutes = 20, deadlineAtMs = deadline)
        state = repo.addTask("No notes", "   ", takeTimeMinutes = 30, deadlineAtMs = deadline)

        val withNotes = state.orderedTasks[0]
        val withoutNotes = state.orderedTasks[1]
        assertTrue(withNotes.hasSubNotes)
        assertFalse(withNotes.isSubNotesVisible)
        assertFalse(withoutNotes.hasSubNotes)
        assertFalse(withoutNotes.isSubNotesVisible)

        val afterToggle = repo.toggleTaskSubNotes(withNotes.id)
        assertTrue(afterToggle.orderedTasks[0].isSubNotesVisible)

        val afterSecondToggle = repo.toggleTaskSubNotes(withNotes.id)
        assertFalse(afterSecondToggle.orderedTasks[0].isSubNotesVisible)

        // Task without sub-notes stays collapsed
        val afterEmptyToggle = repo.toggleTaskSubNotes(withoutNotes.id)
        assertFalse(afterEmptyToggle.orderedTasks[1].isSubNotesVisible)
    }

    @Test
    fun deadlineColor_transitionsFromClearToFullWhite() {
        val deadline = nowMs + 7L * 86_400_000L
        val state = repo.addTask("Report", "", takeTimeMinutes = 30, deadlineAtMs = deadline)
        val task = state.orderedTasks.first()

        // 7 days left -> completely clear
        assertEquals(0, task.deadlineColorLevel(nowMs))
        assertEquals(0, (task.deadlineFillColorArgb(nowMs) ushr 24) and 0xFF)
        assertFalse(task.usesDarkTextOnCard(nowMs))

        // 6 days pass (1 day left) -> medium-strong white
        advanceHours(6L * 24L)
        val midLevel = task.deadlineColorLevel(nowMs)
        assertTrue("Expected midLevel in 4..8, got $midLevel", midLevel in 4..8)

        // Past deadline -> full white (alpha = 255, level = 10, dark text)
        advanceHours(24L)
        assertEquals(10, task.deadlineColorLevel(nowMs))
        assertEquals(255, (task.deadlineFillColorArgb(nowMs) ushr 24) and 0xFF)
        assertEquals(0xFFFFFFFF.toInt(), task.deadlineFillColorArgb(nowMs))
        assertTrue(task.usesDarkTextOnCard(nowMs))
    }

    @Test
    fun updateAndDeleteTask_modifiesBucketAndPersists() {
        val deadline = nowMs + 2L * 86_400_000L
        val added = repo.addTask("Draft", "Initial note", takeTimeMinutes = 45, deadlineAtMs = deadline)
        val id = added.orderedTasks.first().id

        val updated = repo.updateTask(
            taskId = id,
            title = "Final",
            description = "Updated note",
            takeTimeMinutes = 15,
            deadlineAtMs = deadline + 3_600_000L
        )
        val reloaded = HotStateStore(tempDir) { nowMs }.read()
        assertEquals(1, reloaded.orderedTasks.size)
        assertEquals("Final", reloaded.orderedTasks.first().title)
        assertEquals(15, reloaded.orderedTasks.first().takeTimeMinutes)
        assertEquals("Updated note", updated.orderedTasks.first().description)

        val deleted = repo.deleteTask(id)
        assertTrue(deleted.tasks.isEmpty())
    }

    @Test
    fun widgetTimer_presetsStartPauseCompleteAndReset() {
        repo.setTimerPreset(15)
        val started = repo.toggleTimerRunning()
        assertTrue(started.timer.isRunning)
        assertFalse(started.timer.isFinalFiveMinutes(nowMs))

        advanceMinutes(10)
        assertEquals(300, started.timer.effectiveRemainingSeconds(nowMs))
        assertTrue(started.timer.isFinalFiveMinutes(nowMs))

        advanceMinutes(5)
        assertTrue(started.timer.isCompleted(nowMs))
        val completed = repo.completeTimerIfExpired()
        assertFalse(completed.timer.isRunning)
        assertEquals(0, completed.timer.effectiveRemainingSeconds(nowMs))

        val reset = repo.resetTimer()
        assertFalse(reset.timer.isRunning)
        assertFalse(reset.timer.hasStarted)
        assertEquals(15 * 60, reset.timer.effectiveRemainingSeconds(nowMs))

        val customStarted = repo.startTimerWithDuration(40)
        assertTrue(customStarted.timer.isRunning)
        assertEquals(40, customStarted.timer.durationMinutes)
    }

    @Test
    fun hotState_parsesLegacyV2WithoutCrashing() {
        val legacyJson = JSONObject()
            .put("version", 2)
            .put("mode", "focus")
            .put("nowCard", JSONObject().put("title", "Old").put("timer", RunwayTimerState.initial(45).toJson()))
        val parsed = HotState.fromJson(legacyJson)
        assertTrue(parsed.tasks.isEmpty())
        assertEquals(45, parsed.timer.durationMinutes)
    }

    @Test
    fun subtasks_sortedByTimeRequired_andCheckedMovesLastWithoutHiding() {
        val deadline = nowMs + 2L * 86_400_000L
        val added = repo.addTask(
            title = "Prepare release",
            takeTimeMinutes = 60,
            deadlineAtMs = deadline,
            subtasks = listOf(
                SubTask(id = "", title = "Write notes", takeTimeMinutes = 30),
                SubTask(id = "", title = "Bump version", takeTimeMinutes = 5),
                SubTask(id = "", title = "Run tests", takeTimeMinutes = 15)
            )
        )
        val task = added.orderedTasks.first()
        assertTrue(task.hasSubNotes)
        assertFalse(task.isSubNotesVisible)
        assertEquals(
            listOf("Bump version", "Run tests", "Write notes"),
            task.orderedSubTasks.map { it.title }
        )

        // Check the shortest subtask ("Bump version"): stays visible, moves to last
        val bumpId = task.orderedSubTasks.first().id
        val afterFirstCheck = repo.toggleSubTaskDone(task.id, bumpId).orderedTasks.first()
        assertEquals(3, afterFirstCheck.orderedSubTasks.size)
        assertEquals(
            listOf("Run tests", "Write notes", "Bump version"),
            afterFirstCheck.orderedSubTasks.map { it.title }
        )
        assertTrue(afterFirstCheck.orderedSubTasks.last().done)

        // Check "Run tests" (15m): moves after unchecked, and among checked sorts by time (5m then 15m)
        val runTestsId = afterFirstCheck.orderedSubTasks.first().id
        val afterSecondCheck = repo.toggleSubTaskDone(task.id, runTestsId).orderedTasks.first()
        assertEquals(
            listOf("Write notes", "Bump version", "Run tests"),
            afterSecondCheck.orderedSubTasks.map { it.title }
        )

        // Persisted cleanly across reload
        val reloadedTask = HotStateStore(tempDir) { nowMs }.read().orderedTasks.first()
        assertEquals(
            listOf("Write notes", "Bump version", "Run tests"),
            reloadedTask.orderedSubTasks.map { it.title }
        )
        assertEquals(listOf(false, true, true), reloadedTask.orderedSubTasks.map { it.done })

        // Unchecking moves it back to its time-sorted unchecked position
        val afterUncheck = repo.toggleSubTaskDone(task.id, bumpId).orderedTasks.first()
        assertEquals(
            listOf("Bump version", "Write notes", "Run tests"),
            afterUncheck.orderedSubTasks.map { it.title }
        )
    }

    @Test
    fun multipleBuckets_createRenameMoveDelete_andPersist() {
        val deadline = nowMs + 2L * 86_400_000L
        val (s1, workBucket) = repo.createBucket("Work")
        assertEquals(2, s1.buckets.size)
        assertEquals("Work", workBucket.name)

        // Rename default and second bucket
        val defaultId = s1.buckets.first().id
        repo.renameBucket(defaultId, "Personal")
        repo.renameBucket(workBucket.id, "Deep Work")
        // Blank rename is ignored
        val afterBlankRename = repo.renameBucket(workBucket.id, "   ")
        assertEquals("Personal", afterBlankRename.bucketById(defaultId)?.name)
        assertEquals("Deep Work", afterBlankRename.bucketById(workBucket.id)?.name)

        // Add tasks to separate buckets
        repo.addTask("Buy milk", takeTimeMinutes = 15, deadlineAtMs = deadline, bucketId = defaultId)
        val afterWorkAdd = repo.addTask("Ship release", takeTimeMinutes = 45, deadlineAtMs = deadline, bucketId = workBucket.id)
        assertEquals(listOf("Buy milk"), afterWorkAdd.bucketById(defaultId)?.orderedTasks?.map { it.title })
        assertEquals(listOf("Ship release"), afterWorkAdd.bucketById(workBucket.id)?.orderedTasks?.map { it.title })

        // Move task from Personal to Deep Work via updateTask(targetBucketId)
        val milkTaskId = afterWorkAdd.bucketById(defaultId)!!.tasks.first().id
        val afterMove = repo.updateTask(
            taskId = milkTaskId,
            title = "Buy coffee for office",
            description = "",
            takeTimeMinutes = 10,
            deadlineAtMs = deadline,
            targetBucketId = workBucket.id
        )
        assertTrue(afterMove.bucketById(defaultId)!!.tasks.isEmpty())
        assertEquals(
            listOf("Buy coffee for office", "Ship release"),
            afterMove.bucketById(workBucket.id)!!.orderedTasks.map { it.title }
        )

        // Persist across reload
        val reloaded = HotStateStore(tempDir) { nowMs }.read()
        assertEquals(2, reloaded.buckets.size)
        assertEquals("Personal", reloaded.buckets[0].name)
        assertEquals("Deep Work", reloaded.buckets[1].name)
        assertEquals(2, reloaded.buckets[1].tasks.size)

        // Deleting one bucket works; cannot delete the last remaining bucket
        val afterDeleteWork = repo.deleteBucket(workBucket.id)
        assertEquals(1, afterDeleteWork.buckets.size)
        val afterDeleteLast = repo.deleteBucket(defaultId)
        assertEquals(1, afterDeleteLast.buckets.size)
    }

    @Test
    fun widgetBindings_mapSeparateWidgetsToSeparateBuckets_andCleanUp() {
        val deadline = nowMs + 86_400_000L
        val (_, bucketA) = repo.createBucket("Morning")
        val (_, bucketB) = repo.createBucket("Evening")
        val defaultId = repo.loadState().buckets.first().id

        repo.addTask("Stretch", takeTimeMinutes = 10, deadlineAtMs = deadline, bucketId = bucketA.id)
        repo.addTask("Read", takeTimeMinutes = 20, deadlineAtMs = deadline, bucketId = bucketB.id)

        repo.bindWidgetToBucket(appWidgetId = 101, bucketId = bucketA.id)
        val boundState = repo.bindWidgetToBucket(appWidgetId = 102, bucketId = bucketB.id)

        assertEquals("Morning", boundState.bucketForWidget(101).name)
        assertEquals(listOf("Stretch"), boundState.bucketForWidget(101).orderedTasks.map { it.title })

        assertEquals("Evening", boundState.bucketForWidget(102).name)
        assertEquals(listOf("Read"), boundState.bucketForWidget(102).orderedTasks.map { it.title })

        // Unbound widget falls back to default/first bucket
        assertEquals(defaultId, boundState.bucketForWidget(999).id)

        // Deleting bucketA cleans up widget 101 binding and falls back to default bucket
        val afterBucketDelete = repo.deleteBucket(bucketA.id)
        assertFalse(afterBucketDelete.widgetBucketMap.containsKey(101))
        assertEquals(bucketB.id, afterBucketDelete.widgetBucketMap[102])
        assertEquals(defaultId, afterBucketDelete.bucketForWidget(101).id)

        // Unbinding widget 102 removes it from widgetBucketMap
        val afterUnbind = repo.unbindWidgets(intArrayOf(102))
        assertFalse(afterUnbind.widgetBucketMap.containsKey(102))
    }

    @Test
    fun hotState_migratesLegacyV3TopLevelTasksIntoDefaultBucket() {
        val taskJson = TaskNote(
            id = "task_legacy_1",
            title = "Legacy Task",
            description = "From v3",
            takeTimeMinutes = 25,
            deadlineAtMs = nowMs + 86_400_000L,
            createdAtMs = nowMs,
            updatedAtMs = nowMs
        ).toJson()

        val legacyV3 = JSONObject()
            .put("version", 3)
            .put("tasks", JSONArray().put(taskJson))
            .put("timer", RunwayTimerState.initial(30).toJson())

        val parsed = HotState.fromJson(legacyV3)
        assertEquals(1, parsed.buckets.size)
        assertEquals(TaskBucket.DEFAULT_BUCKET_NAME, parsed.buckets.first().name)
        assertEquals(listOf("Legacy Task"), parsed.buckets.first().orderedTasks.map { it.title })
        assertEquals(30, parsed.timer.durationMinutes)
    }

    @Test
    fun deletedHistory_separatesByBucket_andRestoresToOriginalOrRecreatedBucket() {
        val deadline = nowMs + 86_400_000L
        val (_, workBucket) = repo.createBucket("Work")
        val defaultId = repo.loadState().buckets.first().id

        repo.addTask("Home chore", "Sweep", takeTimeMinutes = 15, deadlineAtMs = deadline, bucketId = defaultId)
        val afterAdd = repo.addTask("Deploy fix", "Prod", takeTimeMinutes = 30, deadlineAtMs = deadline, bucketId = workBucket.id)

        val homeTaskId = afterAdd.bucketById(defaultId)!!.tasks.first().id
        val workTaskId = afterAdd.bucketById(workBucket.id)!!.tasks.first().id

        repo.deleteTask(homeTaskId, bucketId = defaultId)
        val afterDeletes = repo.deleteTask(workTaskId, bucketId = workBucket.id)

        val groups = afterDeletes.deletedBucketGroups(nowMs)
        assertEquals(2, groups.size)
        assertEquals(TaskBucket.DEFAULT_BUCKET_NAME, groups[0].bucketName)
        assertEquals(listOf("Home chore"), groups[0].entries.map { it.task.title })
        assertEquals("Work", groups[1].bucketName)
        assertEquals(listOf("Deploy fix"), groups[1].entries.map { it.task.title })

        // Restore Home chore into existing default bucket
        val afterRestoreHome = repo.restoreDeletedTask(homeTaskId)
        assertEquals(listOf("Home chore"), afterRestoreHome.bucketById(defaultId)?.tasks?.map { it.title })
        assertEquals(1, afterRestoreHome.deletedBucketGroups(nowMs).size)

        // Delete Work bucket, then restore Deploy fix -> recreates Work bucket
        val afterDeleteWorkBucket = repo.deleteBucket(workBucket.id)
        assertEquals(1, afterDeleteWorkBucket.buckets.size)
        val afterRestoreWork = repo.restoreDeletedTask(workTaskId)
        assertEquals(2, afterRestoreWork.buckets.size)
        assertEquals("Work", afterRestoreWork.bucketById(workBucket.id)?.name)
        assertEquals(listOf("Deploy fix"), afterRestoreWork.bucketById(workBucket.id)?.tasks?.map { it.title })
        assertTrue(afterRestoreWork.deletedBucketGroups(nowMs).isEmpty())
    }

    @Test
    fun deletedHistory_expiresAfter30Days_andSupportsPermanentClear() {
        val deadline = nowMs + 86_400_000L
        val (_, studyBucket) = repo.createBucket("Study")
        val added = repo.addTask("Read paper", "", takeTimeMinutes = 25, deadlineAtMs = deadline, bucketId = studyBucket.id)
        val task1Id = added.bucketById(studyBucket.id)!!.tasks.first().id
        repo.deleteTask(task1Id, bucketId = studyBucket.id)

        // Advance 29 days -> still present with 1 day left
        advanceHours(29L * 24L)
        val day29State = HotStateStore(tempDir) { nowMs }.read()
        val day29Groups = day29State.deletedBucketGroups(nowMs)
        assertEquals(1, day29Groups.size)
        assertEquals(1, day29Groups[0].entries[0].daysRemaining(nowMs))

        // Add and delete a newer task on day 29
        val added2 = repo.addTask("Practice quiz", "", takeTimeMinutes = 15, deadlineAtMs = deadline, bucketId = studyBucket.id)
        val task2Id = added2.bucketById(studyBucket.id)!!.tasks.first().id
        repo.deleteTask(task2Id, bucketId = studyBucket.id)

        // Advance 2 more days (task1 is 31 days old, task2 is 2 days old)
        advanceHours(2L * 24L)
        val pruned = repo.pruneExpiredDeletedHistory()
        val remainingEntries = pruned.activeDeletedHistory(nowMs)
        assertEquals(1, remainingEntries.size)
        assertEquals("Practice quiz", remainingEntries[0].task.title)

        // Permanent delete removes it completely
        val cleared = repo.permanentlyDeleteHistoryTask(task2Id)
        assertTrue(cleared.deletedHistory.isEmpty())
    }

    @Test
    fun mergeWith_preservesOtherDevicesDefaultBucketTasks_whenOneSideDeletedDefaultBucket() {
        val deadline = nowMs + 86_400_000L

        // Device A creates a custom bucket "Work" and deletes its empty default "Task Bucket"
        val devA = HotState(
            buckets = listOf(
                TaskBucket(
                    id = "bucket_work",
                    name = "Work",
                    tasks = listOf(
                        TaskNote(
                            id = "task_work_1",
                            title = "Work task",
                            takeTimeMinutes = 25,
                            deadlineAtMs = deadline,
                            createdAtMs = nowMs - 10_000L,
                            updatedAtMs = nowMs - 10_000L
                        )
                    ),
                    createdAtMs = nowMs - 10_000L,
                    updatedAtMs = nowMs - 10_000L
                )
            ),
            deletedBuckets = listOf(
                DeletedBucketTombstone(
                    id = TaskBucket.DEFAULT_BUCKET_ID,
                    deletedAtMs = nowMs - 5_000L
                )
            )
        )

        // Device B still has its default "Task Bucket" (createdAtMs=0, updatedAtMs=0) with an active task
        val devB = HotState(
            buckets = listOf(
                TaskBucket.default(
                    tasks = listOf(
                        TaskNote(
                            id = "task_phone_1",
                            title = "Phone task",
                            takeTimeMinutes = 15,
                            deadlineAtMs = deadline,
                            createdAtMs = nowMs - 8_000L,
                            updatedAtMs = nowMs - 8_000L
                        )
                    )
                )
            )
        )

        val mergedA = devA.mergeWith(devB, nowMs)
        val mergedB = devB.mergeWith(devA, nowMs)

        for (merged in listOf(mergedA, mergedB)) {
            assertEquals(2, merged.buckets.size)
            val defaultBucket = merged.bucketById(TaskBucket.DEFAULT_BUCKET_ID)!!
            assertEquals(listOf("task_phone_1"), defaultBucket.tasks.map { it.id })
            assertTrue(defaultBucket.updatedAtMs > nowMs - 5_000L)

            val workBucket = merged.bucketById("bucket_work")!!
            assertEquals(listOf("task_work_1"), workBucket.tasks.map { it.id })
            assertTrue(merged.deletedBuckets.isEmpty())
        }
    }

    @Test
    fun mergeWith_deletesCustomBucket_whenAllTasksAreDeletedAndNoNewTasksRemain() {
        val deadline = nowMs + 86_400_000L
        val sharedTask = TaskNote(
            id = "task_shared_1",
            title = "Shared",
            takeTimeMinutes = 20,
            deadlineAtMs = deadline,
            createdAtMs = nowMs - 20_000L,
            updatedAtMs = nowMs - 20_000L
        )
        val customBucket = TaskBucket(
            id = "bucket_custom",
            name = "Custom",
            tasks = listOf(sharedTask),
            createdAtMs = nowMs - 20_000L,
            updatedAtMs = nowMs - 20_000L
        )
        val devB = HotState(buckets = listOf(TaskBucket.default(), customBucket))
        val devA = HotState(
            buckets = listOf(TaskBucket.default()),
            deletedHistory = listOf(
                DeletedTaskEntry(
                    task = sharedTask,
                    bucketId = "bucket_custom",
                    bucketName = "Custom",
                    deletedAtMs = nowMs - 5_000L
                )
            ),
            deletedBuckets = listOf(
                DeletedBucketTombstone(id = "bucket_custom", deletedAtMs = nowMs - 5_000L)
            )
        )

        val mergedA = devA.mergeWith(devB, nowMs)
        val mergedB = devB.mergeWith(devA, nowMs)

        for (merged in listOf(mergedA, mergedB)) {
            assertEquals(1, merged.buckets.size)
            assertEquals(TaskBucket.DEFAULT_BUCKET_ID, merged.buckets.first().id)
            assertEquals(listOf("task_shared_1"), merged.deletedHistory.map { it.task.id })
            assertEquals(listOf("bucket_custom"), merged.deletedBuckets.map { it.id })
        }
    }

    @Test
    fun mergeWith_fineGrainedCrdtMergesFieldsSubtasksMovesAndBucketNamesCommutatively() {
        val baseTs = nowMs - 100_000L
        val deadline = nowMs + 86_400_000L

        val sub1 = SubTask(
            id = "sub_1",
            title = "Sub 1",
            takeTimeMinutes = 10,
            done = false,
            createdAtMs = baseTs,
            updatedAtMs = baseTs,
            titleUpdatedAtMs = baseTs,
            takeTimeUpdatedAtMs = baseTs,
            doneUpdatedAtMs = baseTs
        )
        val sub2 = SubTask(
            id = "sub_2",
            title = "Sub 2",
            takeTimeMinutes = 15,
            done = false,
            createdAtMs = baseTs + 1L,
            updatedAtMs = baseTs,
            titleUpdatedAtMs = baseTs,
            takeTimeUpdatedAtMs = baseTs,
            doneUpdatedAtMs = baseTs
        )
        val baseTask = TaskNote(
            id = "task_1",
            title = "Original Title",
            description = "Original Desc",
            takeTimeMinutes = 25,
            manualTakeTime = false,
            deadlineAtMs = deadline,
            createdAtMs = baseTs,
            updatedAtMs = baseTs,
            titleUpdatedAtMs = baseTs,
            descriptionUpdatedAtMs = baseTs,
            takeTimeUpdatedAtMs = baseTs,
            deadlineUpdatedAtMs = baseTs,
            bucketUpdatedAtMs = baseTs,
            subtasks = listOf(sub1, sub2)
        )

        // Device A offline: edits description, checks sub_1, deletes sub_2, renames b1, starts timer
        val devA = HotState(
            buckets = listOf(
                TaskBucket(
                    id = "b1",
                    name = "Inbox Renamed",
                    tasks = listOf(
                        baseTask.copy(
                            description = "Desc from A",
                            descriptionUpdatedAtMs = baseTs + 20_000L,
                            updatedAtMs = baseTs + 22_000L,
                            subtasks = listOf(
                                sub1.copy(
                                    done = true,
                                    doneUpdatedAtMs = baseTs + 21_000L,
                                    updatedAtMs = baseTs + 21_000L
                                )
                            ),
                            deletedSubtasks = listOf(
                                DeletedSubTaskTombstone("sub_2", baseTs + 22_000L)
                            )
                        )
                    ),
                    createdAtMs = baseTs,
                    updatedAtMs = baseTs + 22_000L,
                    nameUpdatedAtMs = baseTs + 20_000L
                ),
                TaskBucket(
                    id = "b2",
                    name = "Deep Work",
                    tasks = emptyList(),
                    createdAtMs = baseTs + 5L,
                    updatedAtMs = baseTs,
                    nameUpdatedAtMs = baseTs
                )
            ),
            timer = RunwayTimerState.initial(25).start(baseTs + 23_000L)
        )

        // Device B offline: edits title + deadline, adds sub_3, moves task_1 to b2, adds task_2 to b1
        val sub3 = SubTask(
            id = "sub_3",
            title = "Sub 3 from B",
            takeTimeMinutes = 10,
            done = false,
            createdAtMs = baseTs + 20_500L,
            updatedAtMs = baseTs + 20_500L,
            titleUpdatedAtMs = baseTs + 20_500L,
            takeTimeUpdatedAtMs = baseTs + 20_500L,
            doneUpdatedAtMs = baseTs + 20_500L
        )
        val devB = HotState(
            buckets = listOf(
                TaskBucket(
                    id = "b1",
                    name = "Inbox",
                    tasks = listOf(
                        TaskNote(
                            id = "task_2",
                            title = "Extra in B1",
                            takeTimeMinutes = 15,
                            deadlineAtMs = deadline,
                            createdAtMs = baseTs + 25_000L,
                            updatedAtMs = baseTs + 25_000L
                        )
                    ),
                    createdAtMs = baseTs,
                    updatedAtMs = baseTs + 25_000L,
                    nameUpdatedAtMs = baseTs
                ),
                TaskBucket(
                    id = "b2",
                    name = "Deep Work",
                    tasks = listOf(
                        baseTask.copy(
                            title = "Title from B",
                            titleUpdatedAtMs = baseTs + 19_000L,
                            deadlineAtMs = deadline + 3_600_000L,
                            deadlineUpdatedAtMs = baseTs + 24_000L,
                            bucketUpdatedAtMs = baseTs + 25_000L,
                            updatedAtMs = baseTs + 25_000L,
                            subtasks = listOf(sub1, sub2, sub3)
                        )
                    ),
                    createdAtMs = baseTs + 5L,
                    updatedAtMs = baseTs + 25_000L,
                    nameUpdatedAtMs = baseTs
                )
            ),
            timer = RunwayTimerState.initial(45).reset(45, nowMs = baseTs + 18_000L)
        )

        val ab = devA.mergeWith(devB, nowMs)
        val ba = devB.mergeWith(devA, nowMs)
        assertEquals(ab, ba)

        val mergedB1 = ab.bucketById("b1")!!
        assertEquals("Inbox Renamed", mergedB1.name)
        assertEquals(listOf("task_2"), mergedB1.tasks.map { it.id })

        val mergedB2 = ab.bucketById("b2")!!
        assertEquals(listOf("task_1"), mergedB2.tasks.map { it.id })
        val mergedTask1 = mergedB2.tasks.first()
        assertEquals("Title from B", mergedTask1.title)
        assertEquals("Desc from A", mergedTask1.description)
        assertEquals(deadline + 3_600_000L, mergedTask1.deadlineAtMs)
        assertEquals(listOf("sub_1", "sub_3"), mergedTask1.subtasks.map { it.id })
        assertTrue(mergedTask1.subtasks.first { it.id == "sub_1" }.done)
        assertEquals(listOf("sub_2"), mergedTask1.deletedSubtasks.map { it.id })
        assertEquals(baseTs + 23_000L, ab.timer.updatedAtMs)
        assertTrue(ab.timer.isRunning)
    }

    @Test
    fun frequentTimerPresets_defaultAndTrackUsageFrequency() {
        assertEquals(listOf(15, 25, 45, 60), repo.getFrequentTimerPresets(4))

        repo.startTimerWithDuration(35)
        repo.startTimerWithDuration(35)
        repo.startTimerWithDuration(10)
        repo.startTimerWithDuration(10)
        repo.startTimerWithDuration(10)
        repo.startTimerWithDuration(90)

        // Top 3 used sorted by count desc (10:3, 35:2, 90:1), 4th filled from fallback (15)
        assertEquals(listOf(10, 35, 90, 15), repo.getFrequentTimerPresets(4))

        repo.startTimerWithDuration(50)
        repo.startTimerWithDuration(50)
        repo.startTimerWithDuration(50)
        repo.startTimerWithDuration(50)
        // Top 4: 50 (4), 10 (3), 35 (2), 90 (1)
        assertEquals(listOf(50, 10, 35, 90), repo.getFrequentTimerPresets(4))
    }

    @Test
    fun extendTimerMinutes_addsTimeToRunningAndCompletedTimers() {
        val started = repo.startTimerWithDuration(10, recordUsage = false).timer
        assertTrue(started.isRunning)
        assertEquals(10, started.durationMinutes)
        assertEquals(600, started.effectiveRemainingSeconds(nowMs))

        advanceMinutes(6)
        val extended = repo.extendTimerMinutes(5).timer
        assertTrue(extended.isRunning)
        assertEquals(15, extended.durationMinutes)
        assertEquals(9 * 60, extended.effectiveRemainingSeconds(nowMs))

        // Advance past completion and extend +5m
        advanceMinutes(15)
        assertTrue(extended.isCompleted(nowMs))
        val revived = repo.extendTimerMinutes(5).timer
        assertTrue(revived.isRunning)
        assertEquals(5 * 60, revived.effectiveRemainingSeconds(nowMs))
    }

    @Test
    fun pinnedTask_sortsFirst_andCannotBeDeletedUntilUnpinned() {
        val deadline = nowMs + 86_400_000L
        val (_, workBucket) = repo.createBucket("Work")
        repo.addTask("Quick task", "", takeTimeMinutes = 10, deadlineAtMs = deadline, bucketId = workBucket.id)
        val afterLong = repo.addTask(
            "Long pinned",
            "",
            takeTimeMinutes = 90,
            deadlineAtMs = deadline,
            bucketId = workBucket.id,
            isPinned = true
        )

        val ordered = afterLong.bucketById(workBucket.id)!!.orderedTasks
        assertEquals(listOf("Long pinned", "Quick task"), ordered.map { it.title })

        val pinnedId = ordered.first().id
        val quickId = ordered.last().id

        // Pinned task cannot be deleted directly or via bucket deletion
        val afterAttemptDelete = repo.deleteTask(pinnedId, bucketId = workBucket.id)
        assertEquals(2, afterAttemptDelete.bucketById(workBucket.id)!!.tasks.size)
        assertTrue(afterAttemptDelete.deletedHistory.isEmpty())

        val afterAttemptBucketDelete = repo.deleteBucket(workBucket.id)
        assertEquals(2, afterAttemptBucketDelete.buckets.size)

        // Unpinning allows deletion
        advanceMinutes(1)
        val afterUnpin = repo.toggleTaskPinned(pinnedId, bucketId = workBucket.id)
        assertFalse(afterUnpin.bucketById(workBucket.id)!!.tasks.first { it.id == pinnedId }.isPinned)
        assertEquals(
            listOf("Quick task", "Long pinned"),
            afterUnpin.bucketById(workBucket.id)!!.orderedTasks.map { it.title }
        )

        val afterDelete = repo.deleteTask(pinnedId, bucketId = workBucket.id)
        assertEquals(listOf(quickId), afterDelete.bucketById(workBucket.id)!!.tasks.map { it.id })
        assertEquals(listOf(pinnedId), afterDelete.deletedHistory.map { it.task.id })
    }

    @Test
    fun pinnedDeletedHistoryTask_neverAutoExpiresAfter30Days_andSurvivesClearUntilUnpinned() {
        val deadline = nowMs + 86_400_000L
        val (_, studyBucket) = repo.createBucket("Study")
        repo.addTask("Keep me", "", takeTimeMinutes = 25, deadlineAtMs = deadline, bucketId = studyBucket.id)
        val added = repo.addTask("Expire me", "", takeTimeMinutes = 15, deadlineAtMs = deadline, bucketId = studyBucket.id)
        val tasks = added.bucketById(studyBucket.id)!!.tasks
        val keepId = tasks.first { it.title == "Keep me" }.id
        val expireId = tasks.first { it.title == "Expire me" }.id

        repo.deleteTask(keepId, bucketId = studyBucket.id)
        repo.deleteTask(expireId, bucketId = studyBucket.id)

        // Pin "Keep me" inside deleted history
        advanceMinutes(1)
        val afterPin = repo.toggleDeletedTaskPinned(keepId)
        val keepEntry = afterPin.deletedHistory.first { it.task.id == keepId }
        assertTrue(keepEntry.task.isPinned)
        assertTrue(keepEntry.formattedDeletedMeta(nowMs).endsWith("Pinned"))

        // Permanent delete & clear history skip pinned task, remove unpinned task
        val afterPerm = repo.permanentlyDeleteHistoryTask(keepId)
        assertEquals(2, afterPerm.deletedHistory.size)

        val afterClear = repo.clearDeletedHistory()
        assertEquals(listOf(keepId), afterClear.deletedHistory.map { it.task.id })

        // Re-add another unpinned deleted task and advance 35 days
        val reAdded = repo.addTask("Old unpinned", "", takeTimeMinutes = 20, deadlineAtMs = deadline, bucketId = studyBucket.id)
        val oldId = reAdded.bucketById(studyBucket.id)!!.tasks.first().id
        repo.deleteTask(oldId, bucketId = studyBucket.id)

        advanceHours(35L * 24L)
        val pruned = repo.pruneExpiredDeletedHistory()
        assertEquals(listOf(keepId), pruned.activeDeletedHistory(nowMs).map { it.task.id })
        assertEquals(listOf(keepId), pruned.deletedHistory.map { it.task.id })

        // Once unpinned after 35 days, it expires immediately
        val afterUnpin = repo.toggleDeletedTaskPinned(keepId)
        val prunedAfterUnpin = repo.pruneExpiredDeletedHistory()
        assertTrue(afterUnpin.activeDeletedHistory(nowMs).isEmpty())
        assertTrue(prunedAfterUnpin.deletedHistory.isEmpty())
    }

    @Test
    fun timerUsage_tracksLastAndCurrentDistinctly() {
        // Fresh state falls back to current timer duration and null last
        val (initialLast, initialCurrent) = repo.getLastAndCurrentTimerMinutes()
        assertEquals(null, initialLast)
        assertEquals(25, initialCurrent)

        // First recorded duration sets current, leaves last null
        repo.recordTimerUsage(15)
        assertEquals(null to 15, repo.getLastAndCurrentTimerMinutes())

        // Recording a different duration shifts 15 -> last and sets 45 -> current
        repo.recordTimerUsage(45)
        assertEquals(15 to 45, repo.getLastAndCurrentTimerMinutes())

        // Repeating the same current duration keeps last distinct at 15
        repo.recordTimerUsage(45)
        assertEquals(15 to 45, repo.getLastAndCurrentTimerMinutes())
    }

    @Test
    fun subtasks_editTitleAndTime_preservesIdDoneAndCreatedTimestamp() {
        val deadline = nowMs + 2L * 86_400_000L
        val added = repo.addTask(
            title = "Ship feature",
            takeTimeMinutes = 60,
            manualTakeTime = true,
            deadlineAtMs = deadline,
            subtasks = listOf(
                SubTask(id = "", title = "Write code", takeTimeMinutes = 20),
                SubTask(id = "", title = "Verify", takeTimeMinutes = 10)
            )
        )
        val task = added.orderedTasks.first()
        val verifySub = task.orderedSubTasks.first { it.title == "Verify" }
        val writeSub = task.orderedSubTasks.first { it.title == "Write code" }
        val origCreated = verifySub.createdAtMs

        advanceMinutes(5)
        val afterCheck = repo.toggleSubTaskDone(task.id, verifySub.id).orderedTasks.first()
        val checkedVerify = afterCheck.subtasks.first { it.id == verifySub.id }
        val origDoneTs = checkedVerify.doneUpdatedAtMs
        assertTrue(checkedVerify.done)

        advanceMinutes(5)
        val editedSubs = listOf(
            writeSub,
            checkedVerify.copy(title = "Verify on device", takeTimeMinutes = 25)
        )
        val updated = repo.updateTask(
            taskId = task.id,
            title = task.title,
            description = task.description,
            takeTimeMinutes = task.takeTimeMinutes,
            manualTakeTime = task.manualTakeTime,
            deadlineAtMs = task.deadlineAtMs,
            subtasks = editedSubs
        ).orderedTasks.first()

        assertEquals(2, updated.subtasks.size)
        assertTrue(updated.deletedSubtasks.isEmpty())
        val updatedVerify = updated.subtasks.first { it.id == verifySub.id }
        assertEquals("Verify on device", updatedVerify.title)
        assertEquals(25, updatedVerify.takeTimeMinutes)
        assertTrue(updatedVerify.done)
        assertEquals(origCreated, updatedVerify.createdAtMs)
        assertEquals(origDoneTs, updatedVerify.doneUpdatedAtMs)
        assertEquals(nowMs, updatedVerify.titleUpdatedAtMs)
        assertEquals(nowMs, updatedVerify.takeTimeUpdatedAtMs)
    }

    @Test
    fun reorderBuckets_persistsAndSurvivesMerge() {
        val defaultId = repo.loadState().buckets.first().id
        repo.renameBucket(defaultId, "First")
        advanceMinutes(1)
        val (_, second) = repo.createBucket("Second")
        advanceMinutes(1)
        val (_, third) = repo.createBucket("Third")

        assertEquals(listOf("First", "Second", "Third"), repo.loadState().buckets.map { it.name })

        // Same order is a no-op
        assertEquals(
            listOf("First", "Second", "Third"),
            repo.reorderBuckets(listOf(defaultId, second.id, third.id)).buckets.map { it.name }
        )

        // Drag Third to top -> [Third, First, Second]
        advanceMinutes(1)
        val afterReorder = repo.reorderBuckets(listOf(third.id, defaultId, second.id))
        assertEquals(listOf("Third", "First", "Second"), afterReorder.buckets.map { it.name })

        // Persists across reload
        val reloaded = HotStateStore(tempDir) { nowMs }.read()
        assertEquals(listOf("Third", "First", "Second"), reloaded.buckets.map { it.name })

        // Merging with an older remote state (createdAt order, no explicit sortOrder) preserves local order
        val staleRemote = HotState(
            buckets = listOf(
                TaskBucket(id = defaultId, name = "First", createdAtMs = 1L, updatedAtMs = 1L),
                TaskBucket(id = second.id, name = "Second", createdAtMs = 2L, updatedAtMs = 2L),
                TaskBucket(id = third.id, name = "Third", createdAtMs = 3L, updatedAtMs = 3L)
            )
        )
        val merged = reloaded.mergeWith(staleRemote, nowMs)
        assertEquals(listOf("Third", "First", "Second"), merged.buckets.map { it.name })

        // Partial id list preserves any unmentioned bucket at the end
        advanceMinutes(1)
        val afterPartial = repo.reorderBuckets(listOf(second.id))
        assertEquals(listOf("Second", "Third", "First"), afterPartial.buckets.map { it.name })

        // Newly added bucket appends at the bottom
        advanceMinutes(1)
        val afterCreate = repo.createBucket("Fourth").first
        assertEquals(listOf("Second", "Third", "First", "Fourth"), afterCreate.buckets.map { it.name })
    }

    @Test
    fun markdownAttachment_linksTaskAndSubtaskPersistsToDiskAndMergesCommutatively() {
        val deadline = nowMs + 86_400_000L
        val added = repo.addTask(
            title = "Design API",
            takeTimeMinutes = 30,
            deadlineAtMs = deadline,
            subtasks = listOf(SubTask(id = "", title = "Schema", takeTimeMinutes = 15))
        )
        val task = added.orderedTasks.first()
        val sub = task.subtasks.first()
        assertFalse(task.hasMarkdown)
        assertFalse(sub.hasMarkdown)

        advanceMinutes(1)
        repo.updateTaskMarkdown(task.id, "design-api.md", "# API\n\n- [ ] Auth")
        advanceMinutes(1)
        val afterMd = repo.updateSubTaskMarkdown(task.id, sub.id, "schema.md", "## SQLite")

        val tWithMd = afterMd.orderedTasks.first()
        val sWithMd = tWithMd.subtasks.first()
        assertTrue(tWithMd.hasMarkdown)
        assertTrue(sWithMd.hasMarkdown)
        assertEquals("design-api.md", tWithMd.mdFileName)
        assertEquals("schema.md", sWithMd.mdFileName)

        // Materialized real .md files on disk
        val taskFile = MarkdownFileStore.docDiskFile(tempDir, task.id, "design-api.md", task.title)
        val subFile = MarkdownFileStore.docDiskFile(tempDir, sub.id, "schema.md", sub.title)
        assertTrue(taskFile.exists())
        assertTrue(subFile.exists())
        assertEquals("# API\n\n- [ ] Auth", taskFile.readText())
        assertEquals("## SQLite", subFile.readText())

        // Editing task/subtask metadata preserves attached .md documents
        advanceMinutes(2)
        val afterTaskEdit = repo.updateTask(
            taskId = task.id,
            title = "Design API v2",
            description = "Notes",
            takeTimeMinutes = 45,
            deadlineAtMs = deadline + 3_600_000L,
            subtasks = listOf(sWithMd.copy(title = "SQLite Schema", takeTimeMinutes = 20))
        ).orderedTasks.first()
        assertEquals("design-api.md", afterTaskEdit.mdFileName)
        assertEquals("# API\n\n- [ ] Auth", afterTaskEdit.mdContent)
        assertEquals("schema.md", afterTaskEdit.subtasks.first().mdFileName)
        assertEquals("## SQLite", afterTaskEdit.subtasks.first().mdContent)

        // Commutative CRDT merge with stale remote preserves newer .md attachment
        val staleRemote = HotState(
            buckets = listOf(
                TaskBucket(
                    id = afterMd.buckets.first().id,
                    name = afterMd.buckets.first().name,
                    tasks = listOf(task.copy(title = "Older Remote", updatedAtMs = nowMs + 600_000L))
                )
            )
        )
        val reloaded = HotStateStore(tempDir) { nowMs }.read()
        val ab = reloaded.mergeWith(staleRemote, nowMs)
        val ba = staleRemote.mergeWith(reloaded, nowMs)
        assertEquals(ab, ba)
        assertEquals("design-api.md", ab.orderedTasks.first().mdFileName)
        assertEquals("## SQLite", ab.orderedTasks.first().subtasks.first().mdContent)
    }

    @Test
    fun markdownFileStore_sanitizesPathTraversalOwnerId() {
        val state = HotState(
            buckets = listOf(
                TaskBucket(
                    id = "b1",
                    name = "B1",
                    tasks = listOf(
                        TaskNote(
                            id = "../../outside",
                            title = "Safe Title",
                            takeTimeMinutes = 10,
                            deadlineAtMs = nowMs + 60_000L,
                            createdAtMs = nowMs,
                            updatedAtMs = nowMs,
                            mdFileName = "../bad.md",
                            mdContent = "# Safe",
                            mdUpdatedAtMs = nowMs
                        )
                    )
                )
            )
        )
        MarkdownFileStore.syncToDisk(tempDir, state)
        val root = MarkdownFileStore.mdNotesRoot(tempDir).canonicalPath
        val expected = MarkdownFileStore.docDiskFile(tempDir, "../../outside", "../bad.md", "Safe Title")
        assertTrue(expected.canonicalPath.startsWith(root + java.io.File.separator))
        assertTrue(expected.exists())
        assertEquals("# Safe", expected.readText())
    }

    @Test
    fun linuxHotStateJson_withTaskAndSubtaskMarkdown_parsesMergesAndPersists() {
        val linuxPayload = JSONObject()
            .put("version", 4)
            .put("theme", "ink")
            .put(
                "buckets",
                JSONArray().put(
                    JSONObject()
                        .put("id", TaskBucket.DEFAULT_BUCKET_ID)
                        .put("name", TaskBucket.DEFAULT_BUCKET_NAME)
                        .put("createdAtMs", 0L)
                        .put("updatedAtMs", nowMs + 10_000L)
                        .put("nameUpdatedAtMs", 0L)
                        .put(
                            "tasks",
                            JSONArray().put(
                                JSONObject()
                                    .put("id", "task_linux_md")
                                    .put("title", "Linux Spec")
                                    .put("description", "")
                                    .put("takeTimeMinutes", 25)
                                    .put("manualTakeTime", false)
                                    .put("deadlineAtMs", nowMs + 86_400_000L)
                                    .put("createdAtMs", nowMs)
                                    .put("updatedAtMs", nowMs + 10_000L)
                                    .put("titleUpdatedAtMs", nowMs)
                                    .put("descriptionUpdatedAtMs", nowMs)
                                    .put("takeTimeUpdatedAtMs", nowMs)
                                    .put("deadlineUpdatedAtMs", nowMs)
                                    .put("bucketUpdatedAtMs", nowMs)
                                    .put("isImportant", false)
                                    .put("importantUpdatedAtMs", nowMs)
                                    .put("isPinned", false)
                                    .put("pinnedUpdatedAtMs", nowMs)
                                    .put("isSubNotesVisible", false)
                                    .put("mdFileName", "linux-spec.md")
                                    .put("mdContent", "# From Linux\n\nks1:not-a-key-literal")
                                    .put("mdUpdatedAtMs", nowMs + 10_000L)
                                    .put(
                                        "subtasks",
                                        JSONArray().put(
                                            JSONObject()
                                                .put("id", "sub_linux_md")
                                                .put("title", "Sub Spec")
                                                .put("takeTimeMinutes", 10)
                                                .put("done", false)
                                                .put("createdAtMs", nowMs)
                                                .put("updatedAtMs", nowMs + 12_000L)
                                                .put("titleUpdatedAtMs", nowMs)
                                                .put("takeTimeUpdatedAtMs", nowMs)
                                                .put("doneUpdatedAtMs", nowMs)
                                                .put("mdFileName", "sub-linux.md")
                                                .put("mdContent", "## Sub From Linux")
                                                .put("mdUpdatedAtMs", nowMs + 12_000L)
                                        )
                                    )
                                    .put("deletedSubtasks", JSONArray())
                            )
                        )
                )
            )
            .put("widgetBindings", JSONObject())
            .put("timer", RunwayTimerState.initial(25).toJson())
            .put("deletedHistory", JSONArray())
            .put("deletedBuckets", JSONArray())
            .put("purgedTasks", JSONArray())

        val remote = HotState.fromJson(linuxPayload)
        val merged = repo.mergeRemoteState(remote)
        val task = merged.orderedTasks.first { it.id == "task_linux_md" }
        assertEquals("linux-spec.md", task.mdFileName)
        assertEquals("# From Linux\n\nks1:not-a-key-literal", task.mdContent)
        assertEquals("sub-linux.md", task.subtasks.first().mdFileName)
        assertEquals("## Sub From Linux", task.subtasks.first().mdContent)

        val reloaded = HotStateStore(tempDir) { nowMs }.read()
        val reloadedTask = reloaded.orderedTasks.first { it.id == "task_linux_md" }
        assertEquals("# From Linux\n\nks1:not-a-key-literal", reloadedTask.mdContent)
        assertEquals("## Sub From Linux", reloadedTask.subtasks.first().mdContent)

        val taskDisk = MarkdownFileStore.docDiskFile(tempDir, "task_linux_md", "linux-spec.md", "Linux Spec")
        assertTrue(taskDisk.exists())
        assertEquals("# From Linux\n\nks1:not-a-key-literal", taskDisk.readText())
    }

    @Test
    fun updateTaskMarkdown_succeedsWhenBucketIdIsStale() {
        val deadline = nowMs + 86_400_000L
        val defaultId = repo.loadState().buckets.first().id
        val (_, workBucket) = repo.createBucket("Work")
        val added = repo.addTask("Moved Task", takeTimeMinutes = 25, deadlineAtMs = deadline, bucketId = defaultId)
        val task = added.bucketById(defaultId)!!.tasks.first()

        repo.updateTask(
            taskId = task.id,
            title = task.title,
            description = task.description,
            takeTimeMinutes = task.takeTimeMinutes,
            deadlineAtMs = task.deadlineAtMs,
            targetBucketId = workBucket.id
        )

        val afterMd = repo.updateTaskMarkdown(
            taskId = task.id,
            fileName = "moved.md",
            content = "# Still saves",
            bucketId = defaultId
        )
        val updatedTask = afterMd.bucketById(workBucket.id)!!.tasks.first { it.id == task.id }
        assertEquals("moved.md", updatedTask.mdFileName)
        assertEquals("# Still saves", updatedTask.mdContent)
    }

    @Test
    fun sync_mergesSubtaskVisibilityAndBucketOrderCommutatively() {
        val deadline = nowMs + 86_400_000L
        val defaultId = repo.loadState().buckets.first().id
        val (_, workBucket) = repo.createBucket("Work")
        repo.addTask(
            title = "Parent",
            takeTimeMinutes = 25,
            deadlineAtMs = deadline,
            subtasks = listOf(SubTask(id = "sub_vis_1", title = "Child", takeTimeMinutes = 10)),
            bucketId = defaultId
        )
        val taskId = repo.loadState().bucketById(defaultId)!!.tasks.first().id

        // Open subtasks on Android and advance clock before remote updates arrive
        nowMs += 5_000L
        val afterOpen = repo.toggleTaskSubNotes(taskId, defaultId)
        val openedTask = afterOpen.bucketById(defaultId)!!.tasks.first()
        assertTrue(openedTask.isSubNotesVisible)
        assertEquals(nowMs, openedTask.subNotesVisibleUpdatedAtMs)

        // Simulate Linux peer reordering [Work, Default] later and toggling subtask visibility
        val linuxPayload = JSONObject()
            .put("version", 4)
            .put(
                "buckets",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("id", workBucket.id)
                            .put("name", "Work")
                            .put("createdAtMs", workBucket.createdAtMs)
                            .put("updatedAtMs", nowMs + 10_000L)
                            .put("nameUpdatedAtMs", workBucket.nameUpdatedAtMs)
                            .put("sortOrder", 0)
                            .put("orderUpdatedAtMs", nowMs + 10_000L)
                            .put("tasks", JSONArray())
                    )
                    .put(
                        JSONObject()
                            .put("id", defaultId)
                            .put("name", TaskBucket.DEFAULT_BUCKET_NAME)
                            .put("createdAtMs", 0L)
                            .put("updatedAtMs", nowMs + 12_000L)
                            .put("nameUpdatedAtMs", 0L)
                            .put("sortOrder", 1)
                            .put("orderUpdatedAtMs", nowMs + 10_000L)
                            .put(
                                "tasks",
                                JSONArray().put(
                                    openedTask.toJson()
                                        .put("isSubNotesVisible", false)
                                        .put("subNotesVisibleUpdatedAtMs", nowMs + 12_000L)
                                        .put("updatedAtMs", nowMs + 12_000L)
                                )
                            )
                    )
            )
            .put("widgetBindings", JSONObject())
            .put("timer", RunwayTimerState.initial(25).toJson())
            .put("deletedHistory", JSONArray())
            .put("deletedBuckets", JSONArray())
            .put("purgedTasks", JSONArray())

        val remote = HotState.fromJson(linuxPayload)
        val mergedAb = afterOpen.mergeWith(remote, nowMs + 15_000L)
        val mergedBa = remote.mergeWith(afterOpen, nowMs + 15_000L)
        assertEquals(mergedAb, mergedBa)
        assertEquals(listOf(workBucket.id, defaultId), mergedAb.buckets.map { it.id })
        val mergedTask = mergedAb.bucketById(defaultId)!!.tasks.first()
        assertFalse(mergedTask.isSubNotesVisible)
        assertEquals(nowMs + 12_000L, mergedTask.subNotesVisibleUpdatedAtMs)
    }

    @Test
    fun unlinkedMdBucket_archivePinDeleteRestoreAnd30DayRetention() {
        val deadline = nowMs + 86_400_000L
        val defaultId = repo.loadState().buckets.first().id
        val added = repo.addTask(
            title = "Architecture",
            takeTimeMinutes = 25,
            deadlineAtMs = deadline,
            subtasks = listOf(SubTask(id = "sub_md_1", title = "API Notes", takeTimeMinutes = 10)),
            bucketId = defaultId
        )
        val taskId = added.buckets.first().tasks.first().id

        // Unlinking when no markdown is attached does not create an entry
        val afterEmptyUnlink = repo.updateTaskMarkdown(taskId, "", "", bucketId = defaultId)
        assertTrue(afterEmptyUnlink.unlinkedMdHistory.isEmpty())

        // Attach markdown to task & subtask, then unlink both
        repo.updateTaskMarkdown(taskId, "arch.md", "# System Architecture", bucketId = defaultId)
        repo.updateSubTaskMarkdown(taskId, "sub_md_1", "api.md", "## Endpoints", bucketId = defaultId)

        nowMs += 1_000L
        repo.updateTaskMarkdown(taskId, "", "", bucketId = defaultId)
        nowMs += 1_000L
        val afterUnlinks = repo.updateSubTaskMarkdown(taskId, "sub_md_1", "", "", bucketId = defaultId)

        val active = afterUnlinks.activeUnlinkedMdHistory(nowMs)
        assertEquals(2, active.size)
        assertEquals("api.md", active[0].fileName)
        assertEquals("arch.md", active[1].fileName)

        val subEntryId = active[0].id
        val taskEntryId = active[1].id

        // Pinning prevents permanent deletion and prevents 30-day expiry
        val afterPin = repo.toggleUnlinkedMdPinned(taskEntryId)
        assertTrue(afterPin.unlinkedMdHistory.first { it.id == taskEntryId }.isPinned)
        val afterBlockedDelete = repo.permanentlyDeleteUnlinkedMd(taskEntryId)
        assertEquals(2, afterBlockedDelete.unlinkedMdHistory.size)

        // Advance past 30 days -> unpinned api.md expires, pinned arch.md remains
        nowMs += DeletedTaskEntry.RETENTION_MS + 1_000L
        val afterPrune = repo.pruneExpiredDeletedHistory()
        assertEquals(1, afterPrune.unlinkedMdHistory.size)
        assertEquals(taskEntryId, afterPrune.unlinkedMdHistory.first().id)

        // Restore pinned arch.md back to original task
        val afterRestore = repo.restoreUnlinkedMd(taskEntryId)
        assertTrue(afterRestore.unlinkedMdHistory.isEmpty())
        val restoredTask = afterRestore.bucketById(defaultId)!!.tasks.first { it.id == taskId }
        assertEquals("arch.md", restoredTask.mdFileName)
        assertEquals("# System Architecture", restoredTask.mdContent)

        // Unlink again, unpin/delete permanently -> creates purge tombstone
        nowMs += 1_000L
        val reUnlinked = repo.updateTaskMarkdown(taskId, "", "", bucketId = defaultId)
        val reId = reUnlinked.unlinkedMdHistory.first().id
        val afterDelete = repo.permanentlyDeleteUnlinkedMd(reId)
        assertTrue(afterDelete.unlinkedMdHistory.isEmpty())
        assertTrue(afterDelete.purgedUnlinkedMd.any { it.id == reId })

        // Verify subtask entry ID was distinct and non-empty
        assertTrue(subEntryId.isNotBlank())
    }

    @Test
    fun unlinkedMd_jsonRoundTripAndSyncMerge() {
        val deadline = nowMs + 86_400_000L
        val defaultId = repo.loadState().buckets.first().id
        val taskId = repo.addTask("Sync Doc", takeTimeMinutes = 25, deadlineAtMs = deadline, bucketId = defaultId)
            .buckets.first().tasks.first().id
        repo.updateTaskMarkdown(taskId, "sync.md", "# Sync Content", bucketId = defaultId)
        nowMs += 500L
        val devA = repo.updateTaskMarkdown(taskId, "", "", bucketId = defaultId)
        val entryId = devA.unlinkedMdHistory.first().id

        // JSON round-trip preserves unlinkedMdHistory
        val roundTrip = HotState.fromJson(devA.toJson())
        assertEquals(devA.unlinkedMdHistory, roundTrip.unlinkedMdHistory)

        // Sync to peer B, pin on A, verify symmetric merge
        val devB = roundTrip
        val pinnedA = devA.copy(
            unlinkedMdHistory = devA.unlinkedMdHistory.map {
                it.copy(isPinned = true, pinnedUpdatedAtMs = nowMs + 1_000L)
            }
        )
        val mergedAb = pinnedA.mergeWith(devB, nowMs + 2_000L)
        val mergedBa = devB.mergeWith(pinnedA, nowMs + 2_000L)
        assertEquals(mergedAb, mergedBa)
        assertTrue(mergedAb.unlinkedMdHistory.first { it.id == entryId }.isPinned)
    }

    @Test
    fun noopMutations_doNotTriggerAutoSyncCallback() {
        var autoSyncCalls = 0
        var taskMutatedCalls = 0
        var timerMutatedCalls = 0
        val trackedRepo = RamNotesRepository(
            hotStore = hotStore,
            onTasksMutated = { taskMutatedCalls++ },
            onTimerMutated = { timerMutatedCalls++ },
            onLocalAutoSync = { autoSyncCalls++ },
            nowProvider = { nowMs }
        )

        val state = trackedRepo.loadState()
        val bucket = state.buckets.first()

        // No-op operations must not trigger auto-sync or widget refreshes
        trackedRepo.pruneExpiredDeletedHistory()
        trackedRepo.renameBucket(bucket.id, bucket.name)
        trackedRepo.completeTimerIfExpired()
        assertEquals(0, autoSyncCalls)
        assertEquals(0, taskMutatedCalls)
        assertEquals(0, timerMutatedCalls)

        // Real task and timer mutations trigger callbacks once each
        trackedRepo.addTask("Real Task", takeTimeMinutes = 15, deadlineAtMs = nowMs + 86_400_000L)
        assertEquals(1, autoSyncCalls)
        assertEquals(1, taskMutatedCalls)

        trackedRepo.startTimerWithDuration(20, recordUsage = false)
        assertEquals(2, autoSyncCalls)
        assertEquals(1, timerMutatedCalls)
    }

    @Test
    fun overdueTasks_removedFromActiveBucket_andFormattedWithoutOverdueOrDueTag() {
        val upcomingDeadline = nowMs + 86_400_000L
        val pastDeadline = nowMs - 60_000L

        repo.addTask("Upcoming", takeTimeMinutes = 20, deadlineAtMs = upcomingDeadline)
        val state = repo.addTask("Late", takeTimeMinutes = 10, deadlineAtMs = pastDeadline)

        val bucket = state.buckets.first()
        val active = bucket.activeTasks(nowMs)
        val overdue = bucket.overdueTasks(nowMs)

        assertEquals(listOf("Upcoming"), active.map { it.title })
        assertEquals(listOf("Late"), overdue.map { it.title })

        val upcomingTask = active.first()
        val overdueTask = overdue.first()
        assertFalse(upcomingTask.isOverdue(nowMs))
        assertTrue(overdueTask.isOverdue(nowMs))

        val upcomingLabel = upcomingTask.formattedDeadline(nowMs)
        val overdueLabel = overdueTask.formattedDeadline(nowMs)
        assertTrue("Expected 'Due ...', got: $upcomingLabel", upcomingLabel.startsWith("Due "))
        assertFalse("Expected no 'Overdue' tag, got: $overdueLabel", overdueLabel.contains("Overdue"))
        assertFalse("Expected no 'Due ' prefix on overdue task, got: $overdueLabel", overdueLabel.startsWith("Due "))
    }

    @Test
    fun optionalDetails_defaultToUnsetAndDoNotAutoCalculateFromSubtasks() {
        val state = repo.addTask(
            title = "Bare Task",
            subtasks = listOf(
                SubTask(id = "", title = "Timed Sub", takeTimeMinutes = 15),
                SubTask(id = "", title = "Plain Sub")
            )
        )
        val bucket = state.buckets.first()
        val task = bucket.activeTasks(nowMs).single()

        assertEquals(0, task.takeTimeMinutes)
        assertFalse(task.hasTakeTime)
        assertEquals("", task.formattedTakeTime())
        assertEquals(0L, task.deadlineAtMs)
        assertFalse(task.hasDeadline)
        assertEquals("", task.formattedDeadline(nowMs))
        assertFalse(task.isOverdue(nowMs))
        assertEquals(0, task.deadlineColorLevel(nowMs))

        val subs = task.orderedSubTasks
        assertEquals("Timed Sub", subs[0].title)
        assertTrue(subs[0].hasTakeTime)
        assertEquals("15m", subs[0].formattedTakeTime())
        assertEquals("Plain Sub", subs[1].title)
        assertFalse(subs[1].hasTakeTime)
        assertEquals("", subs[1].formattedTakeTime())

        // Round-trip through JSON & merge preserves 0 (unset) values
        val parsed = HotState.fromJson(state.toJson())
        val merged = parsed.mergeWith(state, nowMs)
        val mergedTask = merged.buckets.first().tasks.single()
        assertEquals(0, mergedTask.takeTimeMinutes)
        assertEquals(0L, mergedTask.deadlineAtMs)
        assertEquals(0, mergedTask.subtasks.first { it.title == "Plain Sub" }.takeTimeMinutes)
    }

    @Test
    fun orderedTasks_placesUnsetDurationAndDeadlineAfterExplicitValues() {
        repo.addTask(title = "Unset")
        repo.addTask(title = "Timed", takeTimeMinutes = 15)
        repo.addTask(title = "Deadline Only", deadlineAtMs = nowMs + 86_400_000L)

        val ordered = repo.loadState().buckets.first().activeTasks(nowMs).map { it.title }
        assertEquals(listOf("Timed", "Deadline Only", "Unset"), ordered)
    }
}
