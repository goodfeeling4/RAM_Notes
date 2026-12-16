package com.ramnotes.ram_notes.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

interface ArchiveStore {
    fun insertOrUpdate(item: CaptureItem)
    fun insertBatch(items: List<CaptureItem>)
    fun findById(id: String): CaptureItem?
    fun searchKeepers(query: String, limit: Int = 50): List<CaptureItem>
    fun searchColdBuffer(query: String, limit: Int = 50): List<CaptureItem>
    fun countByStage(stage: LifecycleStage): Int
    fun deleteById(id: String)
    fun purgeExpired(nowMs: Long): Int
}

class ArchiveDatabaseHelper(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION),
    ArchiveStore {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_ITEMS (
                id TEXT PRIMARY KEY,
                kind TEXT NOT NULL,
                title TEXT NOT NULL DEFAULT '',
                text TEXT NOT NULL,
                stage TEXT NOT NULL,
                created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                archived_at_ms INTEGER
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX idx_items_stage_updated ON $TABLE_ITEMS(stage, updated_at_ms DESC)"
        )
        db.execSQL(
            "CREATE INDEX idx_items_created ON $TABLE_ITEMS(created_at_ms)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Initial version 1.
    }

    override fun insertOrUpdate(item: CaptureItem) {
        writableDatabase.insertWithOnConflict(
            TABLE_ITEMS,
            null,
            item.toContentValues(),
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    override fun insertBatch(items: List<CaptureItem>) {
        if (items.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (item in items) {
                db.insertWithOnConflict(
                    TABLE_ITEMS,
                    null,
                    item.toContentValues(),
                    SQLiteDatabase.CONFLICT_REPLACE
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun findById(id: String): CaptureItem? {
        val cursor = readableDatabase.rawQuery(
            "SELECT id, kind, title, text, stage, created_at_ms, updated_at_ms, archived_at_ms " +
                "FROM $TABLE_ITEMS WHERE id = ? LIMIT 1",
            arrayOf(id)
        )
        cursor.use { c ->
            return if (c.moveToFirst()) readItem(c) else null
        }
    }

    override fun searchKeepers(query: String, limit: Int): List<CaptureItem> {
        val normalized = query.trim().lowercase()
        if (normalized.isEmpty()) return emptyList()
        val likeArg = "%$normalized%"
        val cursor = readableDatabase.rawQuery(
            "SELECT id, kind, title, text, stage, created_at_ms, updated_at_ms, archived_at_ms " +
                "FROM $TABLE_ITEMS " +
                "WHERE stage = ? AND (LOWER(title) LIKE ? OR LOWER(text) LIKE ?) " +
                "ORDER BY updated_at_ms DESC LIMIT ?",
            arrayOf(LifecycleStage.keeper.name, likeArg, likeArg, limit.toString())
        )
        return readAll(cursor)
    }

    override fun searchColdBuffer(query: String, limit: Int): List<CaptureItem> {
        val normalized = query.trim().lowercase()
        val cursor = if (normalized.isEmpty()) {
            readableDatabase.rawQuery(
                "SELECT id, kind, title, text, stage, created_at_ms, updated_at_ms, archived_at_ms " +
                    "FROM $TABLE_ITEMS " +
                    "WHERE stage = ? " +
                    "ORDER BY updated_at_ms DESC LIMIT ?",
                arrayOf(LifecycleStage.coldBuffer.name, limit.toString())
            )
        } else {
            val likeArg = "%$normalized%"
            readableDatabase.rawQuery(
                "SELECT id, kind, title, text, stage, created_at_ms, updated_at_ms, archived_at_ms " +
                    "FROM $TABLE_ITEMS " +
                    "WHERE stage = ? AND (LOWER(title) LIKE ? OR LOWER(text) LIKE ?) " +
                    "ORDER BY updated_at_ms DESC LIMIT ?",
                arrayOf(LifecycleStage.coldBuffer.name, likeArg, likeArg, limit.toString())
            )
        }
        return readAll(cursor)
    }

    override fun countByStage(stage: LifecycleStage): Int {
        val cursor = readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM $TABLE_ITEMS WHERE stage = ?",
            arrayOf(stage.name)
        )
        cursor.use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    override fun deleteById(id: String) {
        writableDatabase.delete(TABLE_ITEMS, "id = ?", arrayOf(id))
    }

    override fun purgeExpired(nowMs: Long): Int {
        val cutoffMs = nowMs - CaptureItem.AUTO_PURGE_ELAPSED_DAYS * CaptureItem.DAY_MS
        return writableDatabase.delete(
            TABLE_ITEMS,
            "stage = ? AND created_at_ms <= ?",
            arrayOf(LifecycleStage.coldBuffer.name, cutoffMs.toString())
        )
    }

    private fun readAll(cursor: android.database.Cursor): List<CaptureItem> {
        val list = mutableListOf<CaptureItem>()
        cursor.use { c ->
            while (c.moveToNext()) {
                list.add(readItem(c))
            }
        }
        return list
    }

    private fun readItem(c: android.database.Cursor): CaptureItem {
        val archivedIdx = c.getColumnIndexOrThrow("archived_at_ms")
        val archivedAtMs = if (c.isNull(archivedIdx)) null else c.getLong(archivedIdx)
        return CaptureItem(
            id = c.getString(c.getColumnIndexOrThrow("id")),
            kind = CaptureKind.fromWire(c.getString(c.getColumnIndexOrThrow("kind"))),
            title = c.getString(c.getColumnIndexOrThrow("title")),
            text = c.getString(c.getColumnIndexOrThrow("text")),
            stage = LifecycleStage.fromWire(c.getString(c.getColumnIndexOrThrow("stage"))),
            createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at_ms")),
            updatedAtMs = c.getLong(c.getColumnIndexOrThrow("updated_at_ms")),
            archivedAtMs = archivedAtMs
        )
    }

    private fun CaptureItem.toContentValues(): ContentValues = ContentValues().apply {
        put("id", id)
        put("kind", kind.name)
        put("title", title)
        put("text", text)
        put("stage", stage.name)
        put("created_at_ms", createdAtMs)
        put("updated_at_ms", updatedAtMs)
        if (archivedAtMs != null) {
            put("archived_at_ms", archivedAtMs)
        } else {
            putNull("archived_at_ms")
        }
    }

    companion object {
        private const val DB_NAME = "archive.db"
        private const val DB_VERSION = 1
        private const val TABLE_ITEMS = "items"

        @Volatile
        private var instance: ArchiveDatabaseHelper? = null

        fun getInstance(context: Context): ArchiveDatabaseHelper {
            return instance ?: synchronized(this) {
                instance ?: ArchiveDatabaseHelper(context.applicationContext).also { instance = it }
            }
        }
    }
}
