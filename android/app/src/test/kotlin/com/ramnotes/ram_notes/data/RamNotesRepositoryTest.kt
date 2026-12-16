package com.ramnotes.ram_notes.data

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
    fun deadlineColor_transitionsFromClearToFullBlue() {
        val deadline = nowMs + 7L * 86_400_000L
        val state = repo.addTask("Report", "", takeTimeMinutes = 30, deadlineAtMs = deadline)
        val task = state.orderedTasks.first()

        // 7 days left -> completely clear
        assertEquals(0, task.deadlineColorLevel(nowMs))
        assertEquals(0, (task.deadlineFillColorArgb(nowMs) ushr 24) and 0xFF)
        assertFalse(task.usesLightTextOnCard(nowMs))

        // 6 days pass (1 day left) -> medium-strong blue
        advanceHours(6L * 24L)
        val midLevel = task.deadlineColorLevel(nowMs)
        assertTrue("Expected midLevel in 4..8, got $midLevel", midLevel in 4..8)

        // Past deadline -> full blue (alpha = 255, level = 10, light text)
        advanceHours(24L)
        assertEquals(10, task.deadlineColorLevel(nowMs))
        assertEquals(255, (task.deadlineFillColorArgb(nowMs) ushr 24) and 0xFF)
        assertEquals(0xFF2563EB.toInt(), task.deadlineFillColorArgb(nowMs))
        assertTrue(task.usesLightTextOnCard(nowMs))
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
}
