# 01 — Data, Storage & Sync Spec

## Storage (`ram_notes.db`, WAL Mode)
- **Android:** `/data/data/com.ramnotes.ram_notes/databases/ram_notes.db` (`RamNotesDbHelper`, `DB_VERSION = 13`).
- **Linux:** `$XDG_DATA_HOME/ram-notes/ram_notes.db` or `~/.local/share/ram-notes/ram_notes.db` (directory `0700`, DB/WAL/SHM `0600`).
- **Legacy Migration:** One-time import from `hot_state.json` → `hot_state.json.migrated` on both platforms.

## Domain Rules
- **Buckets (`TaskBucket`):** Default `bucket_default` / `"Task Bucket"`. Ordered via `sort_order` + `order_updated_at_ms`. Deleting a bucket records a `deleted_buckets` tombstone.
- **Tasks (`TaskNote`):** `title`, `description`, `take_time_minutes` (default `0` / unset; presets `[5, 10, 15, 20, 25, 30, 45, 60, 90, 120]`), `manual_take_time`, `is_important`, `is_pinned`, `deadline_at_ms` (default `0` / unset; 7-day urgency ramp up to level `10`), `is_sub_notes_visible`, `md_file_name`, `md_content`, `md_updated_at_ms`.
- **Overdue Partitioning:** Tasks with `deadline_at_ms > 0 && deadline_at_ms <= now_ms` are partitioned into `bucket.overdue_tasks(now_ms)` (accessible via the per-bucket bottom-left overdue pill) rather than shown in the active upcoming list.
- **Subtasks (`SubTask`):** `title`, `take_time_minutes` (default `0` / unset; total bounded by parent `take_time_minutes` when manually set), `done`, `md_file_name`, `md_content`, `md_updated_at_ms`. Deleting records a `deleted_subtasks` tombstone.
- **Markdown Disk Mirror & Unlinked History:** Linked `.md` documents mirror to `<data_dir>/md_notes/<owner_id>/<md_file_name>` and sync via `md_updated_at_ms` LWW. Unlinking/orphaning `.md` files moves them into `unlinked_md_history` (30-day retention, pinnable, tombstoned on purge via `purged_unlinked_md`).
- **Deleted History:** Deleted tasks move to `deleted_history` for 30 days (`HISTORY_RETENTION_DAYS = 30`), then auto-purge unless pinned; explicit purge records a `purged_tasks` tombstone.
- **Runway Timer (`RunwayTimerState`):** Presets `[15, 25, 45, 60]m`, `FINAL_EXIT_CUE_SECONDS = 300`, LWW merge via `updated_at_ms`.
- **Conflict Resolution:** Field-level LWW timestamps (`*_updated_at_ms`) on buckets, tasks, and subtasks plus tombstones (`deleted_buckets`, `deleted_subtasks`, `purged_tasks`, `purged_unlinked_md`) for deletes/purges.

## Encrypted LAN / Hotspot Sync (Port `47474`)
- **Pairing (`POST /pair`):** 2-minute TTL (`PAIRING_TTL_MS = 120_000`) QR payload exchanges `device_id`, `label`, ECDSA P-256 `public_key_b64`, and ECDH P-256 public key.
- **Key Derivation:** ECDH P-256 + HKDF-SHA256 → per-peer AES-256-GCM `shared_key_b64` stored in `trusted_peers`.
- **Sync (`POST /sync`):** AES-256-GCM encrypted state payload with ECDSA-signed headers (`X-Device-Id`, `X-Sync-Ts`, `X-Sync-Nonce`, `X-Sync-Sig`), 30s max clock skew (`MAX_CLOCK_SKEW_MS = 30_000`), and SQLite-backed nonce replay cache (`seen_nonces`).
- **Health & Local Inspect (`GET /health`, `GET /state`):** Unauthenticated `/health` readiness check; loopback/signed `/state` for local inspection.
