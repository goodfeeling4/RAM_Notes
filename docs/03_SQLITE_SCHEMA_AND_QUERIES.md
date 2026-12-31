# 03 — SQLite Schema & Queries (`ram_notes.db`)

Shared by **Linux** (`rusqlite`, `SCHEMA_VERSION = 13`) and **Android** (`SQLiteOpenHelper`, `DB_VERSION = 13`).

## 1. Pragmas
```sql
PRAGMA journal_mode=WAL;
PRAGMA synchronous=NORMAL;
PRAGMA busy_timeout=5000;
PRAGMA foreign_keys=ON;
```
- Cross-process change polling (Linux GUI / `tbar` / daemon): `PRAGMA data_version;`
- Manual WAL compaction: `PRAGMA wal_checkpoint(TRUNCATE);`

## 2. Schema (`user_version = 13`)
```sql
CREATE TABLE IF NOT EXISTS buckets (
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
    take_time_minutes INTEGER NOT NULL DEFAULT 0,
    manual_take_time INTEGER NOT NULL DEFAULT 0,
    deadline_at_ms INTEGER NOT NULL DEFAULT 0,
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
    take_time_minutes INTEGER NOT NULL DEFAULT 0,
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
);
```

## 3. Core Queries
- **Load state:** `SELECT` all rows from `buckets` (`ORDER BY sort_order ASC, rowid ASC`), `tasks`, `subtasks`, `deleted_subtasks`, `deleted_history` (`ORDER BY deleted_at_ms DESC`), `deleted_buckets`, `purged_tasks`, `unlinked_md_history`, `purged_unlinked_md`, and `app_meta`.
- **Save state:** Single transaction replacing `subtasks`, `tasks`, `buckets`, `deleted_subtasks`, `deleted_history`, `deleted_buckets`, `purged_tasks`, `unlinked_md_history`, `purged_unlinked_md`, and upserting `app_meta` keys (`version`, `theme`, `timer_json`, `timer_freq_json`, `widget_bindings_json`, `tbar_enabled`, `last_sync_peer`, `last_sync_peer_id`, `pairing_token`, `pairing_expires_ms`, `ecdh_priv_b64`, `ecdh_pub_b64`).
- **Nonce Replay Guard (`seen_nonces`):** Prunes rows where `expires_at_ms < now_ms`, then inserts new nonce (`PRIMARY KEY` conflict rejects replay).
- **Peers (`trusted_peers`):** Lookup by `device_id`, upsert on pairing, `DELETE` on unpair / key regeneration.
