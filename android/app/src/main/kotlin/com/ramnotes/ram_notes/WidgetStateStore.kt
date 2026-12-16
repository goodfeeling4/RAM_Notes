package com.ramnotes.ram_notes

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

/**
 * Atomic file store shared with Flutter (`context.filesDir` == `getApplicationSupportDirectory()`).
 * Uses an in-process lock plus a FileLock and tmp->flush->rename writes so widget taps never
 * corrupt `widget_snapshot.json` or `widget_pending_ops.jsonl`.
 */
object WidgetStateStore {
    private const val SNAPSHOT_FILE = "widget_snapshot.json"
    private const val PENDING_OPS_FILE = "widget_pending_ops.jsonl"
    private const val LOCK_FILE = "widget_sync.lock"
    private const val MAX_PARKING_ITEMS = 4

    private val inProcessLock = Any()
    private val seq = AtomicInteger(0)

    private fun nextOpId(prefix: String, nowMs: Long): String {
        val next = seq.incrementAndGet()
        return "${prefix}_${nowMs}_$next"
    }

    private inline fun <T> withFileLock(context: Context, block: () -> T): T {
        synchronized(inProcessLock) {
            val dir = context.filesDir
            if (!dir.exists()) dir.mkdirs()
            val lockTarget = File(dir, LOCK_FILE)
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

    private fun readSnapshotLocked(context: Context): JSONObject {
        val file = File(context.filesDir, SNAPSHOT_FILE)
        if (!file.exists()) {
            return JSONObject()
                .put("version", 1)
                .put("updatedAtMs", System.currentTimeMillis())
                .put("now", JSONObject.NULL)
                .put("parkingLot", JSONArray())
                .put("totalActiveCount", 0)
        }
        return try {
            val raw = file.readText(StandardCharsets.UTF_8)
            if (raw.isBlank()) JSONObject() else JSONObject(raw)
        } catch (_: Exception) {
            JSONObject()
        }
    }

    private fun appendPendingOpLocked(context: Context, op: JSONObject) {
        val file = File(context.filesDir, PENDING_OPS_FILE)
        val existing = if (file.exists()) {
            try {
                file.readText(StandardCharsets.UTF_8)
            } catch (_: Exception) {
                ""
            }
        } else {
            ""
        }
        val prefix = if (existing.isEmpty() || existing.endsWith("\n")) existing else "$existing\n"
        writeAtomic(file, "$prefix${op}\n")
    }

    fun readSnapshot(context: Context): JSONObject {
        return withFileLock(context) { readSnapshotLocked(context) }
    }

    fun writeSnapshotFromFlutter(context: Context, snapshotJson: String) {
        withFileLock(context) {
            val file = File(context.filesDir, SNAPSHOT_FILE)
            writeAtomic(file, snapshotJson)
        }
    }

    fun readPendingOps(context: Context): List<String> {
        return withFileLock(context) {
            val file = File(context.filesDir, PENDING_OPS_FILE)
            if (!file.exists()) return@withFileLock emptyList()
            try {
                file.readLines(StandardCharsets.UTF_8)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    fun commitPendingOps(context: Context, committedIds: Set<String>) {
        if (committedIds.isEmpty()) return
        withFileLock(context) {
            val file = File(context.filesDir, PENDING_OPS_FILE)
            if (!file.exists()) return@withFileLock
            val remaining = mutableListOf<String>()
            val lines = try {
                file.readLines(StandardCharsets.UTF_8)
            } catch (_: Exception) {
                emptyList()
            }
            for (line in lines) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                try {
                    val obj = JSONObject(trimmed)
                    val id = obj.optString("id", "")
                    if (id.isNotEmpty() && committedIds.contains(id)) {
                        continue
                    }
                    remaining.add(trimmed)
                } catch (_: Exception) {
                    // Drop malformed line so queue drain never gets stuck.
                }
            }
            val nextContent = if (remaining.isEmpty()) "" else remaining.joinToString("\n") + "\n"
            writeAtomic(file, nextContent)
        }
    }

    fun toggleNowStepAndEnqueue(context: Context, index: Int) {
        withFileLock(context) {
            val snapshot = readSnapshotLocked(context)
            val nowObj = snapshot.optJSONObject("now") ?: return@withFileLock
            val steps = nowObj.optJSONArray("steps") ?: return@withFileLock
            if (index < 0 || index >= steps.length()) return@withFileLock

            val step = steps.optJSONObject(index) ?: return@withFileLock
            val nextDone = !step.optBoolean("done", false)
            val stepId = step.optString("id", "")
            step.put("done", nextDone)

            val nowMs = System.currentTimeMillis()
            snapshot.put("updatedAtMs", nowMs)
            writeAtomic(File(context.filesDir, SNAPSHOT_FILE), snapshot.toString())

            val op = JSONObject()
                .put("id", nextOpId("op", nowMs))
                .put("op", "toggle")
                .put("slot", "now")
                .put("index", index)
                .put("stepId", stepId)
                .put("done", nextDone)
                .put("ts", nowMs)
            appendPendingOpLocked(context, op)
        }
    }

    fun keepOrDismissParkingAndEnqueue(context: Context, itemId: String, action: String) {
        if (itemId.isEmpty()) return
        withFileLock(context) {
            val snapshot = readSnapshotLocked(context)
            val existing = snapshot.optJSONArray("parkingLot") ?: JSONArray()
            val updated = JSONArray()
            var removed = false
            for (i in 0 until existing.length()) {
                val item = existing.optJSONObject(i) ?: continue
                if (item.optString("id", "") == itemId) {
                    removed = true
                    continue
                }
                updated.put(item)
            }
            val nowMs = System.currentTimeMillis()
            if (removed) {
                snapshot.put("parkingLot", updated)
                val count = snapshot.optInt("totalActiveCount", 0)
                snapshot.put("totalActiveCount", maxOf(0, count - 1))
                snapshot.put("updatedAtMs", nowMs)
                writeAtomic(File(context.filesDir, SNAPSHOT_FILE), snapshot.toString())
            }

            val op = JSONObject()
                .put("id", nextOpId("op", nowMs))
                .put("op", action)
                .put("slot", "parking")
                .put("itemId", itemId)
                .put("ts", nowMs)
            appendPendingOpLocked(context, op)
        }
    }

    /**
     * Parses `!` / `keep:` inline keeper prefixes and appends a capture op.
     * Non-keeper captures immediately appear in `widget_snapshot.json` in <50ms.
     */
    fun addQuickCaptureAndEnqueue(context: Context, rawText: String): Boolean {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return false

        val isKeeper = trimmed.startsWith("!") ||
            trimmed.lowercase().startsWith("keep:")
        val cleanPreview = when {
            trimmed.startsWith("!") -> trimmed.substring(1).trim()
            trimmed.lowercase().startsWith("keep:") ->
                trimmed.replaceFirst(Regex("^keep\\s*:\\s*", RegexOption.IGNORE_CASE), "").trim()
            else -> trimmed
        }
        if (cleanPreview.isEmpty()) return false

        withFileLock(context) {
            val nowMs = System.currentTimeMillis()
            val itemId = nextOpId("cap", nowMs)

            if (!isKeeper) {
                val snapshot = readSnapshotLocked(context)
                val existing = snapshot.optJSONArray("parkingLot") ?: JSONArray()
                val nextArray = JSONArray()
                nextArray.put(
                    JSONObject()
                        .put("id", itemId)
                        .put("text", cleanPreview)
                        .put("createdAtMs", nowMs)
                        .put("dimmed", false)
                        .put("ageLabel", "Today")
                )
                for (i in 0 until existing.length()) {
                    if (nextArray.length() >= MAX_PARKING_ITEMS) break
                    nextArray.put(existing.get(i))
                }
                snapshot.put("parkingLot", nextArray)
                val count = snapshot.optInt("totalActiveCount", 0)
                snapshot.put("totalActiveCount", minOf(5, count + 1))
                snapshot.put("updatedAtMs", nowMs)
                writeAtomic(File(context.filesDir, SNAPSHOT_FILE), snapshot.toString())
            }

            val op = JSONObject()
                .put("id", nextOpId("op", nowMs))
                .put("op", "capture")
                .put("itemId", itemId)
                .put("text", trimmed)
                .put("ts", nowMs)
            appendPendingOpLocked(context, op)
        }
        return isKeeper
    }
}
