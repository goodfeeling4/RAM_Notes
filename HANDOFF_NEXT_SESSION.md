# RAM-Notes — Next Session Handoff (Pure Native Android Pivot)

**Last Updated:** 2026-12-17  
**Decision:** Pivot from Flutter + Kotlin hybrid (Android + Linux) to **Android-only pure native Kotlin using the Android View System** (`android.app.Activity` + `android.widget.*`).  
**Primary Goal:** **0-feel cold start (~30–80 ms)**, **lowest Private RSS (~8–15 MB)**, **minimal zram/swap pressure**, and **0 MB idle background RAM**.

---

## Read Order for Next Session

1. **[docs/00_ARCHITECTURE_DECISION_RECORD.md](docs/00_ARCHITECTURE_DECISION_RECORD.md)** — Why Flutter, Rust UI, WebView, and Jetpack Compose were rejected, what final stack we chose, and **strict things to avoid**.
2. **[docs/01_DATA_AND_STORAGE_SPEC.md](docs/01_DATA_AND_STORAGE_SPEC.md)** — Two-tier storage (`hot_state.json` `<4 KB` + lazy `archive.db` SQLite), lifecycle state machine (Days 1–5 / 6–30 / 31+), and migration from legacy `ram_notes_db.json`.
3. **[docs/02_UI_AND_FEATURE_PARITY_SPEC.md](docs/02_UI_AND_FEATURE_PARITY_SPEC.md)** — Exact screen-by-screen feature parity from existing `lib/` Dart UI mapped to pure Android `View`s, plus existing colors & widget behavior.
4. **[docs/03_MIGRATION_IMPLEMENTATION_PLAN.md](docs/03_MIGRATION_IMPLEMENTATION_PLAN.md)** — Step-by-step execution phases (Phase 1 to Phase 5) and verification commands.

---

## Current Repository State (Before Migration)

* Existing Flutter + Dart implementation lives in `lib/` (~3,136 LOC) and `test/` (`domain_and_repository_test.dart`, `widget_test.dart`). **Keep `lib/` and `test/` intact as the behavioral reference until Phase 4 passes**, then delete Flutter/Linux files in Phase 5.
* Existing native Android widget & floating quick-capture overlay already live in `android/app/src/main/kotlin/com/ramnotes/ram_notes/`:
  * `RamNotesWidgetProvider.kt` — Home-screen `AppWidgetProvider` (`RemoteViews`)
  * `QuickCaptureActivity.kt` — Translucent 1-line overlay (`Theme.RamNotes.QuickCapture`)
  * `QuickCaptureTileService.kt` — Android Quick Settings Tile
  * `WidgetStateStore.kt` — Atomic file store (`widget_snapshot.json` + `widget_pending_ops.jsonl`)
  * `MainActivity.kt` — Currently `FlutterActivity` + `MethodChannel` bridge + battery/autostart intent helpers
* `android/settings.gradle.kts` and `android/app/build.gradle.kts` currently hook into `dev.flutter.flutter-gradle-plugin` (AGP `9.3.1`, Kotlin `2.4.20`).
* `ram_notes_android_first_build_spec_flutter_native_kotlin_widget.md` is the **superseded** Flutter-first spec (kept for domain context; superseded by `docs/`).

---

## Non-Negotiable Rules for the Build

1. **Android-only:** No Linux, Windows, macOS, or web targets.
2. **NO Flutter, NO Jetpack Compose, NO AppCompat, NO Material Components, NO Rust UI, NO WebView, NO Coroutines/Room/Hilt.**
3. **Pure Platform Views:** `android.app.Activity` + `android.widget.*` + XML layouts + `@android:style/Theme.DeviceDefault.DayNight` + small XML `VectorDrawable`s.
4. **One Kotlin Source of Truth:** Eliminate `MethodChannel`, `widget_snapshot.json`, and `widget_pending_ops.jsonl` queue draining; `MainActivity`, `QuickCaptureActivity`, and `RamNotesWidgetProvider` read/write the exact same unified store directly.
5. **No Background Services / No Alarms:** Zero persistent services, zero `WorkManager`, zero `mlock()`.
