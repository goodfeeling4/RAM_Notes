package com.ramnotes.ram_notes.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class InMemoryArchiveStore : ArchiveStore {
    private val map = linkedMapOf<String, CaptureItem>()

    override fun insertOrUpdate(item: CaptureItem) {
        map[item.id] = item
    }

    override fun insertBatch(items: List<CaptureItem>) {
        items.forEach { map[it.id] = it }
    }

    override fun findById(id: String): CaptureItem? = map[id]

    override fun searchKeepers(query: String, limit: Int): List<CaptureItem> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        return map.values
            .filter { it.stage == LifecycleStage.keeper && it.matchesQuery(q) }
            .sortedByDescending { it.updatedAtMs }
            .take(limit)
    }

    override fun searchColdBuffer(query: String, limit: Int): List<CaptureItem> {
        val q = query.trim().lowercase()
        return map.values
            .filter { it.stage == LifecycleStage.coldBuffer && (q.isEmpty() || it.matchesQuery(q)) }
            .sortedByDescending { it.updatedAtMs }
            .take(limit)
    }

    override fun countByStage(stage: LifecycleStage): Int =
        map.values.count { it.stage == stage }

    override fun deleteById(id: String) {
        map.remove(id)
    }

    override fun purgeExpired(nowMs: Long): Int {
        val toDelete = map.values
            .filter { it.stage == LifecycleStage.coldBuffer && it.shouldAutoPurge(nowMs) }
            .map { it.id }
        toDelete.forEach { map.remove(it) }
        return toDelete.size
    }
}

class RamNotesRepositoryTest {
    private lateinit var tempDir: File
    private var nowMs: Long = 1_764_579_600_000L // 2025-12-01T09:00:00Z
    private lateinit var hotStore: HotStateStore
    private lateinit var archive: InMemoryArchiveStore
    private lateinit var repo: RamNotesRepository

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("ram_notes_kotlin_test_").toFile()
        nowMs = 1_764_579_600_000L
        hotStore = HotStateStore(tempDir) { nowMs }
        archive = InMemoryArchiveStore()
        repo = RamNotesRepository(hotStore, archive, nowProvider = { nowMs })
        repo.loadAndSync()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun advanceDays(days: Int) {
        nowMs += days * CaptureItem.DAY_MS
    }

    private fun advanceMinutes(minutes: Int) {
        nowMs += minutes * 60_000L
    }

    @Test
    fun nowCard_enforcesMax3Steps_andFormatsResumeStrip() {
        repo.updateNowTitle("Ship widget sync")
        repo.addNowStep("Step 1")
        repo.addNowStep("Step 2")
        repo.addNowStep("Step 3")
        val after4 = repo.addNowStep("Step 4 ignored")

        assertEquals(3, after4.nowCard.steps.size)
        assertEquals(listOf("Step 1", "Step 2", "Step 3"), after4.nowCard.steps.map { it.text })

        val toggled = repo.toggleNowStep(after4.nowCard.steps[1].id)
        assertTrue(toggled.nowCard.steps[1].done)

        val resumed = repo.updateResumeStrip("pending ops test", "run unit test")
        assertEquals(
            "Stopped at pending ops test → Next tiny step: run unit test",
            resumed.nowCard.formattedResumeLine
        )

        val cleared = repo.overwriteNowCard()
        assertFalse(cleared.nowCard.isEmpty) // Resume strip remains
        assertEquals("", cleared.nowCard.title)
        assertTrue(cleared.nowCard.steps.isEmpty())
        assertTrue(cleared.activeItems.isEmpty())
    }

    @Test
    fun runwayTimer_shiftsInFinal5Minutes_andStopsAtZero() {
        repo.setTimerPreset(15)
        val started = repo.toggleTimerRunning()
        assertTrue(started.nowCard.timer.isRunning)
        assertFalse(started.nowCard.timer.isFinalFiveMinutes(nowMs))

        advanceMinutes(10)
        assertEquals(300, started.nowCard.timer.effectiveRemainingSeconds(nowMs))
        assertTrue(started.nowCard.timer.isFinalFiveMinutes(nowMs))
        assertFalse(started.nowCard.timer.isCompleted(nowMs))

        advanceMinutes(5)
        assertEquals(0, started.nowCard.timer.effectiveRemainingSeconds(nowMs))
        assertTrue(started.nowCard.timer.isCompleted(nowMs))
    }

    @Test
    fun parseCaptureInput_routesBangAndKeepPrefixesToKeepers() {
        assertEquals(ParsedCapture("buy SSD", true), parseCaptureInput("!buy SSD"))
        assertEquals(ParsedCapture("prod endpoint", true), parseCaptureInput("KEEP: prod endpoint"))
        assertEquals(ParsedCapture("check logs", false), parseCaptureInput("check logs"))
    }

    @Test
    fun lifecycle_activeToDimmedToColdBufferToPurge_andKeepersSurvive() {
        val normalRes = repo.addCapture("Temporary thought")
        val keeperRes = repo.addCapture("!Permanent fact")
        assertFalse(normalRes.savedAsKeeper)
        assertTrue(keeperRes.savedAsKeeper)

        val item = normalRes.savedItem!!
        assertFalse(item.isDimmed(nowMs))

        // Day 3 (elapsed 2 days): dimmed in active stream
        advanceDays(2)
        var state = repo.loadAndSync()
        assertEquals(1, state.activeParkingLot.size)
        assertTrue(state.activeParkingLot.first().isDimmed(nowMs))
        assertEquals(3, state.activeParkingLot.first().displayDay(nowMs))

        // Day 6 (elapsed 5 days): moves to Cold Buffer
        advanceDays(3)
        state = repo.loadAndSync()
        assertTrue(state.activeParkingLot.isEmpty())
        assertEquals(1, archive.countByStage(LifecycleStage.coldBuffer))
        assertTrue(repo.searchKeepers("Temporary").isEmpty())
        assertEquals(1, repo.searchColdBuffer("Temporary").size)

        // Day 31 (elapsed 30 days): Cold Buffer purges, Keepers survive
        advanceDays(25)
        state = repo.loadAndSync()
        assertEquals(0, archive.countByStage(LifecycleStage.coldBuffer))
        assertEquals(1, archive.countByStage(LifecycleStage.keeper))
        assertTrue(repo.searchKeepers("").isEmpty()) // Search-only empty query
        assertEquals(1, repo.searchKeepers("fact").size)
    }

    @Test
    fun restoreFromArchive_resetsFiveDayActiveWindow() {
        val res = repo.addCapture("Old thought")
        val itemId = res.savedItem!!.id
        advanceDays(5)
        repo.loadAndSync()
        assertEquals(1, archive.countByStage(LifecycleStage.coldBuffer))

        val restoredState = repo.restoreFromArchive(itemId)
        assertEquals(0, archive.countByStage(LifecycleStage.coldBuffer))
        assertEquals(1, restoredState.activeParkingLot.size)
        assertEquals(1, restoredState.activeParkingLot.first().displayDay(nowMs))
        assertFalse(restoredState.activeParkingLot.first().isDimmed(nowMs))
    }

    @Test
    fun parkingLot_capsVisibleAt4_whileKeepingOverflow() {
        for (i in 1..6) {
            nowMs += 1000L
            repo.addCapture("Thought $i")
        }
        val state = repo.loadAndSync()
        assertEquals(6, state.activeParkingLot.size)
        assertEquals(4, state.visibleParkingLot.size)
        assertEquals(2, state.parkingOverflowCount)
        assertEquals("Thought 6", state.visibleParkingLot.first().text)
    }

    @Test
    fun studyMode_capsSynthesisAt5Lines_andRecallAt2Prompts() {
        repo.updateSynthesis("File Locking", listOf("1", "2", "3", "4", "5", "6"))
        repo.upsertRecallPrompt(question = "Q1", answer = "A1")
        repo.upsertRecallPrompt(question = "Q2", answer = "A2")
        val state = repo.upsertRecallPrompt(question = "Q3", answer = "A3")

        assertEquals(5, state.study.synthesis.lines.size)
        assertEquals(2, state.study.recallPrompts.size)
    }

    @Test
    fun legacyMigration_importsDbAndPendingOps_andSplitsIntoHotAndArchive() {
        val legacyDir = Files.createTempDirectory("ram_notes_legacy_").toFile()
        try {
            val dbJson = JSONObject()
                .put("version", 1)
                .put("mode", "study")
                .put("themePreference", "dark")
                .put("hasDismissedOemHint", true)
                .put(
                    "nowCard",
                    NowCard(
                        title = "Legacy Focus",
                        steps = listOf(NowStep("s1", "First step", false)),
                        updatedAtMs = nowMs
                    ).toJson()
                )
                .put(
                    "items",
                    JSONArray()
                        .put(
                            CaptureItem(
                                id = "p1",
                                kind = CaptureKind.parkingLot,
                                text = "Active item",
                                createdAtMs = nowMs,
                                updatedAtMs = nowMs,
                                stage = LifecycleStage.active
                            ).toJson()
                        )
                        .put(
                            CaptureItem(
                                id = "k1",
                                kind = CaptureKind.parkingLot,
                                text = "Legacy keeper",
                                createdAtMs = nowMs,
                                updatedAtMs = nowMs,
                                stage = LifecycleStage.keeper,
                                archivedAtMs = nowMs
                            ).toJson()
                        )
                )
                .put("processedOpIds", JSONArray().put("op_already_done"))

            File(legacyDir, "ram_notes_db.json").writeText(dbJson.toString())

            val pendingOps = listOf(
                JSONObject().put("id", "op_already_done").put("op", "capture").put("itemId", "dup").put("text", "Should skip").put("ts", nowMs).toString(),
                JSONObject().put("id", "op_new_toggle").put("op", "toggle").put("index", 0).put("done", true).put("ts", nowMs + 10).toString(),
                JSONObject().put("id", "op_new_cap").put("op", "capture").put("itemId", "cap_overlay").put("text", "!Overlay keeper").put("ts", nowMs + 20).toString()
            ).joinToString("\n")
            File(legacyDir, "widget_pending_ops.jsonl").writeText(pendingOps)

            val migStore = HotStateStore(legacyDir) { nowMs }
            val migArchive = InMemoryArchiveStore()
            val migRepo = RamNotesRepository(migStore, migArchive, nowProvider = { nowMs })

            val state = migRepo.loadAndSync()
            assertEquals(AppMode.study, state.mode)
            assertEquals(AppThemePreference.dark, state.themePreference)
            assertTrue(state.hasDismissedOemHint)
            assertTrue(state.nowCard.steps.first().done)
            assertEquals(1, state.activeParkingLot.size)
            assertEquals("Active item", state.activeParkingLot.first().text)
            assertEquals(2, migArchive.countByStage(LifecycleStage.keeper))
            assertNotNull(migArchive.findById("cap_overlay"))
            assertTrue(File(legacyDir, "hot_state.json").exists())
            assertTrue(File(legacyDir, "ram_notes_db.json.migrated").exists())
        } finally {
            legacyDir.deleteRecursively()
        }
    }
}
