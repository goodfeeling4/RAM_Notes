# 02 — UI & Feature Parity Spec (Pure Android View System)

All UI must be built strictly with **classic Android Views** (`android.app.Activity`, `android.widget.*`, XML layouts, `ShapeDrawable`/`GradientDrawable` or XML shapes, and inline XML `VectorDrawable`s) — **no Jetpack Compose, no AppCompat, no Material library, no Flutter**.

---

## 1. Visual Identity & Theme Tokens (Paper & Ink)

Preserve the exact warm ADHD-friendly palette already defined in `lib/ui/core/theme.dart` and `android/app/src/main/res/values*/colors.xml`:

| Token | Light ("Paper") | Dark ("Ink") |
| :--- | :--- | :--- |
| `bg_screen` | `#F6F4EF` | `#151715` |
| `bg_now_card` | `#FFFFDF9` (`#FFFDF9`) | `#1E211E` |
| `bg_card` | `#EFECE4` | `#191C19` |
| `bg_card_muted` | `#E6E1D6` | `#242824` |
| `border_card` | `#DCD6C8` | `#303530` |
| `text_primary` | `#1F2421` | `#EDEAE2` |
| `text_secondary` | `#636963` | `#9EA49C` |
| `text_dimmed` (Day 3–5) | `#9A9E98` | `#6F756E` |
| `accent` | `#D96B27` | `#E88B52` |
| `accent_soft` | `#F8E6D9` | `#33241B` |
| `runway_teal` | `#2E7D6B` | `#58B09C` |
| `runway_amber` | `#D9822B` | `#E5A44D` |
| `keeper_tint` | `#2B6F63` | `#65BAA7` |
| `study_tint` | `#EBF0EA` | `#1D241E` |

### Theme Switching (`system` / `light` / `dark`)
* Base theme: `@android:style/Theme.DeviceDefault.DayNight.NoActionBar` (or `Theme.Material.Light.NoActionBar` + `values-night/` `Theme.Material.NoActionBar` — zero AppCompat needed!).
* In `MainActivity`, support the 3 user theme modes (`system`, `paper`/`light`, `ink`/`dark`):
  * On API 31+: `UiModeManager.setApplicationNightMode(...)` **or** simpler and works cleanly on all APIs: resolve colors directly from `AppThemePreference` + `Configuration.UI_MODE_NIGHT_MASK` (or apply separate `R.style.Theme_RamNotes_Light` / `R.style.Theme_RamNotes_Dark` before `super.onCreate()` + `setContentView()` and call `recreate()` on change).
* Use `android:windowOptOutEdgeToEdgeEnforcement` or clean `WindowInsets` top/bottom padding via `View.setOnApplyWindowInsetsListener` (platform API, no AndroidX required).

---

## 2. Screen & Component Parity Map

### A. `MainActivity` Header Bar
* Title: `RAM-Notes`
* Active count pill: `X/5` (`(if (nowCard.isEmpty) 0 else 1) + min(4, activeParkingLot.size)`)
* Segmented mode toggle: `Focus` | `Study`
* Icon buttons (XML `VectorDrawable`s):
  * `Search Keepers` (magnifying glass)
  * `Setup & Battery Hints` (sliders/tune icon)
* Optional dismissible **OEM Battery/Autostart Hint Banner** (shown only if `!PowerManager.isIgnoringBatteryOptimizations(packageName)` and `!hasDismissedOemHint`, with `Fix` → opens Setup dialog and `×` → dismisses).

### B. Focus View (`focus_view_container`, shown when `mode == focus`)
1. **NOW Card (Max 1 — Fixed Overwrite Slot):**
   * Badge: `NOW` + Overflow/Clear (`Clear NOW`) button
   * Editable Goal Title (`TextView` tap-to-edit → `EditText` inline, or clean inline `EditText` saving on `IME_ACTION_DONE` / focus loss)
   * **Silent Visual Landing Runway:**
     * Countdown readout (`MM:SS` using `fontFeatureSettings = "tnum"`)
     * Subtle exit cue pill: `"Find a clean exit"` when `0 < remaining <= 300s`, `"Runway ended · wrap up"` when completed
     * Preset chips: `15m`, `25m`, `45m`, `60m`
     * Play/Pause button + Reset button (visible if `hasStarted`)
     * Thin shrinking progress bar (`ProgressBar` horizontal or custom `View` width scale, **Teal** normally → **Amber** in final 5 minutes or completed)
     * **CPU optimization:** Only run a `1000 ms` `Handler` tick while `MainActivity` is in `onStart..onStop` AND `timer.isRunning == true`. Update only the countdown `TextView` + `ProgressBar.progress` in place (zero re-inflation, zero allocations).
   * **Steps (Max 3 Checkboxes):**
     * Pre-inflated or pooled 3 rows (`CheckBox`/toggle icon + text with strikethrough when `done` + remove `×` button).
     * Inline `"Add tiny step (max 3)"` `EditText` (hidden when `steps.size >= 3`).
   * **1-Line Resume Strip:**
     * Displays `Stopped at X → Next tiny step: Y` (or placeholder `"Resume strip: tap to record where you stopped"`).
     * Tapping opens a lightweight `AlertDialog` / bottom-aligned `Dialog` with two `EditText` fields (`Stopped at`, `Next tiny step`) and Save/Clear.
2. **Quick Capture Bar:**
   * Single-line `EditText`: hint `"Parking lot capture… (! or keep: saves to Keepers)"` + submit button.
   * Live `TextWatcher` detects `!` or `keep:` prefix → tints icon to `keeper_tint` and shows 1-line helper hint `"Keeper prefix detected — goes straight to Clean Archive (search-only)"`.
   * Submitting `!` or `keep:` clears input, saves directly to `archive.db`, and shows a short `Toast`.
3. **Parking Lot Stream:**
   * Header: `PARKING LOT` + `"X/4 shown · auto-fades Day 3–5"` (plus `"+N queued"` badge if `activeParkingLot.size > 4`).
   * Empty state card when 0 items.
   * Up to **4** visible item cards (pre-bound or cleanly populated `LinearLayout` children):
     * Item text + age badge (`Today`, `Day 2`, `Day 3 · Fading`, etc.). Items on Day 3–5 use dimmed text/alpha.
     * 1-tap actions: **Promote to NOW** (`↑` / `NOW`), **Keep** (moves to `archive.db` as `keeper`), **Done/Dismiss** (moves to `archive.db` as `coldBuffer`).

### C. Study View (`study_view_container`, shown when `mode == study`)
1. **1-Card Synthesis (Max 5 lines):**
   * Topic input + up to 5 bullet lines + `"Add line"` input (hidden at 5 lines).
   * Actions: **Keep** (`keepSynthesis` → saves to `archive.db` as `keeper` + Toast) and **Clear** (`clearSynthesis`).
2. **Micro Active-Recall (Max 2 prompts):**
   * List of up to 2 prompt cards (`Q: ...`). Tapping card toggles revealing/hiding `A: ...`.
   * Edit / Delete buttons + `"+ Add Recall"` button (hidden when 2 prompts exist) opening a simple 2-field `Dialog`.
3. **Understanding Gap Dump:**
   * Single-line capture input (`kind = studyGap`, supports `!` / `keep:` prefix) + up to 4 active gap items with `Keep` / `Dismiss` actions.
4. **Temporary Scaffolds:**
   * `"+ Add Scaffold"` button + shows max 1 active scaffold card (title + body + Day 1–5 age label + `Keep` / `Dismiss`), opened via 2-field `Dialog`.

### D. Search Keepers Dialog (`SearchKeepersDialog`)
* Opens `archive.db` **only** when this dialog is opened.
* Search `EditText` (auto-focused) + kept count (`"$totalKeepers kept"`).
* **Empty query behavior:** Shows prompt `"Type to search Keepers — no browsing wall of old cards"` (strictly search-only).
* **Results list (`ListView`):** Matching Keepers with title, text, and **Copy** (`ClipboardManager`) + **Delete** actions.
* **Opt-In Cold Buffer Toggle:** Switch/checkbox `"Include Cold Buffer (Days 6–30)"` (`$totalCold` count). Cold items show `Cold · Xd left` badge with **Restore** (returns to `hot_state.json` active with fresh 5-day clock) and **Delete** actions.

### E. OEM Setup & Settings Dialog (`OemSetupDialog`)
* Theme selector: `System` | `Paper` (Light) | `Ink` (Dark).
* 3-stage Zero-Maintenance Lifecycle summary card.
* Diagnostics & Action buttons (reusing `MainActivity.kt` intent helpers):
  * Manufacturer (`Build.MANUFACTURER`)
  * Battery Optimization status (`Ignoring restrictions` vs `Restricted`) + button to open `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`
  * Xiaomi/HyperOS/MIUI Autostart button (when applicable, or fallback to App Info)
  * Widget status (`Placed` vs `Not placed yet`) + note on Quick Settings Tile & `+` overlay.

### F. Home-Screen Widget & Floating Quick Capture (Already Native!)
* [RamNotesWidgetProvider.kt](file:///home/shahnebaj/projects/exploring/stiky/adhdsticky/android/app/src/main/kotlin/com/ramnotes/ram_notes/RamNotesWidgetProvider.kt) — Keeps exact layout (`widget_ram_notes.xml`), <50 ms broadcast toggles (`ACTION_TOGGLE_NOW_STEP`, `ACTION_KEEP_PARKING`, `ACTION_DISMISS_PARKING`), `+` button → `QuickCaptureActivity`, header tap → `MainActivity`.
  * **Upgrade:** Read directly from `HotStateStore` instead of `widget_snapshot.json`, and write mutations directly to `HotStateStore` / `ArchiveDatabaseHelper` (no `widget_pending_ops.jsonl`).
* [QuickCaptureActivity.kt](file:///home/shahnebaj/projects/exploring/stiky/adhdsticky/android/app/src/main/kotlin/com/ramnotes/ram_notes/QuickCaptureActivity.kt) — Keeps translucent floating 1-line dialog (`excludeFromRecents="true"`, `noHistory="true"`).
  * **Upgrade:** Calls `HotStateStore.addCapture(...)` / `ArchiveDatabaseHelper` directly, refreshes widget, calls `finish()`.
* [QuickCaptureTileService.kt](file:///home/shahnebaj/projects/exploring/stiky/adhdsticky/android/app/src/main/kotlin/com/ramnotes/ram_notes/QuickCaptureTileService.kt) — Unchanged (launches `QuickCaptureActivity`).
