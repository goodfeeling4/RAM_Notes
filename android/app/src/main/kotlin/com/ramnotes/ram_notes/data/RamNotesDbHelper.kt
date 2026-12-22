package com.ramnotes.ram_notes.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject

/**
 * WAL-mode SQLite store (`ram_notes.db`) matching the Linux Rust SQLite schema.
 */
class RamNotesDbHelper(context: Context) :
    SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.rawQuery("PRAGMA busy_timeout=5000", null).use { }
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS buckets (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                created_at_ms INTEGER NOT NULL DEFAULT 0,
                updated_at_ms INTEGER NOT NULL DEFAULT 0,
                name_updated_at_ms INTEGER NOT NULL DEFAULT 0,
                sort_order INTEGER NOT NULL DEFAULT 0,
                order_updated_at_ms INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS tasks (
                id TEXT PRIMARY KEY,
                bucket_id TEXT NOT NULL,
                title TEXT NOT NULL,
                description TEXT NOT NULL DEFAULT '',
                take_time_minutes INTEGER NOT NULL DEFAULT 25,
                manual_take_time INTEGER NOT NULL DEFAULT 0,
                deadline_at_ms INTEGER NOT NULL,
                created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                title_updated_at_ms INTEGER NOT NULL DEFAULT 0,
                description_updated_at_ms INTEGER NOT NULL DEFAULT 0,
                take_time_updated_at_ms INTEGER NOT NULL DEFAULT 0,
                deadline_updated_at_ms INTEGER NOT NULL DEFAULT 0,
                bucket_updated_at_ms INTEGER NOT NULL DEFAULT 0,
                is_important INTEGER NOT NULL DEFAULT 0,
                important_updated_at_ms INTEGER NOT NULL DEFAULT 0,
                is_pinned INTEGER NOT NULL DEFAULT 0,
                pinned_updated_at_ms INTEGER NOT NULL DEFAULT 0,
                is_sub_notes_visible INTEGER NOT NULL DEFAULT 0,
                sub_notes_visible_updated_at_ms INTEGER NOT NULL DEFAULT 0,
                md_file_name TEXT NOT NULL DEFAULT '',
                md_content TEXT NOT NULL DEFAULT '',
                md_updated_at_ms INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS subtasks (
                id TEXT PRIMARY KEY,
                task_id TEXT NOT NULL,
                title TEXT NOT NULL,
                take_time_minutes INTEGER NOT NULL DEFAULT 10,
                done INTEGER NOT NULL DEFAULT 0,
                created_at_ms INTEGER NOT NULL DEFAULT 0,
                updated_at_ms INTEGER NOT NULL DEFAULT 0,
                title_updated_at_ms INTEGER NOT NULL DEFAULT 0,
                take_time_updated_at_ms INTEGER NOT NULL DEFAULT 0,
                done_updated_at_ms INTEGER NOT NULL DEFAULT 0,
                md_file_name TEXT NOT NULL DEFAULT '',
                md_content TEXT NOT NULL DEFAULT '',
                md_updated_at_ms INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS deleted_subtasks (
                task_id TEXT NOT NULL,
                subtask_id TEXT NOT NULL,
                deleted_at_ms INTEGER NOT NULL,
                PRIMARY KEY (task_id, subtask_id)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS deleted_history (
                task_id TEXT NOT NULL,
                bucket_id TEXT NOT NULL,
                bucket_name TEXT NOT NULL,
                task_json TEXT NOT NULL,
                deleted_at_ms INTEGER NOT NULL,
                PRIMARY KEY (task_id, deleted_at_ms)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS deleted_buckets (
                id TEXT PRIMARY KEY,
                deleted_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS purged_tasks (
                task_id TEXT PRIMARY KEY,
                purged_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS unlinked_md_history (
                id TEXT PRIMARY KEY,
                file_name TEXT NOT NULL,
                content TEXT NOT NULL DEFAULT '',
                bucket_id TEXT NOT NULL DEFAULT '',
                bucket_name TEXT NOT NULL DEFAULT '',
                task_id TEXT NOT NULL DEFAULT '',
                task_title TEXT NOT NULL DEFAULT '',
                subtask_id TEXT NOT NULL DEFAULT '',
                subtask_title TEXT NOT NULL DEFAULT '',
                is_pinned INTEGER NOT NULL DEFAULT 0,
                pinned_updated_at_ms INTEGER NOT NULL DEFAULT 0,
                unlinked_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS purged_unlinked_md (
                id TEXT PRIMARY KEY,
                purged_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS trusted_peers (
                device_id TEXT PRIMARY KEY,
                label TEXT NOT NULL,
                public_key_b64 TEXT NOT NULL,
                shared_key_b64 TEXT NOT NULL DEFAULT '',
                paired_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS seen_nonces (
                nonce TEXT PRIMARY KEY,
                expires_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS app_meta (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (!db.isReadOnly) {
            ensureSchemaColumns(db)
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
        ensureSchemaColumns(db)
    }

    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onUpgrade(db, oldVersion, newVersion)
    }

    private fun existingColumns(db: SQLiteDatabase, table: String): Set<String> {
        val cols = mutableSetOf<String>()
        db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            val nameIdx = c.getColumnIndex("name")
            if (nameIdx >= 0) {
                while (c.moveToNext()) {
                    cols.add(c.getString(nameIdx))
                }
            }
        }
        return cols
    }

    private fun ensureSchemaColumns(db: SQLiteDatabase) {
        val requiredByTable = mapOf(
            "buckets" to listOf(
                "updated_at_ms" to "INTEGER NOT NULL DEFAULT 0",
                "name_updated_at_ms" to "INTEGER NOT NULL DEFAULT 0",
                "sort_order" to "INTEGER NOT NULL DEFAULT 0",
                "order_updated_at_ms" to "INTEGER NOT NULL DEFAULT 0"
            ),
            "tasks" to listOf(
                "title_updated_at_ms" to "INTEGER NOT NULL DEFAULT 0",
                "description_updated_at_ms" to "INTEGER NOT NULL DEFAULT 0",
                "take_time_updated_at_ms" to "INTEGER NOT NULL DEFAULT 0",
                "deadline_updated_at_ms" to "INTEGER NOT NULL DEFAULT 0",
                "bucket_updated_at_ms" to "INTEGER NOT NULL DEFAULT 0",
                "is_important" to "INTEGER NOT NULL DEFAULT 0",
                "important_updated_at_ms" to "INTEGER NOT NULL DEFAULT 0",
                "is_pinned" to "INTEGER NOT NULL DEFAULT 0",
                "pinned_updated_at_ms" to "INTEGER NOT NULL DEFAULT 0",
                "sub_notes_visible_updated_at_ms" to "INTEGER NOT NULL DEFAULT 0",
                "md_file_name" to "TEXT NOT NULL DEFAULT ''",
                "md_content" to "TEXT NOT NULL DEFAULT ''",
                "md_updated_at_ms" to "INTEGER NOT NULL DEFAULT 0"
            ),
            "subtasks" to listOf(
                "updated_at_ms" to "INTEGER NOT NULL DEFAULT 0",
                "title_updated_at_ms" to "INTEGER NOT NULL DEFAULT 0",
                "take_time_updated_at_ms" to "INTEGER NOT NULL DEFAULT 0",
                "done_updated_at_ms" to "INTEGER NOT NULL DEFAULT 0",
                "md_file_name" to "TEXT NOT NULL DEFAULT ''",
                "md_content" to "TEXT NOT NULL DEFAULT ''",
                "md_updated_at_ms" to "INTEGER NOT NULL DEFAULT 0"
            ),
            "trusted_peers" to listOf(
                "shared_key_b64" to "TEXT NOT NULL DEFAULT ''"
            )
        )
        for ((table, cols) in requiredByTable) {
            val present = existingColumns(db, table)
            for ((col, def) in cols) {
                if (col !in present) {
                    db.execSQL("ALTER TABLE $table ADD COLUMN $col $def")
                }
            }
        }
    }

    fun hasAnyBuckets(): Boolean {
        val db = readableDatabase
        db.rawQuery("SELECT COUNT(*) FROM buckets", null).use { c ->
            return c.moveToFirst() && c.getLong(0) > 0L
        }
    }

    fun getMeta(key: String): String? {
        val db = readableDatabase
        db.rawQuery("SELECT value FROM app_meta WHERE key = ?", arrayOf(key)).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    fun setMeta(key: String, value: String) {
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("key", key)
            put("value", value)
        }
        db.insertWithOnConflict("app_meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    data class TrustedPeer(
        val deviceId: String,
        val label: String,
        val publicKeyB64: String,
        val sharedKeyB64: String = "",
        val pairedAtMs: Long
    )

    fun listTrustedPeers(): List<TrustedPeer> {
        val db = readableDatabase
        val out = mutableListOf<TrustedPeer>()
        db.rawQuery(
            "SELECT device_id, label, public_key_b64, shared_key_b64, paired_at_ms FROM trusted_peers ORDER BY paired_at_ms DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    TrustedPeer(
                        deviceId = c.getString(0),
                        label = c.getString(1),
                        publicKeyB64 = c.getString(2),
                        sharedKeyB64 = c.getString(3),
                        pairedAtMs = c.getLong(4)
                    )
                )
            }
        }
        return out
    }

    fun getTrustedPeerKeys(deviceId: String): Pair<String, String>? {
        val db = readableDatabase
        db.rawQuery(
            "SELECT public_key_b64, shared_key_b64 FROM trusted_peers WHERE device_id = ?",
            arrayOf(deviceId)
        ).use { c ->
            return if (c.moveToFirst()) (c.getString(0) to c.getString(1)) else null
        }
    }

    fun getTrustedPeerPubKey(deviceId: String): String? = getTrustedPeerKeys(deviceId)?.first

    fun upsertTrustedPeer(peer: TrustedPeer) {
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("device_id", peer.deviceId)
            put("label", peer.label)
            put("public_key_b64", peer.publicKeyB64)
            put("shared_key_b64", peer.sharedKeyB64)
            put("paired_at_ms", peer.pairedAtMs)
        }
        db.insertWithOnConflict("trusted_peers", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun revokeTrustedPeer(deviceId: String) {
        val db = writableDatabase
        db.delete("trusted_peers", "device_id = ?", arrayOf(deviceId))
        db.delete("app_meta", "key LIKE 'peer_id_for:%' AND value = ?", arrayOf(deviceId))
        db.delete("app_meta", "key = ? AND value = ?", arrayOf("last_sync_peer_id", deviceId))
    }

    fun clearTrustedPeers() {
        val db = writableDatabase
        db.delete("trusted_peers", null, null)
        db.delete("app_meta", "key LIKE 'peer_id_for:%'", null)
        db.delete("app_meta", "key = ?", arrayOf("last_sync_peer_id"))
        db.delete("app_meta", "key = ?", arrayOf("ecdh_priv_b64"))
        db.delete("app_meta", "key = ?", arrayOf("ecdh_pub_b64"))
    }

    @Synchronized
    fun checkAndRecordNonce(nonce: String, nowMs: Long, ttlMs: Long): Boolean {
        if (nonce.isBlank()) return false
        val db = writableDatabase
        db.delete("seen_nonces", "expires_at_ms < ?", arrayOf(nowMs.toString()))
        db.rawQuery("SELECT COUNT(*) FROM seen_nonces WHERE nonce = ?", arrayOf(nonce)).use { c ->
            if (c.moveToFirst() && c.getLong(0) > 0L) return false
        }
        val cv = ContentValues().apply {
            put("nonce", nonce)
            put("expires_at_ms", nowMs + ttlMs)
        }
        return db.insert("seen_nonces", null, cv) != -1L
    }

    fun readState(): HotState {
        val db = readableDatabase
        val meta = mutableMapOf<String, String>()
        db.rawQuery("SELECT key, value FROM app_meta", null).use { c ->
            while (c.moveToNext()) {
                meta[c.getString(0)] = c.getString(1)
            }
        }

        val version = meta["version"]?.toIntOrNull() ?: HotState.CURRENT_VERSION
        val timer = meta["timer_json"]?.let {
            try {
                RunwayTimerState.fromJson(JSONObject(it))
            } catch (_: Exception) {
                RunwayTimerState.initial()
            }
        } ?: RunwayTimerState.initial()

        val bindings = mutableMapOf<Int, String>()
        meta["widget_bindings_json"]?.let { raw ->
            try {
                val obj = JSONObject(raw)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val wid = k.toIntOrNull() ?: continue
                    val bid = obj.optString(k, "")
                    if (bid.isNotBlank()) bindings[wid] = bid
                }
            } catch (_: Exception) {
            }
        }

        val subtasksByTask = mutableMapOf<String, MutableList<SubTask>>()
        db.rawQuery(
            """
            SELECT id, task_id, title, take_time_minutes, done, created_at_ms,
                   updated_at_ms, title_updated_at_ms, take_time_updated_at_ms, done_updated_at_ms,
                   md_file_name, md_content, md_updated_at_ms
            FROM subtasks
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                val taskId = c.getString(1)
                val sub = SubTask(
                    id = c.getString(0),
                    title = c.getString(2),
                    takeTimeMinutes = c.getInt(3).coerceAtLeast(1),
                    done = c.getInt(4) != 0,
                    createdAtMs = c.getLong(5),
                    updatedAtMs = c.getLong(6),
                    titleUpdatedAtMs = c.getLong(7),
                    takeTimeUpdatedAtMs = c.getLong(8),
                    doneUpdatedAtMs = c.getLong(9),
                    mdFileName = c.getString(10),
                    mdContent = c.getString(11),
                    mdUpdatedAtMs = c.getLong(12)
                )
                subtasksByTask.getOrPut(taskId) { mutableListOf() }.add(sub)
            }
        }

        val delSubsByTask = mutableMapOf<String, MutableList<DeletedSubTaskTombstone>>()
        db.rawQuery("SELECT task_id, subtask_id, deleted_at_ms FROM deleted_subtasks", null).use { c ->
            while (c.moveToNext()) {
                val taskId = c.getString(0)
                delSubsByTask.getOrPut(taskId) { mutableListOf() }
                    .add(DeletedSubTaskTombstone(c.getString(1), c.getLong(2)))
            }
        }

        val tasksByBucket = mutableMapOf<String, MutableList<TaskNote>>()
        db.rawQuery(
            """
            SELECT id, bucket_id, title, description, take_time_minutes, manual_take_time,
                   deadline_at_ms, created_at_ms, updated_at_ms, is_sub_notes_visible,
                   title_updated_at_ms, description_updated_at_ms, take_time_updated_at_ms,
                   deadline_updated_at_ms, bucket_updated_at_ms,
                   is_important, important_updated_at_ms,
                   is_pinned, pinned_updated_at_ms,
                   md_file_name, md_content, md_updated_at_ms,
                   sub_notes_visible_updated_at_ms
            FROM tasks
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val bucketId = c.getString(1)
                val task = TaskNote(
                    id = id,
                    title = c.getString(2),
                    description = c.getString(3),
                    takeTimeMinutes = c.getInt(4).coerceAtLeast(1),
                    manualTakeTime = c.getInt(5) != 0,
                    deadlineAtMs = c.getLong(6),
                    createdAtMs = c.getLong(7),
                    updatedAtMs = c.getLong(8),
                    isSubNotesVisible = c.getInt(9) != 0,
                    titleUpdatedAtMs = c.getLong(10),
                    descriptionUpdatedAtMs = c.getLong(11),
                    takeTimeUpdatedAtMs = c.getLong(12),
                    deadlineUpdatedAtMs = c.getLong(13),
                    bucketUpdatedAtMs = c.getLong(14),
                    isImportant = c.getInt(15) != 0,
                    importantUpdatedAtMs = c.getLong(16),
                    isPinned = c.getInt(17) != 0,
                    pinnedUpdatedAtMs = c.getLong(18),
                    mdFileName = c.getString(19),
                    mdContent = c.getString(20),
                    mdUpdatedAtMs = c.getLong(21),
                    subNotesVisibleUpdatedAtMs = c.getLong(22),
                    subtasks = subtasksByTask.remove(id).orEmpty(),
                    deletedSubtasks = delSubsByTask.remove(id).orEmpty()
                )
                tasksByBucket.getOrPut(bucketId) { mutableListOf() }.add(task)
            }
        }

        val buckets = mutableListOf<TaskBucket>()
        db.rawQuery(
            "SELECT id, name, created_at_ms, updated_at_ms, name_updated_at_ms, sort_order, order_updated_at_ms FROM buckets ORDER BY rowid ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                buckets.add(
                    TaskBucket(
                        id = id,
                        name = c.getString(1),
                        tasks = tasksByBucket.remove(id).orEmpty(),
                        createdAtMs = c.getLong(2),
                        updatedAtMs = c.getLong(3),
                        nameUpdatedAtMs = c.getLong(4),
                        sortOrder = c.getInt(5),
                        orderUpdatedAtMs = c.getLong(6)
                    )
                )
            }
        }
        if (buckets.isEmpty()) {
            buckets.add(TaskBucket.default())
        }

        val history = mutableListOf<DeletedTaskEntry>()
        db.rawQuery(
            "SELECT bucket_id, bucket_name, task_json, deleted_at_ms FROM deleted_history ORDER BY deleted_at_ms DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val task = try {
                    TaskNote.fromJson(JSONObject(c.getString(2)))
                } catch (_: Exception) {
                    null
                } ?: continue
                history.add(
                    DeletedTaskEntry(
                        task = task,
                        bucketId = c.getString(0),
                        bucketName = c.getString(1),
                        deletedAtMs = c.getLong(3)
                    )
                )
            }
        }

        val deletedBuckets = mutableListOf<DeletedBucketTombstone>()
        db.rawQuery("SELECT id, deleted_at_ms FROM deleted_buckets", null).use { c ->
            while (c.moveToNext()) {
                deletedBuckets.add(DeletedBucketTombstone(c.getString(0), c.getLong(1)))
            }
        }

        val purgedTasks = mutableListOf<PurgedTaskTombstone>()
        db.rawQuery("SELECT task_id, purged_at_ms FROM purged_tasks", null).use { c ->
            while (c.moveToNext()) {
                purgedTasks.add(PurgedTaskTombstone(c.getString(0), c.getLong(1)))
            }
        }

        val unlinkedMdHistory = mutableListOf<UnlinkedMdEntry>()
        db.rawQuery(
            """
            SELECT id, file_name, content, bucket_id, bucket_name, task_id, task_title,
                   subtask_id, subtask_title, is_pinned, pinned_updated_at_ms, unlinked_at_ms
            FROM unlinked_md_history
            ORDER BY unlinked_at_ms DESC, id ASC
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                unlinkedMdHistory.add(
                    UnlinkedMdEntry(
                        id = c.getString(0),
                        fileName = c.getString(1),
                        content = c.getString(2),
                        bucketId = c.getString(3),
                        bucketName = c.getString(4),
                        taskId = c.getString(5),
                        taskTitle = c.getString(6),
                        subtaskId = c.getString(7),
                        subtaskTitle = c.getString(8),
                        isPinned = c.getInt(9) != 0,
                        pinnedUpdatedAtMs = c.getLong(10),
                        unlinkedAtMs = c.getLong(11)
                    )
                )
            }
        }

        val purgedUnlinkedMd = mutableListOf<PurgedUnlinkedMdTombstone>()
        db.rawQuery("SELECT id, purged_at_ms FROM purged_unlinked_md", null).use { c ->
            while (c.moveToNext()) {
                purgedUnlinkedMd.add(PurgedUnlinkedMdTombstone(c.getString(0), c.getLong(1)))
            }
        }

        return HotState(
            version = version,
            buckets = buckets,
            widgetBucketMap = bindings,
            timer = timer,
            deletedHistory = history,
            deletedBuckets = deletedBuckets,
            purgedTasks = purgedTasks,
            unlinkedMdHistory = unlinkedMdHistory,
            purgedUnlinkedMd = purgedUnlinkedMd
        )
    }

    fun writeState(state: HotState) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("deleted_subtasks", null, null)
            db.delete("subtasks", null, null)
            db.delete("tasks", null, null)
            db.delete("buckets", null, null)
            db.delete("deleted_history", null, null)
            db.delete("deleted_buckets", null, null)
            db.delete("purged_tasks", null, null)
            db.delete("unlinked_md_history", null, null)
            db.delete("purged_unlinked_md", null, null)

            for (b in state.buckets) {
                val bCv = ContentValues().apply {
                    put("id", b.id)
                    put("name", b.name)
                    put("created_at_ms", b.createdAtMs)
                    put("updated_at_ms", b.updatedAtMs)
                    put("name_updated_at_ms", b.nameUpdatedAtMs)
                    put("sort_order", b.sortOrder)
                    put("order_updated_at_ms", b.orderUpdatedAtMs)
                }
                db.insertOrThrow("buckets", null, bCv)

                for (t in b.tasks) {
                    val manual = if (t.manualTakeTime) {
                        1
                    } else if (t.subtasks.isEmpty()) {
                        if (t.takeTimeMinutes != TaskNote.DEFAULT_TAKE_TIME_MINUTES) 1 else 0
                    } else {
                        if (t.takeTimeMinutes > t.totalSubTasksMinutes) 1 else 0
                    }
                    val tCv = ContentValues().apply {
                        put("id", t.id)
                        put("bucket_id", b.id)
                        put("title", t.title)
                        put("description", t.description)
                        put("take_time_minutes", t.takeTimeMinutes)
                        put("manual_take_time", manual)
                        put("deadline_at_ms", t.deadlineAtMs)
                        put("created_at_ms", t.createdAtMs)
                        put("updated_at_ms", t.updatedAtMs)
                        put("title_updated_at_ms", t.titleUpdatedAtMs)
                        put("description_updated_at_ms", t.descriptionUpdatedAtMs)
                        put("take_time_updated_at_ms", t.takeTimeUpdatedAtMs)
                        put("deadline_updated_at_ms", t.deadlineUpdatedAtMs)
                        put("bucket_updated_at_ms", t.bucketUpdatedAtMs)
                        put("is_important", if (t.isImportant) 1 else 0)
                        put("important_updated_at_ms", t.importantUpdatedAtMs)
                        put("is_pinned", if (t.isPinned) 1 else 0)
                        put("pinned_updated_at_ms", t.pinnedUpdatedAtMs)
                        put("is_sub_notes_visible", if (t.isSubNotesVisible) 1 else 0)
                        put("sub_notes_visible_updated_at_ms", t.subNotesVisibleUpdatedAtMs)
                        put("md_file_name", t.mdFileName)
                        put("md_content", t.mdContent)
                        put("md_updated_at_ms", t.mdUpdatedAtMs)
                    }
                    db.insertWithOnConflict("tasks", null, tCv, SQLiteDatabase.CONFLICT_REPLACE)

                    for (s in t.subtasks) {
                        val sCv = ContentValues().apply {
                            put("id", s.id)
                            put("task_id", t.id)
                            put("title", s.title)
                            put("take_time_minutes", s.takeTimeMinutes)
                            put("done", if (s.done) 1 else 0)
                            put("created_at_ms", s.createdAtMs)
                            put("updated_at_ms", s.updatedAtMs)
                            put("title_updated_at_ms", s.titleUpdatedAtMs)
                            put("take_time_updated_at_ms", s.takeTimeUpdatedAtMs)
                            put("done_updated_at_ms", s.doneUpdatedAtMs)
                            put("md_file_name", s.mdFileName)
                            put("md_content", s.mdContent)
                            put("md_updated_at_ms", s.mdUpdatedAtMs)
                        }
                        db.insertWithOnConflict("subtasks", null, sCv, SQLiteDatabase.CONFLICT_REPLACE)
                    }

                    for (ds in t.deletedSubtasks) {
                        val dsCv = ContentValues().apply {
                            put("task_id", t.id)
                            put("subtask_id", ds.id)
                            put("deleted_at_ms", ds.deletedAtMs)
                        }
                        db.insertWithOnConflict("deleted_subtasks", null, dsCv, SQLiteDatabase.CONFLICT_REPLACE)
                    }
                }
            }

            for (d in state.deletedHistory) {
                val dCv = ContentValues().apply {
                    put("task_id", d.task.id)
                    put("bucket_id", d.bucketId)
                    put("bucket_name", d.bucketName)
                    put("task_json", d.task.toJson().toString())
                    put("deleted_at_ms", d.deletedAtMs)
                }
                db.insertWithOnConflict("deleted_history", null, dCv, SQLiteDatabase.CONFLICT_REPLACE)
            }

            for (dbEntry in state.deletedBuckets) {
                val cv = ContentValues().apply {
                    put("id", dbEntry.id)
                    put("deleted_at_ms", dbEntry.deletedAtMs)
                }
                db.insertWithOnConflict("deleted_buckets", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }

            for (pt in state.purgedTasks) {
                val cv = ContentValues().apply {
                    put("task_id", pt.taskId)
                    put("purged_at_ms", pt.purgedAtMs)
                }
                db.insertWithOnConflict("purged_tasks", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }

            for (u in state.unlinkedMdHistory) {
                val cv = ContentValues().apply {
                    put("id", u.id)
                    put("file_name", u.fileName)
                    put("content", u.content)
                    put("bucket_id", u.bucketId)
                    put("bucket_name", u.bucketName)
                    put("task_id", u.taskId)
                    put("task_title", u.taskTitle)
                    put("subtask_id", u.subtaskId)
                    put("subtask_title", u.subtaskTitle)
                    put("is_pinned", if (u.isPinned) 1 else 0)
                    put("pinned_updated_at_ms", u.pinnedUpdatedAtMs)
                    put("unlinked_at_ms", u.unlinkedAtMs)
                }
                db.insertWithOnConflict("unlinked_md_history", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }

            for (pu in state.purgedUnlinkedMd) {
                val cv = ContentValues().apply {
                    put("id", pu.id)
                    put("purged_at_ms", pu.purgedAtMs)
                }
                db.insertWithOnConflict("purged_unlinked_md", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }

            val bindingsObj = JSONObject()
            for ((wid, bid) in state.widgetBucketMap) {
                bindingsObj.put(wid.toString(), bid)
            }
            val metaEntries = listOf(
                "version" to state.version.toString(),
                "timer_json" to state.timer.toJson().toString(),
                "widget_bindings_json" to bindingsObj.toString()
            )
            for ((k, v) in metaEntries) {
                val mCv = ContentValues().apply {
                    put("key", k)
                    put("value", v)
                }
                db.insertWithOnConflict("app_meta", null, mCv, SQLiteDatabase.CONFLICT_REPLACE)
            }

            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun writeTimerFast(state: HotState): Boolean {
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("key", "timer_json")
            put("value", state.timer.toJson().toString())
        }
        db.insertWithOnConflict("app_meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        return true
    }

    fun updateTaskSubNotesVisibleFast(taskId: String, state: HotState): Boolean {
        val pair = state.buckets.asSequence()
            .flatMap { b -> b.tasks.asSequence().map { b to it } }
            .firstOrNull { (_, t) -> t.id == taskId } ?: return false
        val (bucket, task) = pair
        val db = writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                put("is_sub_notes_visible", if (task.isSubNotesVisible) 1 else 0)
                put("sub_notes_visible_updated_at_ms", task.subNotesVisibleUpdatedAtMs)
                put("updated_at_ms", task.updatedAtMs)
            }
            if (db.update("tasks", cv, "id = ?", arrayOf(taskId)) == 0) return false
            val bCv = ContentValues().apply { put("updated_at_ms", bucket.updatedAtMs) }
            db.update("buckets", bCv, "id = ?", arrayOf(bucket.id))
            db.delete("deleted_buckets", "id = ?", arrayOf(bucket.id))
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    fun updateTaskPinnedFast(taskId: String, state: HotState): Boolean {
        val pair = state.buckets.asSequence()
            .flatMap { b -> b.tasks.asSequence().map { b to it } }
            .firstOrNull { (_, t) -> t.id == taskId } ?: return false
        val (bucket, task) = pair
        val db = writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                put("is_pinned", if (task.isPinned) 1 else 0)
                put("pinned_updated_at_ms", task.pinnedUpdatedAtMs)
                put("updated_at_ms", task.updatedAtMs)
            }
            val updated = db.update("tasks", cv, "id = ?", arrayOf(taskId))
            if (updated == 0) return false
            val bCv = ContentValues().apply { put("updated_at_ms", bucket.updatedAtMs) }
            db.update("buckets", bCv, "id = ?", arrayOf(bucket.id))
            db.delete("deleted_buckets", "id = ?", arrayOf(bucket.id))
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    fun updateSubTaskDoneFast(taskId: String, subTaskId: String, state: HotState): Boolean {
        val pair = state.buckets.asSequence()
            .flatMap { b -> b.tasks.asSequence().map { b to it } }
            .firstOrNull { (_, t) -> t.id == taskId } ?: return false
        val (bucket, task) = pair
        val sub = task.subtasks.firstOrNull { it.id == subTaskId } ?: return false
        val db = writableDatabase
        db.beginTransaction()
        try {
            val sCv = ContentValues().apply {
                put("done", if (sub.done) 1 else 0)
                put("done_updated_at_ms", sub.doneUpdatedAtMs)
                put("updated_at_ms", sub.updatedAtMs)
            }
            if (db.update("subtasks", sCv, "id = ? AND task_id = ?", arrayOf(subTaskId, taskId)) == 0) {
                return false
            }
            val tCv = ContentValues().apply { put("updated_at_ms", task.updatedAtMs) }
            db.update("tasks", tCv, "id = ?", arrayOf(taskId))
            val bCv = ContentValues().apply { put("updated_at_ms", bucket.updatedAtMs) }
            db.update("buckets", bCv, "id = ?", arrayOf(bucket.id))
            db.delete("deleted_buckets", "id = ?", arrayOf(bucket.id))
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    fun updateTaskMarkdownFast(taskId: String, state: HotState): Boolean {
        val pair = state.buckets.asSequence()
            .flatMap { b -> b.tasks.asSequence().map { b to it } }
            .firstOrNull { (_, t) -> t.id == taskId } ?: return false
        val (bucket, task) = pair
        val db = writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                put("md_file_name", task.mdFileName)
                put("md_content", task.mdContent)
                put("md_updated_at_ms", task.mdUpdatedAtMs)
                put("updated_at_ms", task.updatedAtMs)
            }
            if (db.update("tasks", cv, "id = ?", arrayOf(taskId)) == 0) return false
            val bCv = ContentValues().apply { put("updated_at_ms", bucket.updatedAtMs) }
            db.update("buckets", bCv, "id = ?", arrayOf(bucket.id))
            db.delete("deleted_buckets", "id = ?", arrayOf(bucket.id))
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    fun updateSubTaskMarkdownFast(taskId: String, subTaskId: String, state: HotState): Boolean {
        val pair = state.buckets.asSequence()
            .flatMap { b -> b.tasks.asSequence().map { b to it } }
            .firstOrNull { (_, t) -> t.id == taskId } ?: return false
        val (bucket, task) = pair
        val sub = task.subtasks.firstOrNull { it.id == subTaskId } ?: return false
        val db = writableDatabase
        db.beginTransaction()
        try {
            val sCv = ContentValues().apply {
                put("md_file_name", sub.mdFileName)
                put("md_content", sub.mdContent)
                put("md_updated_at_ms", sub.mdUpdatedAtMs)
                put("updated_at_ms", sub.updatedAtMs)
            }
            if (db.update("subtasks", sCv, "id = ? AND task_id = ?", arrayOf(subTaskId, taskId)) == 0) {
                return false
            }
            val tCv = ContentValues().apply { put("updated_at_ms", task.updatedAtMs) }
            db.update("tasks", tCv, "id = ?", arrayOf(taskId))
            val bCv = ContentValues().apply { put("updated_at_ms", bucket.updatedAtMs) }
            db.update("buckets", bCv, "id = ?", arrayOf(bucket.id))
            db.delete("deleted_buckets", "id = ?", arrayOf(bucket.id))
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    companion object {
        const val DB_NAME = "ram_notes.db"
        const val DB_VERSION = 13
    }
}
