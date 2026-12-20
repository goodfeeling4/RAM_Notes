# 01 — Data, Storage & Sync Spec

## Storage (`ram_notes.db`, WAL Mode)
- **Android:** `/data/data/com.ramnotes.ram_notes/databases/ram_notes.db` (`RamNotesDbHelper`, `DB_VERSION = 8`).
- **Linux:** `$XDG_DATA_HOME/ram-notes/ram_notes.db` or `~/.local/share/ram-notes/ram_notes.db` (`0600`).
- **Legacy Migration:** One-time import from `hot_state.json` → `hot_state.json.migrated` on both platforms.

## Domain Rules
- **Buckets:** `TaskBucket` (default `bucket_default` / `"Task Bucket"`). Deleting a bucket records `deleted_buckets` tombstone.
- **Tasks (`TaskNote`):** `title`, `description`, `take_time_minutes` (default `25`, presets `[5, 10, 15, 20, 25, 30, 45, 60, 90, 120]`), `manual_take_time`, `is_important`, `deadline_at_ms` (7-day horizon), `is_sub_notes_visible`, `md_file_name`, `md_content`, `md_updated_at_ms`.
- **Subtasks (`SubTask`):** `title`, `take_time_minutes` (default `10`), `done`, `md_file_name`, `md_content`, `md_updated_at_ms`. Deleting records `deleted_subtasks` tombstone.
- **Markdown Disk Mirror:** Linked `.md` documents are mirrored as real `.md` files under `<data_dir>/md_notes/<owner_id>/<md_file_name>` and synced across devices via `md_updated_at_ms` LWW.
- **Deleted History:** Deleted tasks move to `deleted_history` for 30 days (`HISTORY_RETENTION_DAYS = 30`), then auto-purge; explicit purge records `purged_tasks` tombstone.
- **Runway Timer (`RunwayTimerState`):** Presets `[15, 25, 45, 60]m`, `FINAL_EXIT_CUE_SECONDS = 300`, LWW merge via `updated_at_ms`.
- **Conflict Resolution:** Field-level LWW timestamps (`*_updated_at_ms`) on buckets, tasks, and subtasks + tombstones for deletes/purges.

## Encrypted LAN / Hotspot Sync (Port `47474`)
- **Pairing (`POST /pair`):** 2-minute TTL (`PAIRING_TTL_MS = 120_000`) QR payload exchanges `device_id`, `label`, ECDSA P-256 `public_key_b64`, and ECDH P-256 public key.
- **Key Derivation:** ECDH P-256 + HKDF-SHA256 → per-peer AES-256-GCM `shared_key_b64` stored in `trusted_peers`.
- **Sync (`POST /sync`):** AES-256-GCM encrypted state payload with ECDSA-signed headers (`X-Device-Id`, `X-Sync-Ts`, `X-Sync-Nonce`, `X-Sync-Sig`), 30s max clock skew (`MAX_CLOCK_SKEW_MS = 30_000`), and nonce replay cache.
