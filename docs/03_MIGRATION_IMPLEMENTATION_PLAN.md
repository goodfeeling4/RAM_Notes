# 03 — Migration & Implementation Plan (Phased Checklist)

Execute phases in order so the app remains buildable and testable at each step. **Do NOT delete `lib/` or `test/` until Phase 4 is verified on device/emulator.**

---

## Phase 1 — Decouple Android Project from Flutter
**Goal:** Turn `android/` into a standalone pure-Kotlin Android Gradle project with R8 shrinking enabled and zero Flutter/AndroidX/Compose dependencies.

1. **Update `android/settings.gradle.kts`:**
   * Remove `flutterSdkPath` reading from `local.properties`, remove `includeBuild("$flutterSdkPath/packages/flutter_tools/gradle")`, and remove `id("dev.flutter.flutter-plugin-loader")`.
   * Keep `com.android.application` (`9.3.1`) and `org.jetbrains.kotlin.android` (`2.4.20`).
2. **Update `android/build.gradle.kts` & `android/gradle.properties`:**
   * Keep standard Android build dir (`android/app/build`) or clean root `buildDirectory`.
   * Keep `android.useAndroidX=false` (or `true` only if Gradle requires it, with **zero** `androidx.*` dependencies added in `app/build.gradle.kts`). Remove Flutter template comments (`android.newDsl`, `android.builtInKotlin` if unneeded).
3. **Update `android/app/build.gradle.kts`:**
   * Remove `id("dev.flutter.flutter-gradle-plugin")` and `flutter { source = "../.." }`.
   * Set explicit SDK versions (e.g. `compileSdk = 35`, `minSdk = 26`, `targetSdk = 35`, `versionCode = 1`, `versionName = "1.0.0"`).
   * Enable release shrinking:
     ```kotlin
     buildTypes {
         release {
             isMinifyEnabled = true
             isShrinkResources = true
             proguardFiles(
                 getDefaultProguardFile("proguard-android-optimize.txt"),
                 "proguard-rules.pro"
             )
         }
     }
     ```
   * Dependencies: **empty** except `testImplementation("junit:junit:4.13.2")` (and `org.json:json:20240303` *only* for JVM unit tests if needed, since Android provides `org.json` in framework SDK).
4. **Update `android/app/src/main/AndroidManifest.xml`:**
   * Remove `android:name="${applicationName}"` (FlutterApplication) — use default `android.app.Application` (or tiny custom `RamNotesApp` if needed, though lazy initialization avoids unnecessary `Application.onCreate` overhead!).
   * Remove `flutterEmbedding` metadata and `io.flutter.embedding.android.NormalTheme` metadata.
   * Update `MainActivity` theme to native `@style/Theme.RamNotes` (`DayNight` / `NoActionBar`).
   * Remove `io.flutter.plugins.GeneratedPluginRegistrant.java`.
5. **Verify:** `./gradlew :app:assembleDebug` succeeds (with temporary placeholder `MainActivity : Activity()`).

---

## Phase 2 — Unified Kotlin Data Layer & Unit Tests
**Goal:** Replace Dart repository + `WidgetStateStore` sync queue with one Kotlin engine + JVM unit tests covering 100% of `test/domain_and_repository_test.dart`.

Create package `com.ramnotes.ram_notes.data`:
1. `Models.kt` — `AppMode`, `AppThemePreference`, `CaptureKind`, `LifecycleStage`, `NowStep`, `RunwayTimerState`, `NowCard`, `SynthesisCard`, `RecallPrompt`, `StudyState`, `HotState`, `ArchiveItem`, `parseCaptureInput(raw)`.
2. `ArchiveDatabaseHelper.kt` — `SQLiteOpenHelper` managing `archive.db` (`items` table + indices + optional FTS4). Methods: `insertOrUpdate(item)`, `searchKeepers(query, limit)`, `searchColdBuffer(query, limit)`, `countByStage()`, `deleteById(id)`, `purgeExpired(nowMs)`.
3. `HotStateStore.kt` — Thread/process-safe (`inProcessLock` + `FileLock` on `hot_state.lock`) atomic `tmp -> fd.sync() -> rename` store for `hot_state.json`.
   * Includes `LegacyMigrator` to import `ram_notes_db.json` + `widget_pending_ops.jsonl` once if present.
   * Includes `LifecycleEngine.sweep(hotState, archiveDb, nowMs)` moving Day 6+ active items to `archive.db` (`coldBuffer`) and purging Day 31+ non-keepers.
4. `RamNotesRepository.kt` — Clean single API used by `MainActivity`, `QuickCaptureActivity`, and `RamNotesWidgetProvider`:
   * All NOW card, Runway timer, Resume strip, Capture (`!` / `keep:`), Parking Lot (`keep`, `dismiss`, `promoteToNow`), Study (`synthesis`, `recall`, `gaps`, `scaffolds`), and Search/Restore/Delete operations.
   * Serialized disk writes via single background `ExecutorService`, immediate widget update via `RamNotesWidgetProvider.updateAllWidgets(context)`, and main-thread callback listeners for `MainActivity`.
5. **Unit Tests (`android/app/src/test/kotlin/...`):**
   * Port all test cases from `test/domain_and_repository_test.dart` (NOW max 3 steps, Resume strip format/parse, Runway final-5m shift & completion, `!`/`keep:` routing, Day 1–5 → Day 6 Cold Buffer → Day 31 Purge, Keepers immunity, Cold Buffer restore resetting 5-day clock, Study synthesis max 5 lines & recall max 2 prompts, legacy JSON migration).
   * Run `./gradlew :app:testDebugUnitTest`.

---

## Phase 3 — Rewire Widget & Quick-Capture Overlay
**Goal:** Connect existing native widget & overlay directly to `RamNotesRepository` / `HotStateStore` (eliminating `widget_snapshot.json` and `widget_pending_ops.jsonl`).

1. Update `RamNotesWidgetProvider.kt`:
   * Read `HotState` directly from `HotStateStore.read(context)` (and run lightweight sweep if day changed).
   * Toggle NOW step, Keep Parking item, Dismiss Parking item directly via `RamNotesRepository` / `HotStateStore` + `ArchiveDatabaseHelper`.
   * Ensure execution remains **<50 ms** on `onReceive()`.
2. Update `QuickCaptureActivity.kt`:
   * Call `RamNotesRepository.addCapture(raw)` directly (routes `!`/`keep:` straight to `archive.db`, normal captures to `hot_state.json`), refresh widget, show Toast if Keeper, `finish()`.
3. Delete obsolete `WidgetStateStore.kt` once replaced cleanly.

---

## Phase 4 — Pure Android Views UI (`MainActivity` & Dialogs)
**Goal:** Full visual and functional parity with the Flutter UI using pure `android.app.Activity` + XML layouts + `android.widget.*`.

1. **Resources (`res/`):**
   * Consolidate color palette in `res/values/colors.xml` and `res/values-night/colors.xml` (Paper & Ink tokens).
   * Add clean rounded card drawables (`bg_card_now.xml`, `bg_card_surface.xml`, `bg_pill_accent.xml`, `bg_input.xml`, `progress_runway_teal.xml`, `progress_runway_amber.xml`).
   * Add crisp XML `VectorDrawable` icons (`ic_search.xml`, `ic_tune.xml`, `ic_play.xml`, `ic_pause.xml`, `ic_replay.xml`, `ic_keep.xml`, `ic_close.xml`, `ic_bolt.xml`, `ic_arrow_up.xml`).
2. **Layouts (`res/layout/`):**
   * `activity_main.xml` (Header + OEM hint banner + `ScrollView` hosting `view_focus.xml` & `view_study.xml` toggled via `View.VISIBLE`/`View.GONE`).
   * `item_parking_lot.xml` (reused for Focus Parking Lot, Study Gaps, Study Scaffolds).
   * `dialog_search_keepers.xml`, `dialog_oem_setup.xml`, `dialog_resume_strip.xml`, `dialog_recall_prompt.xml`, `dialog_scaffold.xml`.
3. **Controllers:**
   * `MainActivity.kt`: Binds views, handles `onStart`/`onStop` `Handler` runway tick (1s interval, zero allocations), inline `EditText` commits, theme switching (`System`/`Paper`/`Ink`), and registers as listener on `HotStateStore` so widget/overlay edits reflect immediately when resuming.
   * `SearchKeepersDialog.kt`: Opens `archive.db` on demand only; enforces search-only empty state + opt-in Cold Buffer recovery + clipboard copy.
   * `OemSetupDialog.kt`: Reuses battery optimization & MIUI Autostart intent helpers + displays diagnostics.

---

## Phase 5 — Cleanup & Performance Benchmarking
**Goal:** Remove Flutter/Linux leftovers and measure cold start, RSS, and APK size on a real Android device/emulator.

1. **Remove obsolete Flutter/Linux/Dart files** (only after confirming Phase 4 parity & tests):
   * `lib/`, `test/`, `linux/`, `pubspec.yaml`, `pubspec.lock`, `analysis_options.yaml`, `.dart_tool/`, `.flutter-plugins*`, `ram_notes.iml`, `android/ram_notes_android.iml`.
   * Clean stale Flutter outputs in `build/`.
2. **Build & Verify Release APK:**
   * `./gradlew :app:testDebugUnitTest`
   * `./gradlew :app:assembleRelease` (or signed release build) — verify APK size (`ls -lh app/build/outputs/apk/release/`).
3. **Measure Real Runtime Metrics (`adb`):**
   * **Cold start:** `adb shell am force-stop com.ramnotes.ram_notes && adb shell am start -W com.ramnotes.ram_notes/.MainActivity` (target: `TotalTime` **< 100 ms**).
   * **Memory / Private RSS:** `adb shell dumpsys meminfo com.ramnotes.ram_notes` (target: `TOTAL PSS` / `Private Dirty` **~8–15 MB**).
   * **Widget & Quick Capture latency:** Test toggling checkboxes and launching `QuickCaptureActivity` from widget `+` and Quick Settings tile without `MainActivity` spawning.
