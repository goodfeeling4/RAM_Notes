use crate::models::{
    now_ms, DeletedBucketTombstone, DeletedSubTaskTombstone, DeletedTaskEntry, HotState,
    PurgedTaskTombstone, RunwayTimerState, SubTask, TaskBucket, TaskNote, ThemePreference,
    TIMER_PRESETS_MINUTES,
};
use rusqlite::{params, Connection};
use std::collections::{BTreeMap, HashMap};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, OnceLock};

pub const DB_FILE: &str = "ram_notes.db";
pub const LEGACY_JSON_FILE: &str = "hot_state.json";
pub const LEGACY_MIGRATED_FILE: &str = "hot_state.json.migrated";
const SCHEMA_VERSION: i64 = 11;

#[cfg(unix)]
fn set_unix_mode(path: &Path, mode: u32) {
    use std::os::unix::fs::PermissionsExt;
    if path.exists() {
        let _ = fs::set_permissions(path, fs::Permissions::from_mode(mode));
    }
}

#[cfg(not(unix))]
fn set_unix_mode(_path: &Path, _mode: u32) {}

fn harden_db_permissions(dir: &Path) {
    set_unix_mode(dir, 0o700);
    let db = db_path(dir);
    set_unix_mode(&db, 0o600);
    let db_str = db.to_string_lossy();
    set_unix_mode(Path::new(&format!("{db_str}-wal")), 0o600);
    set_unix_mode(Path::new(&format!("{db_str}-shm")), 0o600);
}

pub fn default_data_dir() -> PathBuf {
    if let Ok(xdg) = std::env::var("XDG_DATA_HOME") {
        if !xdg.trim().is_empty() {
            return PathBuf::from(xdg).join("ram-notes");
        }
    }
    if let Ok(home) = std::env::var("HOME") {
        if !home.trim().is_empty() {
            return PathBuf::from(home).join(".local/share/ram-notes");
        }
    }
    PathBuf::from(".ram-notes")
}

pub fn db_path(dir: &Path) -> PathBuf {
    dir.join(DB_FILE)
}

pub fn open_db(dir: &Path) -> rusqlite::Result<Connection> {
    let _ = fs::create_dir_all(dir);
    set_unix_mode(dir, 0o700);
    let path = db_path(dir);
    let conn = Connection::open(&path)?;
    conn.execute_batch(
        "PRAGMA journal_mode=WAL;
         PRAGMA synchronous=NORMAL;
         PRAGMA busy_timeout=5000;
         PRAGMA foreign_keys=ON;",
    )?;
    let current_ver: i64 = conn
        .query_row("PRAGMA user_version", [], |r| r.get(0))
        .unwrap_or(0);
    if current_ver < SCHEMA_VERSION {
        init_schema(&conn)?;
        let _ = conn.execute_batch(&format!("PRAGMA user_version={SCHEMA_VERSION};"));
    }
    harden_db_permissions(dir);
    Ok(conn)
}

fn init_schema(conn: &Connection) -> rusqlite::Result<()> {
    conn.execute_batch(
        "CREATE TABLE IF NOT EXISTS buckets (
            id TEXT PRIMARY KEY,
            name TEXT NOT NULL,
            created_at_ms INTEGER NOT NULL DEFAULT 0,
            updated_at_ms INTEGER NOT NULL DEFAULT 0,
            name_updated_at_ms INTEGER NOT NULL DEFAULT 0
        );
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
            md_file_name TEXT NOT NULL DEFAULT '',
            md_content TEXT NOT NULL DEFAULT '',
            md_updated_at_ms INTEGER NOT NULL DEFAULT 0
        );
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
        );
        CREATE TABLE IF NOT EXISTS deleted_subtasks (
            task_id TEXT NOT NULL,
            subtask_id TEXT NOT NULL,
            deleted_at_ms INTEGER NOT NULL,
            PRIMARY KEY (task_id, subtask_id)
        );
        CREATE TABLE IF NOT EXISTS deleted_history (
            task_id TEXT NOT NULL,
            bucket_id TEXT NOT NULL,
            bucket_name TEXT NOT NULL,
            task_json TEXT NOT NULL,
            deleted_at_ms INTEGER NOT NULL,
            PRIMARY KEY (task_id, deleted_at_ms)
        );
        CREATE TABLE IF NOT EXISTS deleted_buckets (
            id TEXT PRIMARY KEY,
            deleted_at_ms INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS purged_tasks (
            task_id TEXT PRIMARY KEY,
            purged_at_ms INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS trusted_peers (
            device_id TEXT PRIMARY KEY,
            label TEXT NOT NULL,
            public_key_b64 TEXT NOT NULL,
            shared_key_b64 TEXT NOT NULL DEFAULT '',
            paired_at_ms INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS seen_nonces (
            nonce TEXT PRIMARY KEY,
            expires_at_ms INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS app_meta (
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL
        );",
    )?;
    for stmt in [
        "ALTER TABLE buckets ADD COLUMN updated_at_ms INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE buckets ADD COLUMN name_updated_at_ms INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE tasks ADD COLUMN title_updated_at_ms INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE tasks ADD COLUMN description_updated_at_ms INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE tasks ADD COLUMN take_time_updated_at_ms INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE tasks ADD COLUMN deadline_updated_at_ms INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE tasks ADD COLUMN bucket_updated_at_ms INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE tasks ADD COLUMN is_important INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE tasks ADD COLUMN important_updated_at_ms INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE tasks ADD COLUMN is_pinned INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE tasks ADD COLUMN pinned_updated_at_ms INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE tasks ADD COLUMN md_file_name TEXT NOT NULL DEFAULT ''",
        "ALTER TABLE tasks ADD COLUMN md_content TEXT NOT NULL DEFAULT ''",
        "ALTER TABLE tasks ADD COLUMN md_updated_at_ms INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE subtasks ADD COLUMN updated_at_ms INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE subtasks ADD COLUMN title_updated_at_ms INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE subtasks ADD COLUMN take_time_updated_at_ms INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE subtasks ADD COLUMN done_updated_at_ms INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE subtasks ADD COLUMN md_file_name TEXT NOT NULL DEFAULT ''",
        "ALTER TABLE subtasks ADD COLUMN md_content TEXT NOT NULL DEFAULT ''",
        "ALTER TABLE subtasks ADD COLUMN md_updated_at_ms INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE trusted_peers ADD COLUMN shared_key_b64 TEXT NOT NULL DEFAULT ''",
    ] {
        let _ = conn.execute(stmt, []);
    }
    Ok(())
}

pub fn query_data_version(conn: &Connection) -> i64 {
    conn.query_row("PRAGMA data_version", [], |row| row.get::<_, i64>(0))
        .unwrap_or(0)
}

pub fn get_meta(dir: &Path, key: &str) -> Option<String> {
    let conn = open_db(dir).ok()?;
    conn.query_row(
        "SELECT value FROM app_meta WHERE key = ?1",
        params![key],
        |row| row.get::<_, String>(0),
    )
    .ok()
}

pub fn set_meta(dir: &Path, key: &str, value: &str) {
    if let Ok(conn) = open_db(dir) {
        let _ = conn.execute(
            "INSERT INTO app_meta(key, value) VALUES(?1, ?2)
             ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            params![key, value],
        );
    }
}

pub fn delete_meta(dir: &Path, key: &str) {
    if let Ok(conn) = open_db(dir) {
        let _ = conn.execute("DELETE FROM app_meta WHERE key = ?1", params![key]);
    }
}

const META_TIMER_FREQ_JSON: &str = "timer_freq_json";

pub fn record_timer_usage(dir: &Path, minutes: u32) {
    let clean_minutes = minutes.max(1);
    let mut map: BTreeMap<String, u64> = get_meta(dir, META_TIMER_FREQ_JSON)
        .and_then(|raw| serde_json::from_str(&raw).ok())
        .unwrap_or_default();
    let key = clean_minutes.to_string();
    let prev = map.get(&key).copied().unwrap_or(0);
    map.insert(key, prev + 1);
    if let Ok(json) = serde_json::to_string(&map) {
        set_meta(dir, META_TIMER_FREQ_JSON, &json);
    }
}

pub fn get_frequent_timer_presets(dir: &Path, limit: usize) -> Vec<u32> {
    let mut counts: Vec<(u32, u64)> = get_meta(dir, META_TIMER_FREQ_JSON)
        .and_then(|raw| serde_json::from_str::<BTreeMap<String, u64>>(&raw).ok())
        .map(|map| {
            map.into_iter()
                .filter_map(|(k, v)| {
                    let mins = k.parse::<u32>().ok()?;
                    if mins > 0 && v > 0 {
                        Some((mins, v))
                    } else {
                        None
                    }
                })
                .collect()
        })
        .unwrap_or_default();

    counts.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));

    let mut result: Vec<u32> = Vec::new();
    for (mins, _) in counts {
        if result.len() >= limit {
            break;
        }
        if !result.contains(&mins) {
            result.push(mins);
        }
    }
    for &fallback in TIMER_PRESETS_MINUTES {
        if result.len() >= limit {
            break;
        }
        if !result.contains(&fallback) {
            result.push(fallback);
        }
    }
    result
}

#[derive(Debug, Clone)]
pub struct TrustedPeer {
    pub device_id: String,
    pub label: String,
    pub public_key_b64: String,
    pub shared_key_b64: String,
    pub paired_at_ms: i64,
}

pub fn list_trusted_peers(dir: &Path) -> Vec<TrustedPeer> {
    let Ok(conn) = open_db(dir) else {
        return Vec::new();
    };
    let Ok(mut stmt) = conn.prepare(
        "SELECT device_id, label, public_key_b64, shared_key_b64, paired_at_ms FROM trusted_peers ORDER BY paired_at_ms DESC",
    ) else {
        return Vec::new();
    };
    let rows = stmt.query_map([], |r| {
        Ok(TrustedPeer {
            device_id: r.get(0)?,
            label: r.get(1)?,
            public_key_b64: r.get(2)?,
            shared_key_b64: r.get(3)?,
            paired_at_ms: r.get(4)?,
        })
    });
    match rows {
        Ok(iter) => iter.flatten().collect(),
        Err(_) => Vec::new(),
    }
}

pub fn get_trusted_peer_keys(dir: &Path, device_id: &str) -> Option<(String, String)> {
    let conn = open_db(dir).ok()?;
    conn.query_row(
        "SELECT public_key_b64, shared_key_b64 FROM trusted_peers WHERE device_id = ?1",
        params![device_id],
        |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)),
    )
    .ok()
}

pub fn get_trusted_peer_pubkey(dir: &Path, device_id: &str) -> Option<String> {
    get_trusted_peer_keys(dir, device_id).map(|(pk, _)| pk)
}

pub fn upsert_trusted_peer(dir: &Path, peer: &TrustedPeer) {
    if let Ok(conn) = open_db(dir) {
        let _ = conn.execute(
            "INSERT INTO trusted_peers(device_id, label, public_key_b64, shared_key_b64, paired_at_ms)
             VALUES(?1, ?2, ?3, ?4, ?5)
             ON CONFLICT(device_id) DO UPDATE SET
               label = excluded.label,
               public_key_b64 = excluded.public_key_b64,
               shared_key_b64 = excluded.shared_key_b64,
               paired_at_ms = excluded.paired_at_ms",
            params![
                peer.device_id,
                peer.label,
                peer.public_key_b64,
                peer.shared_key_b64,
                peer.paired_at_ms
            ],
        );
    }
}

pub fn revoke_trusted_peer(dir: &Path, device_id: &str) {
    if let Ok(conn) = open_db(dir) {
        let _ = conn.execute("DELETE FROM trusted_peers WHERE device_id = ?1", params![device_id]);
    }
}

pub fn clear_trusted_peers(dir: &Path) {
    if let Ok(conn) = open_db(dir) {
        let _ = conn.execute("DELETE FROM trusted_peers", []);
        let _ = conn.execute("DELETE FROM app_meta WHERE key = 'last_sync_peer_id'", []);
    }
}

pub fn check_and_record_nonce_db(dir: &Path, nonce: &str, now_ms: i64, ttl_ms: i64) -> bool {
    if nonce.trim().is_empty() {
        return false;
    }
    let Ok(conn) = open_db(dir) else {
        return false;
    };
    let _ = conn.execute("DELETE FROM seen_nonces WHERE expires_at_ms < ?1", params![now_ms]);
    let exists: i64 = conn
        .query_row(
            "SELECT COUNT(*) FROM seen_nonces WHERE nonce = ?1",
            params![nonce],
            |r| r.get(0),
        )
        .unwrap_or(1);
    if exists > 0 {
        return false;
    }
    conn.execute(
        "INSERT INTO seen_nonces(nonce, expires_at_ms) VALUES(?1, ?2)",
        params![nonce, now_ms + ttl_ms],
    )
    .is_ok()
}

pub fn load_state(dir: &Path) -> HotState {
    let Ok(mut conn) = open_db(dir) else {
        return HotState::default();
    };

    // One-time migration from hot_state.json -> ram_notes.db
    let legacy_path = dir.join(LEGACY_JSON_FILE);
    if legacy_path.exists() {
        let bucket_count: i64 = conn
            .query_row("SELECT COUNT(*) FROM buckets", [], |r| r.get(0))
            .unwrap_or(0);
        if bucket_count == 0 {
            if let Ok(raw) = fs::read_to_string(&legacy_path) {
                if let Ok(mut parsed) = serde_json::from_str::<HotState>(&raw) {
                    parsed.ensure_default_bucket();
                    if write_state_conn(&mut conn, &parsed).is_ok() {
                        let _ = fs::rename(&legacy_path, dir.join(LEGACY_MIGRATED_FILE));
                    }
                }
            }
        }
    }

    let mut state = read_state_conn(&conn).unwrap_or_default();
    state.ensure_default_bucket();
    if state.purge_expired_history(now_ms()) {
        let _ = write_state_conn(&mut conn, &state);
    }
    state
}

pub fn save_state(dir: &Path, state: &HotState) -> std::io::Result<()> {
    let mut conn = open_db(dir)
        .map_err(|e| std::io::Error::new(std::io::ErrorKind::Other, e.to_string()))?;
    write_state_conn(&mut conn, state)
        .map_err(|e| std::io::Error::new(std::io::ErrorKind::Other, e.to_string()))?;
    sync_md_files_to_disk(dir, state);
    Ok(())
}

/// Fast single-row update for interactive timer ticks/controls (avoids 7-table rewrite).
pub fn save_timer_state(dir: &Path, timer: &RunwayTimerState) -> std::io::Result<()> {
    let timer_json = serde_json::to_string(timer)
        .map_err(|e| std::io::Error::new(std::io::ErrorKind::Other, e.to_string()))?;
    let conn = open_db(dir)
        .map_err(|e| std::io::Error::new(std::io::ErrorKind::Other, e.to_string()))?;
    conn.execute(
        "INSERT INTO app_meta(key, value) VALUES('timer_json', ?1)
         ON CONFLICT(key) DO UPDATE SET value = excluded.value",
        params![timer_json],
    )
    .map_err(|e| std::io::Error::new(std::io::ErrorKind::Other, e.to_string()))?;
    Ok(())
}

fn read_state_conn(conn: &Connection) -> rusqlite::Result<HotState> {
    let mut meta_map = std::collections::HashMap::<String, String>::new();
    {
        let mut stmt = conn.prepare("SELECT key, value FROM app_meta")?;
        let rows = stmt.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)))?;
        for row in rows.flatten() {
            meta_map.insert(row.0, row.1);
        }
    }

    let version: u32 = meta_map
        .get("version")
        .and_then(|v| v.parse().ok())
        .unwrap_or(4);
    let theme = match meta_map.get("theme").map(String::as_str) {
        Some("ink") => ThemePreference::Ink,
        _ => ThemePreference::Paper,
    };
    let timer: RunwayTimerState = meta_map
        .get("timer_json")
        .and_then(|s| serde_json::from_str(s).ok())
        .unwrap_or_default();
    let widget_bindings: BTreeMap<String, String> = meta_map
        .get("widget_bindings_json")
        .and_then(|s| serde_json::from_str(s).ok())
        .unwrap_or_default();

    let mut subtasks_by_task = std::collections::HashMap::<String, Vec<SubTask>>::new();
    {
        let mut stmt = conn.prepare(
            "SELECT id, task_id, title, take_time_minutes, done, created_at_ms,
                    updated_at_ms, title_updated_at_ms, take_time_updated_at_ms, done_updated_at_ms,
                    md_file_name, md_content, md_updated_at_ms
             FROM subtasks",
        )?;
        let rows = stmt.query_map([], |r| {
            Ok((
                r.get::<_, String>(1)?,
                SubTask {
                    id: r.get(0)?,
                    title: r.get(2)?,
                    take_time_minutes: r.get::<_, u32>(3)?.max(1),
                    done: r.get::<_, i64>(4)? != 0,
                    created_at_ms: r.get(5)?,
                    updated_at_ms: r.get(6)?,
                    title_updated_at_ms: r.get(7)?,
                    take_time_updated_at_ms: r.get(8)?,
                    done_updated_at_ms: r.get(9)?,
                    md_file_name: r.get(10)?,
                    md_content: r.get(11)?,
                    md_updated_at_ms: r.get(12)?,
                },
            ))
        })?;
        for row in rows.flatten() {
            subtasks_by_task.entry(row.0).or_default().push(row.1);
        }
    }

    let mut del_subs_by_task =
        std::collections::HashMap::<String, Vec<DeletedSubTaskTombstone>>::new();
    {
        let mut stmt =
            conn.prepare("SELECT task_id, subtask_id, deleted_at_ms FROM deleted_subtasks")?;
        let rows = stmt.query_map([], |r| {
            Ok((
                r.get::<_, String>(0)?,
                DeletedSubTaskTombstone {
                    id: r.get(1)?,
                    deleted_at_ms: r.get(2)?,
                },
            ))
        })?;
        for row in rows.flatten() {
            del_subs_by_task.entry(row.0).or_default().push(row.1);
        }
    }

    let mut tasks_by_bucket = std::collections::HashMap::<String, Vec<TaskNote>>::new();
    {
        let mut stmt = conn.prepare(
            "SELECT id, bucket_id, title, description, take_time_minutes, manual_take_time,
                    deadline_at_ms, created_at_ms, updated_at_ms, is_sub_notes_visible,
                    title_updated_at_ms, description_updated_at_ms, take_time_updated_at_ms,
                    deadline_updated_at_ms, bucket_updated_at_ms,
                    is_important, important_updated_at_ms,
                    is_pinned, pinned_updated_at_ms,
                    md_file_name, md_content, md_updated_at_ms
             FROM tasks",
        )?;
        let rows = stmt.query_map([], |r| {
            let id: String = r.get(0)?;
            let bucket_id: String = r.get(1)?;
            let subs = subtasks_by_task.remove(&id).unwrap_or_default();
            let del_subs = del_subs_by_task.remove(&id).unwrap_or_default();
            Ok((
                bucket_id,
                TaskNote {
                    id,
                    title: r.get(2)?,
                    description: r.get(3)?,
                    take_time_minutes: r.get::<_, u32>(4)?.max(1),
                    manual_take_time: r.get::<_, i64>(5)? != 0,
                    deadline_at_ms: r.get(6)?,
                    created_at_ms: r.get(7)?,
                    updated_at_ms: r.get(8)?,
                    is_sub_notes_visible: r.get::<_, i64>(9)? != 0,
                    title_updated_at_ms: r.get(10)?,
                    description_updated_at_ms: r.get(11)?,
                    take_time_updated_at_ms: r.get(12)?,
                    deadline_updated_at_ms: r.get(13)?,
                    bucket_updated_at_ms: r.get(14)?,
                    is_important: r.get::<_, i64>(15)? != 0,
                    important_updated_at_ms: r.get(16)?,
                    is_pinned: r.get::<_, i64>(17)? != 0,
                    pinned_updated_at_ms: r.get(18)?,
                    md_file_name: r.get(19)?,
                    md_content: r.get(20)?,
                    md_updated_at_ms: r.get(21)?,
                    subtasks: subs,
                    deleted_subtasks: del_subs,
                },
            ))
        })?;
        for row in rows.flatten() {
            tasks_by_bucket.entry(row.0).or_default().push(row.1);
        }
    }

    let mut buckets = Vec::new();
    {
        let mut stmt = conn.prepare(
            "SELECT id, name, created_at_ms, updated_at_ms, name_updated_at_ms FROM buckets ORDER BY rowid ASC",
        )?;
        let rows = stmt.query_map([], |r| {
            let id: String = r.get(0)?;
            let tasks = tasks_by_bucket.remove(&id).unwrap_or_default();
            Ok(TaskBucket {
                id,
                name: r.get(1)?,
                tasks,
                created_at_ms: r.get(2)?,
                updated_at_ms: r.get(3)?,
                name_updated_at_ms: r.get(4)?,
            })
        })?;
        for row in rows.flatten() {
            buckets.push(row);
        }
    }

    let mut deleted_history = Vec::new();
    {
        let mut stmt = conn.prepare(
            "SELECT bucket_id, bucket_name, task_json, deleted_at_ms
             FROM deleted_history ORDER BY deleted_at_ms DESC",
        )?;
        let rows = stmt.query_map([], |r| {
            let task_json: String = r.get(2)?;
            let task: Option<TaskNote> = serde_json::from_str(&task_json).ok();
            Ok(task.map(|t| DeletedTaskEntry {
                task: t,
                bucket_id: r.get(0).unwrap_or_default(),
                bucket_name: r.get(1).unwrap_or_default(),
                deleted_at_ms: r.get(3).unwrap_or(0),
            }))
        })?;
        for row in rows.flatten().flatten() {
            deleted_history.push(row);
        }
    }

    let mut deleted_buckets = Vec::new();
    {
        let mut stmt = conn.prepare("SELECT id, deleted_at_ms FROM deleted_buckets")?;
        let rows = stmt.query_map([], |r| {
            Ok(DeletedBucketTombstone {
                id: r.get(0)?,
                deleted_at_ms: r.get(1)?,
            })
        })?;
        for row in rows.flatten() {
            deleted_buckets.push(row);
        }
    }

    let mut purged_tasks = Vec::new();
    {
        let mut stmt = conn.prepare("SELECT task_id, purged_at_ms FROM purged_tasks")?;
        let rows = stmt.query_map([], |r| {
            Ok(PurgedTaskTombstone {
                task_id: r.get(0)?,
                purged_at_ms: r.get(1)?,
            })
        })?;
        for row in rows.flatten() {
            purged_tasks.push(row);
        }
    }

    Ok(HotState {
        version,
        theme,
        buckets,
        widget_bindings,
        timer,
        deleted_history,
        deleted_buckets,
        purged_tasks,
    })
}

fn write_state_conn(conn: &mut Connection, state: &HotState) -> rusqlite::Result<()> {
    let tx = conn.transaction()?;
    tx.execute("DELETE FROM deleted_subtasks", [])?;
    tx.execute("DELETE FROM subtasks", [])?;
    tx.execute("DELETE FROM tasks", [])?;
    tx.execute("DELETE FROM buckets", [])?;
    tx.execute("DELETE FROM deleted_history", [])?;
    tx.execute("DELETE FROM deleted_buckets", [])?;
    tx.execute("DELETE FROM purged_tasks", [])?;

    for b in &state.buckets {
        tx.execute(
            "INSERT INTO buckets(id, name, created_at_ms, updated_at_ms, name_updated_at_ms) VALUES(?1, ?2, ?3, ?4, ?5)",
            params![b.id, b.name, b.created_at_ms, b.updated_at_ms, b.name_updated_at_ms],
        )?;
        for t in &b.tasks {
            tx.execute(
                "INSERT INTO tasks(
                    id, bucket_id, title, description, take_time_minutes, manual_take_time,
                    deadline_at_ms, created_at_ms, updated_at_ms, is_sub_notes_visible,
                    title_updated_at_ms, description_updated_at_ms, take_time_updated_at_ms,
                    deadline_updated_at_ms, bucket_updated_at_ms,
                    is_important, important_updated_at_ms,
                    is_pinned, pinned_updated_at_ms,
                    md_file_name, md_content, md_updated_at_ms
                 ) VALUES(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15, ?16, ?17, ?18, ?19, ?20, ?21, ?22)",
                params![
                    t.id,
                    b.id,
                    t.title,
                    t.description,
                    t.take_time_minutes,
                    if t.manual_take_time { 1 } else { 0 },
                    t.deadline_at_ms,
                    t.created_at_ms,
                    t.updated_at_ms,
                    if t.is_sub_notes_visible { 1 } else { 0 },
                    t.title_updated_at_ms,
                    t.description_updated_at_ms,
                    t.take_time_updated_at_ms,
                    t.deadline_updated_at_ms,
                    t.bucket_updated_at_ms,
                    if t.is_important { 1 } else { 0 },
                    t.important_updated_at_ms,
                    if t.is_pinned { 1 } else { 0 },
                    t.pinned_updated_at_ms,
                    t.md_file_name,
                    t.md_content,
                    t.md_updated_at_ms
                ],
            )?;
            for s in &t.subtasks {
                tx.execute(
                    "INSERT INTO subtasks(
                        id, task_id, title, take_time_minutes, done, created_at_ms,
                        updated_at_ms, title_updated_at_ms, take_time_updated_at_ms, done_updated_at_ms,
                        md_file_name, md_content, md_updated_at_ms
                     ) VALUES(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13)",
                    params![
                        s.id,
                        t.id,
                        s.title,
                        s.take_time_minutes,
                        if s.done { 1 } else { 0 },
                        s.created_at_ms,
                        s.updated_at_ms,
                        s.title_updated_at_ms,
                        s.take_time_updated_at_ms,
                        s.done_updated_at_ms,
                        s.md_file_name,
                        s.md_content,
                        s.md_updated_at_ms
                    ],
                )?;
            }
            for ds in &t.deleted_subtasks {
                tx.execute(
                    "INSERT OR REPLACE INTO deleted_subtasks(task_id, subtask_id, deleted_at_ms)
                     VALUES(?1, ?2, ?3)",
                    params![t.id, ds.id, ds.deleted_at_ms],
                )?;
            }
        }
    }

    for d in &state.deleted_history {
        if let Ok(task_json) = serde_json::to_string(&d.task) {
            tx.execute(
                "INSERT OR REPLACE INTO deleted_history(
                    task_id, bucket_id, bucket_name, task_json, deleted_at_ms
                 ) VALUES(?1, ?2, ?3, ?4, ?5)",
                params![d.task.id, d.bucket_id, d.bucket_name, task_json, d.deleted_at_ms],
            )?;
        }
    }

    for db in &state.deleted_buckets {
        tx.execute(
            "INSERT OR REPLACE INTO deleted_buckets(id, deleted_at_ms) VALUES(?1, ?2)",
            params![db.id, db.deleted_at_ms],
        )?;
    }

    for pt in &state.purged_tasks {
        tx.execute(
            "INSERT OR REPLACE INTO purged_tasks(task_id, purged_at_ms) VALUES(?1, ?2)",
            params![pt.task_id, pt.purged_at_ms],
        )?;
    }

    let theme_str = match state.theme {
        ThemePreference::Paper => "paper",
        ThemePreference::Ink => "ink",
    };
    let timer_json = serde_json::to_string(&state.timer).unwrap_or_default();
    let bindings_json = serde_json::to_string(&state.widget_bindings).unwrap_or_default();
    for (k, v) in [
        ("version", state.version.to_string()),
        ("theme", theme_str.to_string()),
        ("timer_json", timer_json),
        ("widget_bindings_json", bindings_json),
    ] {
        tx.execute(
            "INSERT INTO app_meta(key, value) VALUES(?1, ?2)
             ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            params![k, v],
        )?;
    }

    tx.commit()
}

const META_LOCAL_MD_LINKS_JSON: &str = "local_md_links_json";

pub fn default_md_filename(title: &str) -> String {
    let mut slug: String = title
        .trim()
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || c == '-' || c == '_' {
                c
            } else if c.is_whitespace() {
                '-'
            } else {
                '_'
            }
        })
        .collect();
    while slug.contains("--") {
        slug = slug.replace("--", "-");
    }
    let slug = slug.trim_matches(|c| c == '-' || c == '_');
    if slug.is_empty() {
        "note.md".to_string()
    } else if slug.to_ascii_lowercase().ends_with(".md") {
        slug.to_string()
    } else {
        format!("{slug}.md")
    }
}

pub fn sanitize_md_filename(raw: &str, fallback_title: &str) -> String {
    let cleaned: String = raw
        .trim()
        .replace(['/', '\\', '\0'], "_")
        .trim_start_matches('.')
        .to_string();
    if cleaned.is_empty() {
        return default_md_filename(fallback_title);
    }
    if cleaned.to_ascii_lowercase().ends_with(".md")
        || cleaned.to_ascii_lowercase().ends_with(".markdown")
    {
        cleaned
    } else {
        format!("{cleaned}.md")
    }
}

pub fn md_notes_dir(data_dir: &Path) -> PathBuf {
    data_dir.join("md_notes")
}

pub fn sanitize_owner_id(owner_id: &str) -> String {
    let cleaned: String = owner_id
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || c == '-' || c == '_' {
                c
            } else {
                '_'
            }
        })
        .collect();
    let trimmed = cleaned.trim_matches('.');
    if trimmed.is_empty() {
        "invalid_owner".to_string()
    } else {
        trimmed.to_string()
    }
}

pub fn md_doc_disk_path(data_dir: &Path, owner_id: &str, file_name: &str, fallback_title: &str) -> PathBuf {
    let safe_owner = sanitize_owner_id(owner_id);
    let name = sanitize_md_filename(file_name, fallback_title);
    md_notes_dir(data_dir).join(safe_owner).join(name)
}

fn fnv1a_step(hash: &mut u64, bytes: &[u8]) {
    for &b in bytes {
        *hash ^= b as u64;
        *hash = hash.wrapping_mul(0x100000001b3);
    }
    *hash ^= 0xff;
    *hash = hash.wrapping_mul(0x100000001b3);
}

fn md_sync_cache() -> &'static Mutex<HashMap<PathBuf, u64>> {
    static CACHE: OnceLock<Mutex<HashMap<PathBuf, u64>>> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

pub fn sync_md_files_to_disk(data_dir: &Path, state: &HotState) {
    let root = md_notes_dir(data_dir);
    let mut active_owners = BTreeMap::<String, (String, String)>::new();
    for b in &state.buckets {
        for t in &b.tasks {
            if t.has_markdown() {
                let safe_owner = sanitize_owner_id(&t.id);
                let name = sanitize_md_filename(&t.md_file_name, &t.title);
                active_owners.insert(safe_owner, (name, t.md_content.clone()));
            }
            for s in &t.subtasks {
                if s.has_markdown() {
                    let safe_owner = sanitize_owner_id(&s.id);
                    let name = sanitize_md_filename(&s.md_file_name, &s.title);
                    active_owners.insert(safe_owner, (name, s.md_content.clone()));
                }
            }
        }
    }

    let mut fp: u64 = 0xcbf29ce484222325;
    for (owner, (name, content)) in &active_owners {
        fnv1a_step(&mut fp, owner.as_bytes());
        fnv1a_step(&mut fp, name.as_bytes());
        fnv1a_step(&mut fp, content.as_bytes());
    }
    if root.exists() || active_owners.is_empty() {
        if let Ok(cache) = md_sync_cache().lock() {
            if cache.get(data_dir) == Some(&fp) {
                return;
            }
        }
    }

    let _ = fs::create_dir_all(&root);
    set_unix_mode(&root, 0o700);
    let root_canon = fs::canonicalize(&root).unwrap_or_else(|_| root.clone());

    if let Ok(entries) = fs::read_dir(&root) {
        for entry in entries.flatten() {
            let path = entry.path();
            if path.is_dir() {
                let owner_name = entry.file_name().to_string_lossy().to_string();
                if !active_owners.contains_key(&owner_name) {
                    let _ = fs::remove_dir_all(&path);
                }
            }
        }
    }

    for (safe_owner, (file_name, content)) in &active_owners {
        let dir = root.join(safe_owner);
        let _ = fs::create_dir_all(&dir);
        set_unix_mode(&dir, 0o700);
        if let Ok(dir_canon) = fs::canonicalize(&dir) {
            if !dir_canon.starts_with(&root_canon) {
                continue;
            }
        }
        let target = dir.join(file_name);
        if let Ok(entries) = fs::read_dir(&dir) {
            for entry in entries.flatten() {
                let p = entry.path();
                let is_md_file = p.is_file()
                    && p.extension()
                        .and_then(|e| e.to_str())
                        .map(|e| e.eq_ignore_ascii_case("md") || e.eq_ignore_ascii_case("markdown"))
                        .unwrap_or(false);
                if is_md_file && p != target {
                    let _ = fs::remove_file(p);
                }
            }
        }
        let needs_write = fs::read_to_string(&target)
            .map(|cur| cur != *content)
            .unwrap_or(true);
        if needs_write {
            let _ = fs::write(&target, content.as_bytes());
        }
        set_unix_mode(&target, 0o600);
    }

    if let Ok(mut cache) = md_sync_cache().lock() {
        cache.insert(data_dir.to_path_buf(), fp);
    }
}

pub fn get_external_md_link(data_dir: &Path, owner_id: &str) -> Option<PathBuf> {
    let raw = get_meta(data_dir, META_LOCAL_MD_LINKS_JSON)?;
    let map: BTreeMap<String, String> = serde_json::from_str(&raw).ok()?;
    map.get(owner_id)
        .map(|s| s.trim())
        .filter(|s| !s.is_empty())
        .map(PathBuf::from)
}

pub fn set_external_md_link(data_dir: &Path, owner_id: &str, path: Option<&Path>) {
    let mut map: BTreeMap<String, String> = get_meta(data_dir, META_LOCAL_MD_LINKS_JSON)
        .and_then(|raw| serde_json::from_str(&raw).ok())
        .unwrap_or_default();
    match path {
        Some(p) => {
            map.insert(owner_id.to_string(), p.to_string_lossy().to_string());
        }
        None => {
            map.remove(owner_id);
        }
    }
    if let Ok(json) = serde_json::to_string(&map) {
        set_meta(data_dir, META_LOCAL_MD_LINKS_JSON, &json);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::models::TaskNote;

    #[test]
    fn sanitize_owner_id_blocks_path_traversal_and_sets_schema_version() {
        let dir = std::env::temp_dir().join(format!("ram_notes_storage_sec_{}", now_ms()));
        let _ = fs::remove_dir_all(&dir);

        assert_eq!(sanitize_owner_id("../../.bashrc"), "_______bashrc");
        let p = md_doc_disk_path(&dir, "../../escape", "../evil.md", "fallback");
        assert!(p.starts_with(md_notes_dir(&dir)));

        let mut st = HotState::default();
        st.buckets[0].tasks.push(TaskNote {
            id: "../../evil_owner".into(),
            title: "Safe".into(),
            take_time_minutes: 10,
            deadline_at_ms: now_ms() + 1000,
            created_at_ms: now_ms(),
            updated_at_ms: now_ms(),
            md_file_name: "../note.md".into(),
            md_content: "# Hello".into(),
            md_updated_at_ms: now_ms(),
            ..Default::default()
        });
        save_state(&dir, &st).unwrap();
        assert!(!dir.join("evil_owner").exists());
        let expected_path = md_doc_disk_path(&dir, "../../evil_owner", "../note.md", "Safe");
        assert!(expected_path.starts_with(md_notes_dir(&dir)));
        assert!(expected_path.exists());

        let conn = open_db(&dir).unwrap();
        let ver: i64 = conn.query_row("PRAGMA user_version", [], |r| r.get(0)).unwrap();
        assert_eq!(ver, SCHEMA_VERSION);

        let _ = fs::remove_dir_all(&dir);
    }
}
