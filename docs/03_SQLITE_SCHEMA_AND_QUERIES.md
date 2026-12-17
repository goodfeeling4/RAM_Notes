# 03 — SQLite Schema & Queries (`ram_notes.db`)

Both **Linux** (`~/.local/share/ram-notes/ram_notes.db`, via `rusqlite` + system `libsqlite3`) and **Android** (`/data/data/com.ramnotes.ram_notes/databases/ram_notes.db`, via `SQLiteOpenHelper`) share the exact same SQLite schema and WAL concurrency configuration.

---

## 1. Connection Pragmas

```sql
PRAGMA journal_mode=WAL;
PRAGMA synchronous=NORMAL;
PRAGMA busy_timeout=5000;
PRAGMA foreign_keys=ON;
```

Used by the Linux GUI and background daemon to detect cross-process writes at ~0% idle CPU:

```sql
PRAGMA data_version;
```

Manual WAL checkpoint (when compacting `ram_notes.db-wal` into `ram_notes.db`):

```sql
PRAGMA wal_checkpoint(TRUNCATE);
```

---

## 2. Schema & Migrations

```sql
CREATE TABLE IF NOT EXISTS buckets (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    created_at_ms INTEGER NOT NULL DEFAULT 0,
    updated_at_ms INTEGER NOT NULL DEFAULT 0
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
    is_sub_notes_visible INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS subtasks (
    id TEXT PRIMARY KEY,
    task_id TEXT NOT NULL,
    title TEXT NOT NULL,
    take_time_minutes INTEGER NOT NULL DEFAULT 10,
    done INTEGER NOT NULL DEFAULT 0,
    created_at_ms INTEGER NOT NULL DEFAULT 0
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

CREATE TABLE IF NOT EXISTS app_meta (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
```

### Schema Upgrade Statements

```sql
ALTER TABLE buckets ADD COLUMN updated_at_ms INTEGER NOT NULL DEFAULT 0;
ALTER TABLE trusted_peers ADD COLUMN shared_key_b64 TEXT NOT NULL DEFAULT '';
```

---

## 3. Read Queries

```sql
-- Check if any buckets exist (used during initial setup / legacy check)
SELECT COUNT(*) FROM buckets;

-- Load all buckets in insertion order
SELECT id, name, created_at_ms, updated_at_ms
FROM buckets
ORDER BY rowid ASC;

-- Load all active tasks
SELECT id, bucket_id, title, description, take_time_minutes, manual_take_time,
       deadline_at_ms, created_at_ms, updated_at_ms, is_sub_notes_visible
FROM tasks;

-- Load all subtasks
SELECT id, task_id, title, take_time_minutes, done, created_at_ms
FROM subtasks;

-- Load 30-day deleted task history (newest first)
SELECT bucket_id, bucket_name, task_json, deleted_at_ms
FROM deleted_history
ORDER BY deleted_at_ms DESC;

-- Load deleted bucket & purged task tombstones (for sync merge)
SELECT id, deleted_at_ms FROM deleted_buckets;
SELECT task_id, purged_at_ms FROM purged_tasks;

-- Load all app metadata
SELECT key, value FROM app_meta;

-- Read a single metadata key (e.g. last_sync_peer, pairing_token, ecdh_priv_b64)
SELECT value FROM app_meta WHERE key = ?1;
```

---

## 4. Transactional State Write Queries

Executed inside a single `BEGIN TRANSACTION ... COMMIT` whenever state is saved:

```sql
DELETE FROM subtasks;
DELETE FROM tasks;
DELETE FROM buckets;
DELETE FROM deleted_history;
DELETE FROM deleted_buckets;
DELETE FROM purged_tasks;

INSERT INTO buckets(id, name, created_at_ms, updated_at_ms)
VALUES(?1, ?2, ?3, ?4);

INSERT INTO tasks(
    id, bucket_id, title, description, take_time_minutes, manual_take_time,
    deadline_at_ms, created_at_ms, updated_at_ms, is_sub_notes_visible
) VALUES(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10);

INSERT INTO subtasks(id, task_id, title, take_time_minutes, done, created_at_ms)
VALUES(?1, ?2, ?3, ?4, ?5, ?6);

INSERT OR REPLACE INTO deleted_history(
    task_id, bucket_id, bucket_name, task_json, deleted_at_ms
) VALUES(?1, ?2, ?3, ?4, ?5);

INSERT OR REPLACE INTO deleted_buckets(id, deleted_at_ms)
VALUES(?1, ?2);

INSERT OR REPLACE INTO purged_tasks(task_id, purged_at_ms)
VALUES(?1, ?2);
```

---

## 5. Metadata (`app_meta`) Queries

```sql
INSERT INTO app_meta(key, value) VALUES(?1, ?2)
ON CONFLICT(key) DO UPDATE SET value = excluded.value;

DELETE FROM app_meta WHERE key = ?1;
```

Common `app_meta` keys: `version`, `theme`, `timer_json`, `widget_bindings_json`, `last_sync_peer`, `last_sync_peer_id`, `pairing_token`, `pairing_expires_ms`, `ecdh_priv_b64`, `ecdh_pub_b64`.

---

## 6. Trusted Peer (`trusted_peers`) Queries

```sql
-- List all paired devices (newest first)
SELECT device_id, label, public_key_b64, shared_key_b64, paired_at_ms
FROM trusted_peers
ORDER BY paired_at_ms DESC;

-- Lookup pinned ECDSA public key and ECDH AES-256-GCM shared key for a peer
SELECT public_key_b64, shared_key_b64
FROM trusted_peers
WHERE device_id = ?1;

-- Pair or update a trusted peer
INSERT INTO trusted_peers(device_id, label, public_key_b64, shared_key_b64, paired_at_ms)
VALUES(?1, ?2, ?3, ?4, ?5)
ON CONFLICT(device_id) DO UPDATE SET
  label = excluded.label,
  public_key_b64 = excluded.public_key_b64,
  shared_key_b64 = excluded.shared_key_b64,
  paired_at_ms = excluded.paired_at_ms;

-- Revoke / unpair a device
DELETE FROM trusted_peers WHERE device_id = ?1;
```

---

## 7. General `sqlite3` Reference Book

### CLI Quick Commands
```bash
sqlite3 my_database.db        # Open or create database
```
```sql
.help                         -- List all dot-commands
.tables                       -- List all tables
.schema table_name            -- Show CREATE statement for a table
.headers on                   -- Print column names in output
.mode box                     -- Pretty-print results (or: column, csv, json, line)
.dump                         -- Export entire database as SQL
.read script.sql              -- Execute SQL file
.backup backup.db             -- Safe online backup (even in WAL mode)
.quit                         -- Exit CLI
```

### Data Types & Constraints
- **Storage classes:** `NULL`, `INTEGER` (up to 64-bit signed), `REAL` (64-bit float), `TEXT` (UTF-8), `BLOB` (raw bytes).
- **Common constraints:** `PRIMARY KEY`, `NOT NULL`, `UNIQUE`, `DEFAULT <val>`, `CHECK (...)`, `REFERENCES other_table(col) ON DELETE CASCADE`.

### CRUD & Upsert
```sql
-- Create table & index
CREATE TABLE IF NOT EXISTS users (
    id INTEGER PRIMARY KEY,
    email TEXT NOT NULL UNIQUE,
    name TEXT NOT NULL,
    created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_users_name ON users(name);

-- Insert & Upsert (insert or update on conflict)
INSERT INTO users(email, name, created_at)
VALUES('a@example.com', 'Alice', 1700000000)
ON CONFLICT(email) DO UPDATE SET name = excluded.name;

-- Query, filter, sort, paginate
SELECT id, name, email
FROM users
WHERE name LIKE 'Al%'
ORDER BY created_at DESC
LIMIT 20 OFFSET 0;

-- Update & Delete
UPDATE users SET name = 'Alicia' WHERE id = 1;
DELETE FROM users WHERE id = 1;
```

### Joins & Aggregation
```sql
-- Inner / Left Join
SELECT u.name, o.total
FROM users u
LEFT JOIN orders o ON o.user_id = u.id;

-- Group & Aggregate (COUNT, SUM, AVG, MIN, MAX)
SELECT user_id, COUNT(*) AS order_count, SUM(total) AS spent
FROM orders
GROUP BY user_id
HAVING order_count >= 2;
```

### Transactions & Concurrency
```sql
BEGIN IMMEDIATE;              -- Acquire write lock up front (avoids SQLITE_BUSY upgrades)
  UPDATE accounts SET balance = balance - 100 WHERE id = 1;
  UPDATE accounts SET balance = balance + 100 WHERE id = 2;
COMMIT;                       -- Or ROLLBACK; on error
```

### Useful Pragmas & Maintenance
```sql
PRAGMA journal_mode=WAL;      -- Concurrent readers + 1 writer, faster commits
PRAGMA busy_timeout=5000;     -- Wait up to 5s before returning SQLITE_BUSY
PRAGMA synchronous=NORMAL;    -- Recommended durability/speed balance for WAL
PRAGMA foreign_keys=ON;       -- Enforce foreign key constraints (off by default per connection)
PRAGMA table_info(users);     -- Inspect columns of a table
EXPLAIN QUERY PLAN SELECT ...;-- Check whether a query uses an index
PRAGMA wal_checkpoint(TRUNCATE); -- Fold WAL back into main .db file and shrink WAL to 0
VACUUM;                       -- Rebuild database file to reclaim free pages
```

### Critical SQLite Gotchas (Distinct from Postgres / MySQL)

| Topic | SQLite Behavior | What to Do |
| :--- | :--- | :--- |
| **CLI output** | Defaults to `.mode list` (`\|`-separated, no headers) | Run `.headers on` + `.mode box` (or `.mode table`), or save in `~/.sqliterc` |
| **Foreign keys** | Ignored by default on every new connection | Run `PRAGMA foreign_keys=ON;` after opening each connection |
| **Column types** | Dynamic typing (accepts any type in any column) | Add `STRICT` at the end of `CREATE TABLE (...) STRICT;` |
| **Concurrency** | Single writer at a time (many readers in WAL) | Enable `PRAGMA journal_mode=WAL;`, `busy_timeout=5000`, use `BEGIN IMMEDIATE;` |
| **Booleans & dates** | No native `BOOLEAN` or `DATETIME` type | Store booleans as `INTEGER` (`0`/`1`), dates as epoch `INTEGER` or ISO `TEXT` |
| **Auto-increment** | `INTEGER PRIMARY KEY` already aliases 64-bit `rowid` | Avoid `AUTOINCREMENT` unless you strictly need never-reused IDs |
| **`ALTER TABLE`** | No `ALTER COLUMN` for types or constraints | Only `ADD COLUMN` / `RENAME`; otherwise recreate table and copy rows |
| **Disk size (`WAL`)** | `DELETE` marks pages free; writes stay in `-wal` | Run `PRAGMA wal_checkpoint(TRUNCATE);` or `VACUUM;` to shrink file |
