# 01 — Data, Storage & Lifecycle Spec (Unified Kotlin Store)

## 1. Two-Tier Storage Architecture (Zero Startup Archive Bloat)

Instead of loading one monolithic `ram_notes_db.json` (which grows with Keepers & Cold Buffer items) and maintaining a separate `widget_snapshot.json` + `widget_pending_ops.jsonl` queue, split persistence into **two focused stores** in `context.filesDir`:

### Tier 1: Hot State (`hot_state.json`, target `< 4 KB`)
Read synchronously or on a fast I/O path by `MainActivity`, `QuickCaptureActivity`, and `RamNotesWidgetProvider` under a single `FileLock` (`hot_state.lock`) + `inProcessLock`:
* `version`: `Int` (`2` for unified native schema)
* `mode`: `"focus"` | `"study"`
* `themePreference`: `"system"` | `"light"` | `"dark"`
* `hasDismissedOemHint`: `Boolean`
* `lastSweepDayEpoch`: `Long` (allows skipping SQLite open when no lifecycle sweep is due)
* `nowCard`:
  * `id`: `"now_active"`
  * `title`: `String`
  * `steps`: `List<NowStep>` (capped at **3** items: `{id, text, done}`)
  * `resumeStoppedAt`: `String`
  * `resumeNextStep`: `String`
  * `timer`: `{ durationMinutes, remainingSeconds, isRunning, endsAtMs, hasStarted }`
    * Presets: `[15, 25, 45, 60]`
    * Final exit cue: `300` seconds (last 5 minutes)
  * `updatedAtMs`: `Long`
* `activeItems`: `List<CaptureItem>` — **ONLY active items** (`stage == active`, Days 1–5):
  * Kinds: `"parkingLot"`, `"studyGap"`, `"studyScaffold"`
  * Each item: `{ id, kind, title, text, createdAtMs, updatedAtMs }`
* `study`:
  * `synthesis`: `{ id: "synthesis_active", topic, lines (max 5), updatedAtMs }`
  * `recallPrompts`: `List<RecallPrompt>` (max **2** items: `{ id, question, answer, updatedAtMs }`)

**Why `hot_state.json` stays `< 4 KB`:**
* Uses built-in `org.json.JSONObject` / `JSONArray` (zero external JSON library dependencies, already used in `WidgetStateStore.kt`).
* Contains **no** Keepers and **no** Cold Buffer items. Parses in **<1 ms** inside a single 4 KB filesystem block / memory page.

---

### Tier 2: Cold & Archive Store (`archive.db` via `android.database.sqlite.SQLiteOpenHelper`)
**Never opened on `MainActivity` startup** unless a lifecycle sweep moves items out of `hot_state.json` or the user opens **Search Keepers**.

#### Schema
```sql
CREATE TABLE items (
    id TEXT PRIMARY KEY,
    kind TEXT NOT NULL,            -- 'parkingLot' | 'studyGap' | 'studyScaffold'
    title TEXT NOT NULL DEFAULT '',
    text TEXT NOT NULL,
    stage TEXT NOT NULL,           -- 'coldBuffer' | 'keeper'
    created_at_ms INTEGER NOT NULL,
    updated_at_ms INTEGER NOT NULL,
    archived_at_ms INTEGER
);

CREATE INDEX idx_items_stage_updated ON items(stage, updated_at_ms DESC);
CREATE INDEX idx_items_created ON items(created_at_ms);

-- Optional FTS4 (available on all Android API levels without custom SQLite builds)
CREATE VIRTUAL TABLE items_fts USING fts4(
    content='items',
    title,
    text
);
```
*(Note: Keep triggers or manual FTS sync on insert/update/delete, or fall back cleanly to `LOWER(title || ' ' || text) LIKE ?` with `LIMIT 50` if total archive <5,000 rows — zero complexity and <2 ms query latency.)*

---

## 2. Exact Domain & Lifecycle Rules (100% Parity with Existing Dart Logic)

Preserve every rule from `lib/domain/models/capture_item.dart`, `now_card.dart`, `study_state.dart`, and `ram_notes_repository.dart`:

### A. Inline Capture Parsing (`!`, `keep:`)
* Trim input; if empty, ignore.
* If starts with `!` → strip leading `!`, trim → **`isKeeper = true`**.
* If matches `^keep\s*:\s*` (case-insensitive) → strip prefix, trim → **`isKeeper = true`**.
* Otherwise → **`isKeeper = false`** (`active`).
* **Routing:**
  * If `isKeeper == true`: insert directly into `archive.db` (`stage = 'keeper'`, `archivedAtMs = nowMs`) — does **not** clutter `hot_state.json` or widget!
  * If `isKeeper == false`: prepend to `hot_state.json` (`activeItems`, `stage = 'active'`).

### B. 3-Stage Auto-Expire Lifecycle
Constants (from `CaptureItem`):
* `dimStartElapsedDays = 2` → **Day 3** (`elapsedDays = max(0, (nowMs - createdAtMs) / 86_400_000L)`)
* `coldBufferStartElapsedDays = 5` → **Day 6**
* `autoPurgeElapsedDays = 30` → **Day 31**

Behavior:
1. **Days 1–5 (`active` in `hot_state.json`):**
   * Shown in Focus/Study view (Parking Lot capped at **4** visible; overflow count tracked) and Widget (max 4).
   * Days 3–5 (`elapsedDays in 2..4`): visibly dimmed (`isDimmed = true`, label `"Day 3 · Fading"`, etc.).
2. **Days 6–30 (`coldBuffer` in `archive.db`):**
   * During sweep: active items with `elapsedDays >= 5` move out of `hot_state.json` into `archive.db` with `stage = 'coldBuffer'`.
   * Hidden from home screen, widget, and default Search. Recoverable via opt-in **"Include Cold Buffer"** toggle in Search.
   * **Restore from Cold Buffer:** Moves item back to `hot_state.json` with `stage = 'active'`, resetting `createdAtMs = nowMs`, `updatedAtMs = nowMs`, `archivedAtMs = null` (fresh 5-day active window).
3. **Day 31+ (Auto-Purge):**
   * `DELETE FROM items WHERE stage = 'coldBuffer' AND (? - created_at_ms) >= 30 * 86400000` (and purge any `elapsedDays >= 30` active items if device was off >30 days).
   * **Keepers (`stage = 'keeper'`) are NEVER auto-purged.**
4. **Fixed Overwrite Slots (`NOW` card & `Resume Strip` & `Synthesis`):**
   * Overwriting `NOW` card clears `title` and `steps` (preserving `resumeStoppedAt` / `resumeNextStep` unless explicitly cleared) without writing anything to `archive.db`.
   * Promoting a Parking Lot item (`promoteToNow`): moves that item to `coldBuffer` (out of active Parking Lot) and overwrites `NOW` title with `item.text` (clearing steps, keeping resume strip and timer).
   * `keepSynthesis`: manually saves current `SynthesisCard` as a `keeper` in `archive.db` (`title = topic.ifBlank { "Synthesis" }`, `text = lines.joinToString("\n")`).

### C. Search Rules (Strict Anti-Browsing)
* **Keepers Search:** If normalized query is **empty**, return **`emptyList()`** (never show a wall of old cards). If non-empty, match `title` or `text` case-insensitively, sorted by `updated_at_ms DESC`.
* **Cold Buffer Search (Opt-In):** When the user enables the Cold Buffer toggle, if query is empty show all Cold Buffer items (sorted by `updated_at_ms DESC`, capped e.g. 50); if non-empty, filter by query.

---

## 3. Atomic Write & Concurrency Safety

Reuse and strengthen the locking pattern from `WidgetStateStore.kt`:
1. **Locking:** Synchronize in-process via `Any()` lock **and** cross-process/instance via `FileChannel.lock()` on `hot_state.lock` (important because `QuickCaptureActivity` / `RamNotesWidgetProvider` / `MainActivity` can touch `hot_state.json` concurrently).
2. **Atomic Write:** Always write to `hot_state.json.tmp` → `fos.flush()` → `fos.fd.sync()` → `tmp.renameTo(target)`.
3. **Change Notification:** After any mutation in `HotStateStore`:
   * Call `RamNotesWidgetProvider.updateAllWidgets(context)`.
   * If `MainActivity` is alive/visible, notify it via an in-process listener callback (`HotStateStore.addListener`) or `onResume()` reload — zero `MethodChannel` or JSONL queue!

---

## 4. One-Time Legacy Migration (Preserving Existing User Data)

On first launch of the pure Kotlin version, check if `ram_notes_db.json` (or `widget_pending_ops.jsonl`) exists in `context.filesDir` and `hot_state.json` does **not** yet exist:
1. Parse `ram_notes_db.json` (`mode`, `themePreference`, `nowCard`, `study`, `hasDismissedOemHint`, `items`).
2. Replay any unacknowledged ops from `widget_pending_ops.jsonl` (using `processedOpIds` for idempotency).
3. Split `items`:
   * `stage == "active"` → write to `hot_state.json`
   * `stage == "keeper"` or `"coldBuffer"` → batch-insert into `archive.db` inside a single SQLite transaction.
4. Run initial lifecycle sweep.
5. Rename legacy files (`ram_notes_db.json.migrated`, `widget_snapshot.json.migrated`, `widget_pending_ops.jsonl.migrated`) or delete after verified commit so migration never runs twice.
