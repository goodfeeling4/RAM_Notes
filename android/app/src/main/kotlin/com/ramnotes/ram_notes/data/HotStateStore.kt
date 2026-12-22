package com.ramnotes.ram_notes.data

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Thread- and process-safe atomic store for `hot_state.json`.
 */
class HotStateStore(
    private val filesDir: File,
    private val dbHelper: RamNotesDbHelper? = null,
    private val nowProvider: () -> Long = { System.currentTimeMillis() }
) {
    private val listeners = CopyOnWriteArraySet<(HotState) -> Unit>()

    @Volatile
    private var cachedState: HotState? = null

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

    private fun readHotLocked(): HotState {
        if (dbHelper != null) {
            val legacy = File(filesDir, HOT_STATE_FILE)
            if (legacy.exists() && !dbHelper.hasAnyBuckets()) {
                try {
                    val raw = legacy.readText(StandardCharsets.UTF_8)
                    if (raw.isNotBlank()) {
                        val parsed = HotState.fromJson(JSONObject(raw))
                        dbHelper.writeState(parsed)
                        legacy.renameTo(File(filesDir, "${HOT_STATE_FILE}.migrated"))
                    }
                } catch (_: Exception) {
                }
            }
            return try {
                dbHelper.readState()
            } catch (_: Exception) {
                HotState.initial()
            }
        }
        val file = File(filesDir, HOT_STATE_FILE)
        if (!file.exists()) {
            return HotState.initial()
        }
        return try {
            val raw = file.readText(StandardCharsets.UTF_8)
            if (raw.isBlank()) HotState.initial() else HotState.fromJson(JSONObject(raw))
        } catch (_: Exception) {
            HotState.initial()
        }
    }

    private fun writeHotLocked(
        state: HotState,
        syncMdToDisk: Boolean = true,
        fastDbWrite: ((RamNotesDbHelper, HotState) -> Boolean)? = null
    ) {
        if (dbHelper != null) {
            val usedFast = fastDbWrite?.invoke(dbHelper, state) == true
            if (!usedFast) {
                dbHelper.writeState(state)
            }
            if (syncMdToDisk) {
                MarkdownFileStore.syncToDisk(filesDir, state)
            }
            return
        }
        val file = File(filesDir, HOT_STATE_FILE)
        writeAtomic(file, state.toJson().toString())
        if (syncMdToDisk) {
            MarkdownFileStore.syncToDisk(filesDir, state)
        }
    }

    fun read(): HotState {
        cachedState?.let { return it }
        return withFileLock {
            cachedState ?: readHotLocked().also { cachedState = it }
        }
    }

    fun update(
        syncMdToDisk: Boolean = true,
        fastDbWrite: ((RamNotesDbHelper, HotState) -> Boolean)? = null,
        transform: (HotState, Long) -> HotState
    ): HotState = updateWithChangeStatus(
        syncMdToDisk = syncMdToDisk,
        fastDbWrite = fastDbWrite,
        transform = transform
    ).first

    fun updateWithChangeStatus(
        syncMdToDisk: Boolean = true,
        fastDbWrite: ((RamNotesDbHelper, HotState) -> Boolean)? = null,
        transform: (HotState, Long) -> HotState
    ): Pair<HotState, Boolean> {
        var changed = false
        val updated = withFileLock {
            val nowMs = nowProvider()
            val base = cachedState ?: readHotLocked()
            val next = transform(base, nowMs)
            if (next == base) {
                cachedState = base
                base
            } else {
                writeHotLocked(next, syncMdToDisk = syncMdToDisk, fastDbWrite = fastDbWrite)
                cachedState = next
                changed = true
                next
            }
        }
        if (changed) {
            notifyListeners(updated)
        }
        return updated to changed
    }

    companion object {
        private const val HOT_STATE_FILE = "hot_state.json"
        private const val LOCK_FILE = "hot_state.lock"
        private val inProcessLock = Any()
    }
}
