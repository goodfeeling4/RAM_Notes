use crate::crypto::sha256_hex;
pub use crate::models::{default_md_filename, sanitize_md_filename};
use crate::models::{
    now_ms, DeletedBucketTombstone, DeletedSubTaskTombstone, DeletedTaskEntry, HotState,
    PurgedTaskTombstone, PurgedUnlinkedMdTombstone, RunwayTimerState, SubTask, TaskBucket,
    TaskNote, ThemePreference, UnlinkedMdEntry, TIMER_PRESETS_MINUTES,
};
use rusqlite::{params, Connection};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, HashMap};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, OnceLock};
use std::time::UNIX_EPOCH;

pub const DB_FILE: &str = "ram_notes.db";
pub const LEGACY_JSON_FILE: &str = "hot_state.json";
pub const LEGACY_MIGRATED_FILE: &str = "hot_state.json.migrated";
const SCHEMA_VERSION: i64 = 13;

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
            name_updated_at_ms INTEGER NOT NULL DEFAULT 0,
            sort_order INTEGER NOT NULL DEFAULT 0,
            order_updated_at_ms INTEGER NOT NULL DEFAULT 0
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
            sub_notes_visible_updated_at_ms INTEGER NOT NULL DEFAULT 0,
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
        );
        CREATE TABLE IF NOT EXISTS purged_unlinked_md (
            id TEXT PRIMARY KEY,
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
        "ALTER TABLE buckets ADD COLUMN sort_order INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE buckets ADD COLUMN order_updated_at_ms INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE tasks ADD COLUMN title_updated_at_ms INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE tasks ADD COLUMN description_updated_at_ms INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE tasks ADD COLUMN take_time_updated_at_ms INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE tasks ADD COLUMN deadline_updated_at_ms INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE tasks ADD COLUMN bucket_updated_at_ms INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE tasks ADD COLUMN is_important INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE tasks ADD COLUMN important_updated_at_ms INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE tasks ADD COLUMN is_pinned INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE tasks ADD COLUMN pinned_updated_at_ms INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE tasks ADD COLUMN sub_notes_visible_updated_at_ms INTEGER NOT NULL DEFAULT 0",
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

pub fn get_meta_conn(conn: &Connection, key: &str) -> Option<String> {
    conn.query_row(
        "SELECT value FROM app_meta WHERE key = ?1",
        params![key],
        |row| row.get::<_, String>(0),
    )
    .ok()
}

pub fn get_meta(dir: &Path, key: &str) -> Option<String> {
    let conn = open_db(dir).ok()?;
    get_meta_conn(&conn, key)
}

pub fn set_meta(dir: &Path, key: &str, value: &str) {
    if let Ok(conn) = open_db(dir) {
        set_meta_conn(&conn, key, value);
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

pub fn revoke_trusted_peer(dir: &Path, device_id: &str) -> bool {
    let Ok(conn) = open_db(dir) else {
        return false;
    };
    let _ = conn.execute("DELETE FROM trusted_peers WHERE device_id = ?1", params![device_id]);

    let last_peer = get_meta_conn(&conn, "last_sync_peer")
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    let bound_for_last = last_peer
        .as_deref()
        .and_then(|lp| get_meta_conn(&conn, &format!("peer_id_for:{lp}")));

    let _ = conn.execute(
        "DELETE FROM app_meta WHERE key LIKE 'peer_id_for:%' AND value = ?1",
        params![device_id],
    );
    let _ = conn.execute(
        "DELETE FROM app_meta WHERE key = 'last_sync_peer_id' AND value = ?1",
        params![device_id],
    );

    let remaining_peers: i64 = conn
        .query_row("SELECT COUNT(*) FROM trusted_peers", [], |r| r.get(0))
        .unwrap_or(0);
    let should_clear_last_peer = remaining_peers == 0
        || (last_peer.is_some()
            && (bound_for_last.is_none() || bound_for_last.as_deref() == Some(device_id)));
    if should_clear_last_peer {
        let _ = conn.execute("DELETE FROM app_meta WHERE key = 'last_sync_peer'", []);
        return true;
    }
    false
}

pub fn clear_trusted_peers(dir: &Path) {
    if let Ok(conn) = open_db(dir) {
        let _ = conn.execute("DELETE FROM trusted_peers", []);
        let _ = conn.execute("DELETE FROM app_meta WHERE key LIKE 'peer_id_for:%'", []);
        let _ = conn.execute("DELETE FROM app_meta WHERE key = 'last_sync_peer_id'", []);
        let _ = conn.execute("DELETE FROM app_meta WHERE key = 'last_sync_peer'", []);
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
    let expired = state.purge_expired_history(now_ms());
    let disk_ingested = ingest_disk_md_changes(dir, &mut conn, &mut state);
    if expired && !disk_ingested {
        let _ = write_state_conn(&mut conn, &state);
    }
    if disk_ingested {
        sync_md_files_to_disk_conn(dir, Some(&conn), &state);
    }
    state
}

pub fn save_state(dir: &Path, state: &HotState) -> std::io::Result<()> {
    let mut conn = open_db(dir)
        .map_err(|e| std::io::Error::new(std::io::ErrorKind::Other, e.to_string()))?;
    write_state_conn(&mut conn, state)
        .map_err(|e| std::io::Error::new(std::io::ErrorKind::Other, e.to_string()))?;
    sync_md_files_to_disk_conn(dir, Some(&conn), state);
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
                    md_file_name, md_content, md_updated_at_ms,
                    sub_notes_visible_updated_at_ms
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
                    sub_notes_visible_updated_at_ms: r.get(22)?,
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
            "SELECT id, name, created_at_ms, updated_at_ms, name_updated_at_ms, sort_order, order_updated_at_ms FROM buckets ORDER BY rowid ASC",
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
                sort_order: r.get(5)?,
                order_updated_at_ms: r.get(6)?,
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

    let mut unlinked_md_history = Vec::new();
    {
        let mut stmt = conn.prepare(
            "SELECT id, file_name, content, bucket_id, bucket_name, task_id, task_title,
                    subtask_id, subtask_title, is_pinned, pinned_updated_at_ms, unlinked_at_ms
             FROM unlinked_md_history
             ORDER BY unlinked_at_ms DESC, id ASC",
        )?;
        let rows = stmt.query_map([], |r| {
            Ok(UnlinkedMdEntry {
                id: r.get(0)?,
                file_name: r.get(1)?,
                content: r.get(2)?,
                bucket_id: r.get(3)?,
                bucket_name: r.get(4)?,
                task_id: r.get(5)?,
                task_title: r.get(6)?,
                subtask_id: r.get(7)?,
                subtask_title: r.get(8)?,
                is_pinned: r.get::<_, i64>(9)? != 0,
                pinned_updated_at_ms: r.get(10)?,
                unlinked_at_ms: r.get(11)?,
            })
        })?;
        for row in rows.flatten() {
            unlinked_md_history.push(row);
        }
    }

    let mut purged_unlinked_md = Vec::new();
    {
        let mut stmt = conn.prepare("SELECT id, purged_at_ms FROM purged_unlinked_md")?;
        let rows = stmt.query_map([], |r| {
            Ok(PurgedUnlinkedMdTombstone {
                id: r.get(0)?,
                purged_at_ms: r.get(1)?,
            })
        })?;
        for row in rows.flatten() {
            purged_unlinked_md.push(row);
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
        unlinked_md_history,
        purged_unlinked_md,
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
    tx.execute("DELETE FROM unlinked_md_history", [])?;
    tx.execute("DELETE FROM purged_unlinked_md", [])?;

    for b in &state.buckets {
        tx.execute(
            "INSERT INTO buckets(id, name, created_at_ms, updated_at_ms, name_updated_at_ms, sort_order, order_updated_at_ms) VALUES(?1, ?2, ?3, ?4, ?5, ?6, ?7)",
            params![b.id, b.name, b.created_at_ms, b.updated_at_ms, b.name_updated_at_ms, b.sort_order, b.order_updated_at_ms],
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
                    md_file_name, md_content, md_updated_at_ms,
                    sub_notes_visible_updated_at_ms
                 ) VALUES(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15, ?16, ?17, ?18, ?19, ?20, ?21, ?22, ?23)",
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
                    t.md_updated_at_ms,
                    t.sub_notes_visible_updated_at_ms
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

    for u in &state.unlinked_md_history {
        tx.execute(
            "INSERT OR REPLACE INTO unlinked_md_history(
                id, file_name, content, bucket_id, bucket_name, task_id, task_title,
                subtask_id, subtask_title, is_pinned, pinned_updated_at_ms, unlinked_at_ms
             ) VALUES(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12)",
            params![
                u.id,
                u.file_name,
                u.content,
                u.bucket_id,
                u.bucket_name,
                u.task_id,
                u.task_title,
                u.subtask_id,
                u.subtask_title,
                if u.is_pinned { 1 } else { 0 },
                u.pinned_updated_at_ms,
                u.unlinked_at_ms,
            ],
        )?;
    }

    for pu in &state.purged_unlinked_md {
        tx.execute(
            "INSERT OR REPLACE INTO purged_unlinked_md(id, purged_at_ms) VALUES(?1, ?2)",
            params![pu.id, pu.purged_at_ms],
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
const META_MD_DISK_SYNC_JSON: &str = "md_disk_sync_meta_json";
const MAX_DISK_MD_BYTES: u64 = 4 * 1024 * 1024;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
struct MdDiskRecord {
    file_name: String,
    content_sha256: String,
    mtime_ms: i64,
}

fn set_meta_conn(conn: &Connection, key: &str, value: &str) {
    let _ = conn.execute(
        "INSERT INTO app_meta(key, value) VALUES(?1, ?2)
         ON CONFLICT(key) DO UPDATE SET value = excluded.value
         WHERE app_meta.value != excluded.value",
        params![key, value],
    );
}

fn read_external_links_conn(conn: &Connection) -> BTreeMap<String, String> {
    get_meta_conn(conn, META_LOCAL_MD_LINKS_JSON)
        .and_then(|raw| serde_json::from_str(&raw).ok())
        .unwrap_or_default()
}

fn read_md_disk_records(conn: &Connection) -> BTreeMap<String, MdDiskRecord> {
    get_meta_conn(conn, META_MD_DISK_SYNC_JSON)
        .and_then(|raw| serde_json::from_str(&raw).ok())
        .unwrap_or_default()
}

fn write_md_disk_records(conn: &Connection, records: &BTreeMap<String, MdDiskRecord>) {
    if let Ok(json) = serde_json::to_string(records) {
        set_meta_conn(conn, META_MD_DISK_SYNC_JSON, &json);
    }
}

fn file_mtime_ms(path: &Path) -> i64 {
    fs::metadata(path)
        .and_then(|m| m.modified())
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

fn is_md_filename(path: &Path) -> bool {
    path.extension()
        .and_then(|e| e.to_str())
        .map(|e| e.eq_ignore_ascii_case("md") || e.eq_ignore_ascii_case("markdown"))
        .unwrap_or(false)
}

fn find_newest_md_in_dir(dir: &Path, root_canon: &Path) -> Option<(String, PathBuf, i64)> {
    let dir_canon = fs::canonicalize(dir).ok()?;
    if !dir_canon.starts_with(root_canon) {
        return None;
    }
    let entries = fs::read_dir(&dir_canon).ok()?;
    let mut best: Option<(i64, String, PathBuf)> = None;
    for entry in entries.flatten() {
        let p = entry.path();
        if !is_md_filename(&p) {
            continue;
        }
        let Ok(p_canon) = fs::canonicalize(&p) else {
            continue;
        };
        if !p_canon.starts_with(&dir_canon) {
            continue;
        }
        let Ok(meta) = fs::metadata(&p_canon) else {
            continue;
        };
        if !meta.is_file() || meta.len() > MAX_DISK_MD_BYTES {
            continue;
        }
        let mtime = meta
            .modified()
            .ok()
            .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
            .map(|d| d.as_millis() as i64)
            .unwrap_or(0);
        let name = entry.file_name().to_string_lossy().to_string();
        let replace = match &best {
            None => true,
            Some((best_mtime, best_name, _)) => mtime > *best_mtime || (mtime == *best_mtime && name > *best_name),
        };
        if replace {
            best = Some((mtime, name, p_canon));
        }
    }
    best.map(|(mtime, name, path)| (name, path, mtime))
}

/// Lightweight metadata-only fingerprint of `<data_dir>/md_notes` and linked external `.md` files.
pub fn disk_md_fingerprint(data_dir: &Path) -> u64 {
    let raw_links = get_meta(data_dir, META_LOCAL_MD_LINKS_JSON);
    disk_md_fingerprint_with_links(data_dir, raw_links.as_deref())
}

pub fn disk_md_fingerprint_conn(conn: &Connection, data_dir: &Path) -> u64 {
    let raw_links = get_meta_conn(conn, META_LOCAL_MD_LINKS_JSON);
    disk_md_fingerprint_with_links(data_dir, raw_links.as_deref())
}

fn disk_md_fingerprint_with_links(data_dir: &Path, raw_links: Option<&str>) -> u64 {
    let mut fp: u64 = 0xcbf29ce484222325;
    let root = md_notes_dir(data_dir);
    if root.exists() {
        if let Ok(owners) = fs::read_dir(&root) {
            let mut owner_entries: Vec<(String, PathBuf)> = owners
                .flatten()
                .filter_map(|e| {
                    let p = e.path();
                    if p.is_dir() {
                        Some((e.file_name().to_string_lossy().to_string(), p))
                    } else {
                        None
                    }
                })
                .collect();
            owner_entries.sort_by(|a, b| a.0.cmp(&b.0));
            for (owner_name, owner_dir) in owner_entries {
                if let Ok(files) = fs::read_dir(&owner_dir) {
                    let mut file_entries: Vec<(String, PathBuf)> = files
                        .flatten()
                        .filter_map(|e| {
                            let p = e.path();
                            if p.is_file() && is_md_filename(&p) {
                                Some((e.file_name().to_string_lossy().to_string(), p))
                            } else {
                                None
                            }
                        })
                        .collect();
                    file_entries.sort_by(|a, b| a.0.cmp(&b.0));
                    for (fname, fpath) in file_entries {
                        if let Ok(meta) = fs::metadata(&fpath) {
                            let mtime = meta
                                .modified()
                                .ok()
                                .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                                .map(|d| d.as_millis() as u64)
                                .unwrap_or(0);
                            fnv1a_step(&mut fp, owner_name.as_bytes());
                            fnv1a_step(&mut fp, fname.as_bytes());
                            fnv1a_step(&mut fp, &meta.len().to_le_bytes());
                            fnv1a_step(&mut fp, &mtime.to_le_bytes());
                        }
                    }
                }
            }
        }
    }
    if let Some(raw_links) = raw_links {
        if let Ok(links) = serde_json::from_str::<BTreeMap<String, String>>(raw_links) {
            for (owner_id, path_str) in links {
                let p = Path::new(path_str.trim());
                if let Ok(meta) = fs::metadata(p) {
                    if meta.is_file() {
                        let mtime = meta
                            .modified()
                            .ok()
                            .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                            .map(|d| d.as_millis() as u64)
                            .unwrap_or(0);
                        fnv1a_step(&mut fp, owner_id.as_bytes());
                        fnv1a_step(&mut fp, path_str.as_bytes());
                        fnv1a_step(&mut fp, &meta.len().to_le_bytes());
                        fnv1a_step(&mut fp, &mtime.to_le_bytes());
                    }
                }
            }
        }
    }
    fp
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

fn invalidate_md_sync_cache(data_dir: &Path) {
    if let Ok(mut cache) = md_sync_cache().lock() {
        cache.remove(data_dir);
    }
}

struct MdOwnerMut<'a> {
    owner_id: String,
    owner_title: String,
    md_file_name: &'a mut String,
    md_content: &'a mut String,
    md_updated_at_ms: &'a mut i64,
    updated_at_ms: &'a mut i64,
}

fn ingest_owner_md_from_disk(
    owner: MdOwnerMut<'_>,
    root: &Path,
    root_canon: &Path,
    ext_links: &mut BTreeMap<String, String>,
    ext_links_changed: &mut bool,
    records: &mut BTreeMap<String, MdDiskRecord>,
    records_changed: &mut bool,
) -> Option<i64> {
    let safe_owner = sanitize_owner_id(&owner.owner_id);
    let cur_has_md =
        !owner.md_content.trim().is_empty() || !owner.md_file_name.trim().is_empty();
    let cur_sanitized = if cur_has_md {
        sanitize_md_filename(owner.md_file_name, &owner.owner_title)
    } else {
        String::new()
    };

    let ext_candidate: Option<(String, PathBuf, i64)> = ext_links
        .get(&owner.owner_id)
        .map(|s| PathBuf::from(s.trim()))
        .and_then(|p| {
            let meta = fs::metadata(&p).ok()?;
            if !meta.is_file() || meta.len() > MAX_DISK_MD_BYTES {
                return None;
            }
            let mtime = file_mtime_ms(&p);
            let fname = p
                .file_name()
                .map(|n| n.to_string_lossy().to_string())
                .filter(|n| !n.trim().is_empty())
                .unwrap_or_else(|| {
                    if cur_has_md {
                        cur_sanitized.clone()
                    } else {
                        default_md_filename(&owner.owner_title)
                    }
                });
            Some((sanitize_md_filename(&fname, &owner.owner_title), p, mtime))
        });

    let local_dir = root.join(&safe_owner);
    let local_candidate = if local_dir.exists() && root.exists() {
        find_newest_md_in_dir(&local_dir, root_canon).map(|(fname, p, mtime)| {
            (sanitize_md_filename(&fname, &owner.owner_title), p, mtime)
        })
    } else {
        None
    };

    // If item was explicitly unlinked more recently than an old external link file, clear stale link.
    if !cur_has_md && *owner.md_updated_at_ms > 0 {
        if let Some((_, _, ext_mtime)) = &ext_candidate {
            if *owner.md_updated_at_ms >= *ext_mtime {
                ext_links.remove(&owner.owner_id);
                *ext_links_changed = true;
            }
        }
    }

    let prev_rec = records.get(&owner.owner_id).cloned();

    // Evaluate candidates (external link vs local md_notes mirror), picking one that changed on disk.
    let mut candidates: Vec<(bool, String, PathBuf, i64)> = Vec::with_capacity(2);
    if let Some((fname, path, mtime)) = ext_candidate {
        if ext_links.contains_key(&owner.owner_id) {
            candidates.push((true, fname, path, mtime));
        }
    }
    if let Some((fname, path, mtime)) = local_candidate {
        candidates.push((false, fname, path, mtime));
    }

    let mut chosen: Option<(String, String, String, i64)> = None;
    for (is_external, cand_name, cand_path, cand_mtime) in candidates {
        let Ok(disk_content) = fs::read_to_string(&cand_path) else {
            continue;
        };
        let disk_sha = sha256_hex(disk_content.as_bytes());
        let matches_sqlite = if is_external {
            cur_has_md && disk_content == *owner.md_content
        } else {
            cur_has_md && disk_content == *owner.md_content && cand_name == cur_sanitized
        };
        if matches_sqlite {
            if !is_external {
                let needs_rec_update = prev_rec
                    .as_ref()
                    .map(|r| r.content_sha256 != disk_sha || r.file_name != cand_name)
                    .unwrap_or(true);
                if needs_rec_update {
                    records.insert(
                        owner.owner_id.clone(),
                        MdDiskRecord {
                            file_name: cand_name,
                            content_sha256: disk_sha,
                            mtime_ms: cand_mtime,
                        },
                    );
                    *records_changed = true;
                }
            }
            continue;
        }

        let disk_edited = match &prev_rec {
            Some(rec) => {
                if is_external {
                    disk_sha != rec.content_sha256
                } else {
                    disk_sha != rec.content_sha256 || cand_name != rec.file_name
                }
            }
            None => !cur_has_md || *owner.md_updated_at_ms == 0 || cand_mtime > *owner.md_updated_at_ms,
        };
        if !disk_edited {
            continue;
        }
        if !cur_has_md && *owner.md_updated_at_ms > 0 && cand_mtime <= *owner.md_updated_at_ms {
            continue;
        }

        let resolved_name = if is_external && cur_has_md {
            cur_sanitized.clone()
        } else {
            cand_name
        };
        let replace = match &chosen {
            None => true,
            Some((_, _, _, best_mtime)) => cand_mtime > *best_mtime,
        };
        if replace {
            chosen = Some((resolved_name, disk_content, disk_sha, cand_mtime));
        }
    }

    let (new_name, new_content, new_sha, new_mtime) = chosen?;
    let ts = new_mtime
        .max(owner.md_updated_at_ms.saturating_add(1))
        .max(1);
    *owner.md_file_name = new_name.clone();
    *owner.md_content = new_content;
    *owner.md_updated_at_ms = ts;
    *owner.updated_at_ms = (*owner.updated_at_ms).max(ts);
    records.insert(
        owner.owner_id,
        MdDiskRecord {
            file_name: new_name,
            content_sha256: new_sha,
            mtime_ms: new_mtime,
        },
    );
    *records_changed = true;
    Some(ts)
}

fn ingest_disk_md_changes(dir: &Path, conn: &mut Connection, state: &mut HotState) -> bool {
    let root = md_notes_dir(dir);
    let mut ext_links = read_external_links_conn(conn);
    if !root.exists() && ext_links.is_empty() {
        return false;
    }
    let root_canon = if root.exists() {
        fs::canonicalize(&root).unwrap_or_else(|_| root.clone())
    } else {
        root.clone()
    };

    let mut records = read_md_disk_records(conn);
    let mut records_changed = false;
    let mut ext_links_changed = false;
    let mut state_changed = false;
    let mut touched_buckets = Vec::<String>::new();

    for bucket in &mut state.buckets {
        let mut bucket_ts: Option<i64> = None;
        for task in &mut bucket.tasks {
            if let Some(ts) = ingest_owner_md_from_disk(
                MdOwnerMut {
                    owner_id: task.id.clone(),
                    owner_title: task.title.clone(),
                    md_file_name: &mut task.md_file_name,
                    md_content: &mut task.md_content,
                    md_updated_at_ms: &mut task.md_updated_at_ms,
                    updated_at_ms: &mut task.updated_at_ms,
                },
                &root,
                &root_canon,
                &mut ext_links,
                &mut ext_links_changed,
                &mut records,
                &mut records_changed,
            ) {
                state_changed = true;
                bucket_ts = Some(bucket_ts.map_or(ts, |b| b.max(ts)));
            }
            for sub in &mut task.subtasks {
                if let Some(ts) = ingest_owner_md_from_disk(
                    MdOwnerMut {
                        owner_id: sub.id.clone(),
                        owner_title: sub.title.clone(),
                        md_file_name: &mut sub.md_file_name,
                        md_content: &mut sub.md_content,
                        md_updated_at_ms: &mut sub.md_updated_at_ms,
                        updated_at_ms: &mut sub.updated_at_ms,
                    },
                    &root,
                    &root_canon,
                    &mut ext_links,
                    &mut ext_links_changed,
                    &mut records,
                    &mut records_changed,
                ) {
                    state_changed = true;
                    task.updated_at_ms = task.updated_at_ms.max(ts);
                    bucket_ts = Some(bucket_ts.map_or(ts, |b| b.max(ts)));
                }
            }
        }
        if let Some(ts) = bucket_ts {
            bucket.updated_at_ms = bucket.updated_at_ms.max(ts);
            touched_buckets.push(bucket.id.clone());
        }
    }

    if !touched_buckets.is_empty() {
        state
            .deleted_buckets
            .retain(|db| !touched_buckets.iter().any(|bid| bid == &db.id));
    }

    if state_changed {
        invalidate_md_sync_cache(dir);
        let _ = write_state_conn(conn, state);
    }
    if ext_links_changed {
        if let Ok(json) = serde_json::to_string(&ext_links) {
            set_meta_conn(conn, META_LOCAL_MD_LINKS_JSON, &json);
        }
    }
    if records_changed {
        write_md_disk_records(conn, &records);
    }
    state_changed
}

#[allow(dead_code)]
pub fn sync_md_files_to_disk(data_dir: &Path, state: &HotState) {
    let conn = open_db(data_dir).ok();
    sync_md_files_to_disk_conn(data_dir, conn.as_ref(), state);
}

fn sync_md_files_to_disk_conn(data_dir: &Path, conn: Option<&Connection>, state: &HotState) {
    let root = md_notes_dir(data_dir);
    let mut active_owners = BTreeMap::<String, (String, String, String)>::new();
    for b in &state.buckets {
        for t in &b.tasks {
            if t.has_markdown() {
                let safe_owner = sanitize_owner_id(&t.id);
                let name = sanitize_md_filename(&t.md_file_name, &t.title);
                active_owners.insert(safe_owner, (t.id.clone(), name, t.md_content.clone()));
            }
            for s in &t.subtasks {
                if s.has_markdown() {
                    let safe_owner = sanitize_owner_id(&s.id);
                    let name = sanitize_md_filename(&s.md_file_name, &s.title);
                    active_owners.insert(safe_owner, (s.id.clone(), name, s.md_content.clone()));
                }
            }
        }
    }

    let mut fp: u64 = 0xcbf29ce484222325;
    for (safe_owner, (_, name, content)) in &active_owners {
        fnv1a_step(&mut fp, safe_owner.as_bytes());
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

    let ext_links = conn.map(read_external_links_conn).unwrap_or_default();
    let mut records = conn.map(read_md_disk_records).unwrap_or_default();
    let mut next_records = BTreeMap::<String, MdDiskRecord>::new();

    for (safe_owner, (raw_owner_id, file_name, content)) in &active_owners {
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
                if p.is_file() && is_md_filename(&p) && p != target {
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

        if let Some(ext_path_str) = ext_links.get(raw_owner_id) {
            let ext_path = Path::new(ext_path_str.trim());
            if ext_path.is_file() {
                let ext_needs_write = fs::read_to_string(ext_path)
                    .map(|cur| cur != *content)
                    .unwrap_or(false);
                if ext_needs_write {
                    let _ = fs::write(ext_path, content.as_bytes());
                }
            }
        }

        next_records.insert(
            raw_owner_id.clone(),
            MdDiskRecord {
                file_name: file_name.clone(),
                content_sha256: sha256_hex(content.as_bytes()),
                mtime_ms: file_mtime_ms(&target),
            },
        );
    }

    if let Some(c) = conn {
        if next_records != records {
            records = next_records;
            write_md_disk_records(c, &records);
        }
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

    #[test]
    fn disk_md_edits_and_new_files_ingest_into_sqlite_and_survive_remote_merge() {
        let dir = std::env::temp_dir().join(format!("ram_notes_disk_md_sync_{}", now_ms()));
        let _ = fs::remove_dir_all(&dir);

        let ts = now_ms() - 60_000;
        let mut st = HotState::default();
        st.buckets[0].tasks.push(TaskNote {
            id: "task_1".into(),
            title: "Task One".into(),
            take_time_minutes: 25,
            deadline_at_ms: ts + 86_400_000,
            created_at_ms: ts,
            updated_at_ms: ts,
            subtasks: vec![SubTask {
                id: "sub_1".into(),
                title: "Sub One".into(),
                take_time_minutes: 10,
                done: false,
                created_at_ms: ts,
                updated_at_ms: ts,
                md_file_name: "sub.md".into(),
                md_content: "# Initial Sub".into(),
                md_updated_at_ms: ts,
                ..Default::default()
            }],
            ..Default::default()
        });
        save_state(&dir, &st).unwrap();
        let fp_before = disk_md_fingerprint(&dir);

        // 1) Drop a brand-new .md file into md_notes/task_1/ and edit + rename sub_1's .md file
        let task_dir = md_notes_dir(&dir).join("task_1");
        fs::create_dir_all(&task_dir).unwrap();
        fs::write(task_dir.join("spec.md"), "# From Linux Disk\n\n- [ ] Item").unwrap();

        let sub_dir = md_notes_dir(&dir).join("sub_1");
        fs::remove_file(sub_dir.join("sub.md")).unwrap();
        fs::write(sub_dir.join("renamed-sub.md"), "# Edited Sub on Disk").unwrap();

        assert_ne!(disk_md_fingerprint(&dir), fp_before);

        let reloaded = load_state(&dir);
        let t = &reloaded.buckets[0].tasks[0];
        assert_eq!(t.md_file_name, "spec.md");
        assert_eq!(t.md_content, "# From Linux Disk\n\n- [ ] Item");
        assert!(t.md_updated_at_ms > 0);
        assert_eq!(t.subtasks[0].md_file_name, "renamed-sub.md");
        assert_eq!(t.subtasks[0].md_content, "# Edited Sub on Disk");
        assert!(t.subtasks[0].md_updated_at_ms > ts);

        // 2) External linked .md file edits ingest on load_state and update on save_state
        let ext_file = dir.join("external_note.md");
        fs::write(&ext_file, "# External Linked Content").unwrap();
        set_external_md_link(&dir, "task_1", Some(&ext_file));
        let after_ext = load_state(&dir);
        assert_eq!(after_ext.buckets[0].tasks[0].md_file_name, "spec.md");
        assert_eq!(after_ext.buckets[0].tasks[0].md_content, "# External Linked Content");

        // 3) Newer remote update saved via save_state overwrites both md_notes and ext_file
        let mut newer = after_ext.clone();
        let remote_ts = newer.buckets[0].tasks[0].md_updated_at_ms + 50_000;
        newer.update_task_markdown(
            TaskBucket::DEFAULT_ID,
            "task_1",
            "from-android.md".into(),
            "# From Android Sync".into(),
            remote_ts,
        );
        save_state(&dir, &newer).unwrap();
        let after_remote = load_state(&dir);
        assert_eq!(after_remote.buckets[0].tasks[0].md_file_name, "from-android.md");
        assert_eq!(after_remote.buckets[0].tasks[0].md_content, "# From Android Sync");
        assert_eq!(fs::read_to_string(&ext_file).unwrap(), "# From Android Sync");

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn sqlite_roundtrip_persists_unlinked_md_history_and_tombstones() {
        let dir = std::env::temp_dir().join(format!("ram_notes_unlinked_md_{}", now_ms()));
        let _ = fs::remove_dir_all(&dir);
        let ts = now_ms();
        let mut st = HotState::default();
        st.buckets[0].tasks.push(TaskNote {
            id: "task_u".into(),
            title: "Doc Task".into(),
            description: String::new(),
            take_time_minutes: 25,
            manual_take_time: false,
            deadline_at_ms: ts + 86_400_000,
            created_at_ms: ts,
            updated_at_ms: ts,
            md_file_name: "guide.md".into(),
            md_content: "# Guide\n\nBody".into(),
            md_updated_at_ms: ts,
            ..Default::default()
        });
        assert!(st.update_task_markdown(
            TaskBucket::DEFAULT_ID,
            "task_u",
            String::new(),
            String::new(),
            ts + 100
        ));
        let u_id = st.unlinked_md_history[0].id.clone();
        assert!(st.toggle_unlinked_md_pinned(&u_id, ts + 200));
        st.purged_unlinked_md.push(PurgedUnlinkedMdTombstone {
            id: "old_purged_umd".into(),
            purged_at_ms: ts + 300,
        });

        save_state(&dir, &st).unwrap();
        let loaded = load_state(&dir);
        assert_eq!(loaded.unlinked_md_history.len(), 1);
        assert_eq!(loaded.unlinked_md_history[0].id, u_id);
        assert_eq!(loaded.unlinked_md_history[0].file_name, "guide.md");
        assert_eq!(loaded.unlinked_md_history[0].content, "# Guide\n\nBody");
        assert!(loaded.unlinked_md_history[0].is_pinned);
        assert_eq!(loaded.purged_unlinked_md.len(), 1);
        assert_eq!(loaded.purged_unlinked_md[0].id, "old_purged_umd");

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn set_meta_skips_redundant_writes_and_revoke_cleans_bindings() {
        let dir = std::env::temp_dir().join(format!("ram_notes_meta_revoke_{}", now_ms()));
        let _ = fs::remove_dir_all(&dir);

        let conn_watch = open_db(&dir).unwrap();
        set_meta(&dir, "last_sync_peer", "192.168.1.2:47474");
        let ver_after_first = query_data_version(&conn_watch);
        // Writing identical value must not bump SQLite data_version
        set_meta(&dir, "last_sync_peer", "192.168.1.2:47474");
        assert_eq!(query_data_version(&conn_watch), ver_after_first);

        upsert_trusted_peer(
            &dir,
            &TrustedPeer {
                device_id: "peer_1".into(),
                label: "Phone".into(),
                public_key_b64: "pk".into(),
                shared_key_b64: "sk".into(),
                paired_at_ms: 1000,
            },
        );
        set_meta(&dir, "last_sync_peer_id", "peer_1");
        set_meta(&dir, "peer_id_for:192.168.1.2:47474", "peer_1");

        assert!(revoke_trusted_peer(&dir, "peer_1"));
        assert!(list_trusted_peers(&dir).is_empty());
        assert!(get_meta(&dir, "last_sync_peer").is_none());
        assert!(get_meta(&dir, "last_sync_peer_id").is_none());
        assert!(get_meta(&dir, "peer_id_for:192.168.1.2:47474").is_none());

        let _ = fs::remove_dir_all(&dir);
    }
}
