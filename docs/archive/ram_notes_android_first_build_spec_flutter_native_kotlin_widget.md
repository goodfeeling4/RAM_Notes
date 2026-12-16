# RAM-Notes: Android-First Build Spec (Flutter + Native Kotlin Widget)

## 1. Scope & Platform Strategy
Build a **RAM-based working memory app** (not a traditional notebook or folder-based archive) designed for minimal executive friction.

* **Primary Target — Android:** Flutter app paired with a lightweight **native Kotlin** layer (`android/app/src/main/kotlin/`) for the home-screen widget, instant checkbox toggles, and a floating 1-line quick-capture overlay.
* **Secondary Target — Linux (and other desktops):** **Standard, plain Flutter only.** Do **not** implement any Linux/Windows native code, X11/Wayland layer-shell hacks, Win32 APIs, or wallpaper renderers. Keep desktop as a simple, standard Flutter window sharing the exact same Dart core.

---

## 2. Core Functional Slots & Modes

Strictly cap visible active items to **3–5 cards** to prevent visual clutter and note blindness.

### A. Task / Focus Mode (Default)
1. **NOW Card (Max 1 — Fixed Overwrite Slot):**
   * Holds **1 concrete micro-goal** with a maximum of **3 short checkboxes**.
   * **Silent Visual Landing Runway (Timer):** Thin shrinking progress bar (presets: `15–25 min` for boring tasks, `45–60 min` hard cap for deep work). Shifts color subtly in the final 5 minutes as a gentle "find a clean exit" cue—no jarring alarms.
   * **1-Line Resume Strip:** Fixed single-line field (`Stopped at X → Next tiny step: Y`) overwritten at the end of each block.
2. **Parking Lot (Flat Capture Stream):**
   * Receives all 1-line quick captures (stray thoughts, tangents, bugs) with automatic timestamps.
   * Inline prefix support (`!` or `keep:`) to immediately flag a capture as a permanent Keeper.

### B. Study Mode (Lightweight Toggle)
* **1-Card Synthesis:** Capped at 3–5 short lines to force compression from memory.
* **Micro Active-Recall:** 1–2 question prompts with tap-to-reveal answers.
* **Understanding Gap Dump:** Quick capture for confusing points to clear in a batch later.
* **Temporary Scaffolds:** Pinned formula/syntax card that follows the standard auto-fade lifecycle.

---

## 3. Zero-Maintenance Lifecycle (Auto-Expire & Clean Archive)

Auto-deletion is the default; permanent archiving is strictly **opt-in**.

| Stage | Lifespan | Behavior |
| :--- | :--- | :--- |
| **1. Active** | Days 1–5 | Shown in app and Android home-screen widget. Untouched items visibly dim starting Day 3 with 1-tap `Keep` or `Dismiss`. |
| **2. Cold Buffer** | Days 6–30 | Removed from active screen/widget. Hidden from default search, but recoverable if needed. |
| **3. Auto-Purge** | Day 31+ | Permanently deleted automatically. |
| **4. Clean Archive (Keepers)** | Permanent | **Opt-in only** (`Keep` button or `!` / `keep:` prefix). Flat, **search-only** (instant full-text search)—no folders, no tags, no browsing walls of old cards. |

*Fixed overwrite slots (`NOW` card and `Resume Strip`) never accumulate in the archive.*

---

## 4. Android Native Widget & Quick-Capture Architecture (Kotlin)

Do **not** use Dart background callbacks (`WorkManager` / headless Flutter engine) for widget taps—cold-booting Flutter adds 0.5–1.5s of lag and gets killed by aggressive OEM battery savers (HyperOS/MIUI). Keep widget interaction in ~50 lines of native Kotlin inside `android/app/src/main/kotlin/`.

### A. Home-Screen Widget (`AppWidgetProvider` + `RemoteViews`)
* **Displays:** The `NOW` card (micro-goal + up to 3 checkboxes + 1-line Resume Strip) and top Parking Lot items (strictly capped at 3–5 items).
* **Instant Check / Uncheck & 1-Tap Actions (`Keep`, `Done`):**
  * Wire clicks to background `PendingIntent.getBroadcast()`.
  * Kotlin handles the tap in `onReceive()`, updates local state, and calls `AppWidgetManager.updateAppWidget()` in **<50ms** without opening the Flutter app.

### B. "Add Note" Without Opening the Full App (Transparent Floating Activity)
Android's `RemoteViews` blocks `EditText` inside widgets. Wire the widget's **`+` button** (and an optional **Android Quick Settings Tile**) to a lightweight native Kotlin `Activity`:
* **Theme:** Translucent dialog (`Theme.Translucent.NoTitleBar`) so the home screen stays visible behind it.
* **Manifest Flags:**
  * `android:excludeFromRecents="true"`
  * `android:noHistory="true"`
  * `android:taskAffinity=""`
* **Flow:** Tap `+` → single input line + keyboard auto-focus immediately → type 1 line → press **Enter** → saves note, refreshes widget, and closes itself without ever launching the main Flutter app or appearing in Recent Apps.

### C. OEM Reliability (HyperOS / MIUI)
* Keep widget handlers strictly in lightweight native Kotlin.
* Include a simple in-app onboarding hint prompting the user to set Battery Optimization to **No restrictions** (and enable **Autostart** on Xiaomi/HyperOS) so widget broadcasts are not throttled.

---

## 5. Kotlin ↔ Flutter Sync Pattern (Pending-Ops Queue)

Kotlin (`context.filesDir`) and Flutter (`getApplicationSupportDirectory()`) share the exact same private app directory. To keep Dart as the **single source of truth** for storage, search, and lifecycle rules without duplicating logic in Kotlin, use the **Instant Cache + Pending-Ops Queue** pattern:

1. **Flutter writes `widget_snapshot.json`:** Whenever Dart updates active items, it writes a tiny JSON snapshot of only the 3–5 active widget items and triggers a widget refresh via `MethodChannel`.
2. **Kotlin reads/updates `widget_snapshot.json` + appends `widget_pending_ops.jsonl`:**
   * On a widget checkbox toggle or floating quick-add, Kotlin immediately updates `widget_snapshot.json` and redraws the widget (<50ms).
   * Kotlin simultaneously appends one JSON line to `widget_pending_ops.jsonl`, e.g.:
     ```json
     {"id":"op_1765824000","op":"toggle","slot":"now","index":1,"done":true,"ts":1765824000}
     ```
3. **Flutter drains the queue:** On app launch and on `AppLifecycleState.resumed`, Dart reads `widget_pending_ops.jsonl`, applies each op through the main Dart repository (updating real storage + search index), truncates the queue *only after commit*, regenerates `widget_snapshot.json`, and notifies the widget.

### Data Safety Rules
* **Atomic Writes:** Always write to `file.tmp` → flush → atomic rename over the target file (never overwrite in place).
* **Idempotent Ops:** Include unique op IDs/timestamps so replaying a pending op never causes duplicate entries.

---

## 6. Strict Anti-Patterns (Do NOT Build)
* **No** Linux or Windows native code, system tray hacks, or custom window manager integrations.
* **No** rich-text editors, folders, nested hierarchies, or manual tagging systems.
* **No** loud or un-dismissable alarms.
* **No** heavy analytics dashboards or manual weekly review workflows.

---

## 7. MVP Build Phases for Antigravity
1. **Phase 1 (Flutter Core):** Local storage, `NOW` card + visual runway timer + 1-line `Resume Strip`, `Parking Lot`, Study Mode toggle, and the 3-stage Auto-Expire + Opt-In `Keep` search engine. *(Runs cleanly on both Android and Linux as plain Flutter.)*
2. **Phase 2 (Android Native Widget):** Implement `AppWidgetProvider` + `RemoteViews` reading `widget_snapshot.json`, with <50ms Kotlin checkbox toggles writing to `widget_pending_ops.jsonl` and Flutter queue draining on `resumed`.
3. **Phase 3 (Android Quick-Capture Overlay):** Add the translucent floating `Activity` for `+` on the widget and wire an Android Quick Settings Tile to the same Activity.