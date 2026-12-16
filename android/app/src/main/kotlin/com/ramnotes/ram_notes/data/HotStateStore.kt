package com.ramnotes.ram_notes.data

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Thread- and process-safe atomic store for `hot_state.json` (<4 KB).
 * Also handles one-time legacy migration from `ram_notes_db.json` + `widget_pending_ops.jsonl`
 * and Day-6 / Day-31 lifecycle sweeps into `ArchiveStore`.
 */
class HotStateStore(
    private val filesDir: File,
    private val nowProvider: () -> Long = { System.currentTimeMillis() }
) {
    private val listeners = CopyOnWriteArraySet<(HotState) -> Unit>()

    fun addListener(listener: (HotState) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (HotState) -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners(state: HotState) {
        for (listener in listeners) {
            listener(state)
        }
    }

    private inline fun <T> withFileLock(block: () -> T): T {
        synchronized(inProcessLock) {
            if (!filesDir.exists()) filesDir.mkdirs()
            val lockTarget = File(filesDir, LOCK_FILE)
            RandomAccessFile(lockTarget, "rw").use { raf ->
                raf.channel.lock().use {
                    return block()
                }
            }
        }
    }

    private fun writeAtomic(target: File, content: String) {
        val parent = target.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmp = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(content.toByteArray(StandardCharsets.UTF_8))
            fos.flush()
            fos.fd.sync()
        }
        if (!tmp.renameTo(target)) {
            target.writeText(content, StandardCharsets.UTF_8)
            tmp.delete()
        }
    }

    private fun readHotLocked(nowMs: Long): HotState {
        val file = File(filesDir, HOT_STATE_FILE)
        if (!file.exists()) {
            return HotState.initial(nowMs)
        }
        return try {
            val raw = file.readText(StandardCharsets.UTF_8)
            if (raw.isBlank()) HotState.initial(nowMs) else HotState.fromJson(JSONObject(raw), nowMs)
        } catch (_: Exception) {
            HotState.initial(nowMs)
        }
    }

    private fun writeHotLocked(state: HotState) {
        val file = File(filesDir, HOT_STATE_FILE)
        writeAtomic(file, state.toJson().toString())
    }

    fun read(archive: ArchiveStore? = null): HotState {
        return withFileLock {
            val nowMs = nowProvider()
            val hotFile = File(filesDir, HOT_STATE_FILE)
            if (!hotFile.exists() && archive != null && hasLegacyFiles()) {
                val migrated = migrateLegacyLocked(archive, nowMs)
                writeHotLocked(migrated)
                return@withFileLock migrated
            }
            val current = readHotLocked(nowMs)
            if (archive != null && needsSweep(current, nowMs)) {
                val swept = sweepLocked(current, archive, nowMs)
                if (swept != current) {
                    writeHotLocked(swept)
                }
                return@withFileLock swept
            }
            current
        }
    }

    fun update(
        archive: ArchiveStore? = null,
        forceSweep: Boolean = false,
        transform: (HotState, Long) -> HotState
    ): HotState {
        val updated = withFileLock {
            val nowMs = nowProvider()
            val hotFile = File(filesDir, HOT_STATE_FILE)
            var base = if (!hotFile.exists() && archive != null && hasLegacyFiles()) {
                migrateLegacyLocked(archive, nowMs)
            } else {
                readHotLocked(nowMs)
            }
            if (archive != null && (forceSweep || needsSweep(base, nowMs))) {
                base = sweepLocked(base, archive, nowMs)
            }
            val next = transform(base, nowMs)
            writeHotLocked(next)
            next
        }
        notifyListeners(updated)
        return updated
    }

    private fun needsSweep(state: HotState, nowMs: Long): Boolean {
        val todayEpoch = nowMs / CaptureItem.DAY_MS
        if (state.lastSweepDayEpoch != todayEpoch) return true
        return state.activeItems.any { it.shouldMoveToColdBuffer(nowMs) || it.shouldAutoPurge(nowMs) }
    }

    private fun sweepLocked(state: HotState, archive: ArchiveStore, nowMs: Long): HotState {
        val remainingActive = mutableListOf<CaptureItem>()
        val toColdBuffer = mutableListOf<CaptureItem>()

        for (item in state.activeItems) {
            when {
                item.shouldAutoPurge(nowMs) -> {
                    // Skip: Day 31+ non-keeper purged permanently.
                }
                item.shouldMoveToColdBuffer(nowMs) -> {
                    toColdBuffer.add(
                        item.copy(
                            stage = LifecycleStage.coldBuffer,
                            updatedAtMs = nowMs,
                            archivedAtMs = nowMs
                        )
                    )
                }
                else -> remainingActive.add(item)
            }
        }

        if (toColdBuffer.isNotEmpty()) {
            archive.insertBatch(toColdBuffer)
        }
        val todayEpoch = nowMs / CaptureItem.DAY_MS
        if (state.lastSweepDayEpoch != todayEpoch) {
            archive.purgeExpired(nowMs)
        }

        return state.copy(
            lastSweepDayEpoch = todayEpoch,
            activeItems = remainingActive
        )
    }

    private fun hasLegacyFiles(): Boolean {
        return File(filesDir, LEGACY_DB_FILE).exists() ||
            File(filesDir, LEGACY_PENDING_OPS_FILE).exists()
    }

    private fun migrateLegacyLocked(archive: ArchiveStore, nowMs: Long): HotState {
        val dbFile = File(filesDir, LEGACY_DB_FILE)
        var mode = AppMode.focus
        var theme = AppThemePreference.system
        var hasDismissedOem = false
        var nowCard = NowCard.empty(nowMs)
        var study = StudyState.initial(nowMs)
        val allItems = mutableListOf<CaptureItem>()
        val processedIds = mutableSetOf<String>()

        if (dbFile.exists()) {
            try {
                val json = JSONObject(dbFile.readText(StandardCharsets.UTF_8))
                mode = AppMode.fromWire(json.optString("mode", "focus"))
                theme = AppThemePreference.fromWire(json.optString("themePreference", "system"))
                hasDismissedOem = json.optBoolean("hasDismissedOemHint", false)
                json.optJSONObject("nowCard")?.let { nowCard = NowCard.fromJson(it) }
                json.optJSONObject("study")?.let { study = StudyState.fromJson(it, nowMs) }
                val rawItems = json.optJSONArray("items")
                if (rawItems != null) {
                    for (i in 0 until rawItems.length()) {
                        val obj = rawItems.optJSONObject(i) ?: continue
                        allItems.add(CaptureItem.fromJson(obj))
                    }
                }
                val rawOps = json.optJSONArray("processedOpIds")
                if (rawOps != null) {
                    for (i in 0 until rawOps.length()) {
                        val id = rawOps.optString(i, "")
                        if (id.isNotEmpty()) processedIds.add(id)
                    }
                }
            } catch (_: Exception) {
                // Fall back to empty defaults if legacy file was corrupt.
            }
        }

        val pendingFile = File(filesDir, LEGACY_PENDING_OPS_FILE)
        if (pendingFile.exists()) {
            val lines = try {
                pendingFile.readLines(StandardCharsets.UTF_8)
            } catch (_: Exception) {
                emptyList()
            }
            for (line in lines) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                try {
                    val op = JSONObject(trimmed)
                    val opId = op.optString("id", "")
                    if (opId.isNotEmpty() && processedIds.contains(opId)) continue
                    if (opId.isNotEmpty()) processedIds.add(opId)

                    val ts = op.optLong("ts", nowMs)
                    when (op.optString("op", "")) {
                        "toggle" -> {
                            val idx = op.optInt("index", -1)
                            if (idx in nowCard.steps.indices) {
                                val done = op.optBoolean("done", !nowCard.steps[idx].done)
                                val nextSteps = nowCard.steps.toMutableList()
                                nextSteps[idx] = nextSteps[idx].copy(done = done)
                                nowCard = nowCard.copy(steps = nextSteps, updatedAtMs = ts)
                            }
                        }
                        "capture" -> {
                            val itemId = op.optString("itemId", "cap_${ts}_${allItems.size}")
                            val parsed = parseCaptureInput(op.optString("text", ""))
                            if (parsed.text.isNotEmpty() && allItems.none { it.id == itemId }) {
                                allItems.add(
                                    0,
                                    CaptureItem(
                                        id = itemId,
                                        kind = CaptureKind.parkingLot,
                                        text = parsed.text,
                                        createdAtMs = ts,
                                        updatedAtMs = ts,
                                        stage = if (parsed.isKeeper) LifecycleStage.keeper else LifecycleStage.active,
                                        archivedAtMs = if (parsed.isKeeper) ts else null
                                    )
                                )
                            }
                        }
                        "keep", "dismiss" -> {
                            val itemId = op.optString("itemId", "")
                            val targetStage = if (op.optString("op") == "keep") {
                                LifecycleStage.keeper
                            } else {
                                LifecycleStage.coldBuffer
                            }
                            val idx = allItems.indexOfFirst { it.id == itemId }
                            if (idx >= 0) {
                                allItems[idx] = allItems[idx].copy(
                                    stage = targetStage,
                                    updatedAtMs = ts,
                                    archivedAtMs = ts
                                )
                            }
                        }
                    }
                } catch (_: Exception) {
                    // Ignore malformed op line.
                }
            }
        }

        val activeItems = mutableListOf<CaptureItem>()
        val archiveItems = mutableListOf<CaptureItem>()
        for (item in allItems) {
            if (item.stage == LifecycleStage.active) {
                activeItems.add(item)
            } else {
                archiveItems.add(item)
            }
        }
        if (archiveItems.isNotEmpty()) {
            archive.insertBatch(archiveItems)
        }

        val initialHot = HotState(
            version = HotState.CURRENT_VERSION,
            mode = mode,
            themePreference = theme,
            hasDismissedOemHint = hasDismissedOem,
            lastSweepDayEpoch = 0L, // Force initial sweep below
            nowCard = nowCard,
            activeItems = activeItems,
            study = study
        )
        val swept = sweepLocked(initialHot, archive, nowMs)

        markMigrated(dbFile)
        markMigrated(pendingFile)
        markMigrated(File(filesDir, LEGACY_SNAPSHOT_FILE))

        return swept
    }

    private fun markMigrated(file: File) {
        if (!file.exists()) return
        val dest = File(file.parentFile, "${file.name}.migrated")
        if (!file.renameTo(dest)) {
            file.delete()
        }
    }

    companion object {
        private const val HOT_STATE_FILE = "hot_state.json"
        private const val LOCK_FILE = "hot_state.lock"
        private const val LEGACY_DB_FILE = "ram_notes_db.json"
        private const val LEGACY_SNAPSHOT_FILE = "widget_snapshot.json"
        private const val LEGACY_PENDING_OPS_FILE = "widget_pending_ops.jsonl"

        private val inProcessLock = Any()
    }
}
