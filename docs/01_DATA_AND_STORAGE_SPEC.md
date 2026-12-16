# 01 — Data, Storage & Lifecycle Spec

## Two-Tier Storage (`context.filesDir`)
1. **Hot State (`hot_state.json`, `<4 KB`):** Protected by `inProcessLock` + `FileLock` (`hot_state.lock`) and atomic `tmp -> fd.sync() -> rename`. Holds `version (2)`, `mode`, `themePreference`, `hasDismissedOemHint`, `lastSweepDayEpoch`, `nowCard` (max 3 steps, resume strip, `[15, 25, 45, 60]`m runway timer, 300s exit cue), `activeItems` (Days 1–5), and `study` (5-line synthesis, max 2 recall prompts).
2. **Cold & Archive (`archive.db` via `ArchiveDatabaseHelper`):** `items(id, kind, title, text, stage, created_at_ms, updated_at_ms, archived_at_ms)` with stage/date indices. Opened only for Search Keepers or Day-6/31 sweeps.

## Domain & 3-Stage Lifecycle Rules
- **Capture prefixes:** Leading `!` or case-insensitive `keep:` routes directly to `archive.db` (`stage = 'keeper'`). Normal captures prepend to `hot_state.json` (`stage = 'active'`).
- **Days 1–5 (`active`):** Visible in Focus/Study (Parking Lot capped at 4 visible + overflow count) and Widget. Days 3–5 (`elapsedDays 2..4`) dim (`Day 3 · Fading`).
- **Days 6–30 (`coldBuffer`):** Moved from `hot_state.json` to `archive.db` on sweep. Hidden from home/widget/default search; recoverable via opt-in Search toggle (resets 5-day active window).
- **Day 31+ (Purge):** `coldBuffer` items ≥30 days auto-delete. `keeper` items never auto-purge.
- **Fixed slots:** `overwriteNowCard()` clears title/steps (keeps resume strip). `promoteToNow()` moves the Parking Lot item to `coldBuffer` and sets `NOW` title. `keepSynthesis()` saves Synthesis as a `keeper`.
- **Search (Anti-Browsing):** Empty Keepers query returns `[]`. Cold Buffer toggle shows/filters Days 6–30 items.
- **Legacy Migration:** One-time import of `ram_notes_db.json` + `widget_pending_ops.jsonl` → `.migrated`.
