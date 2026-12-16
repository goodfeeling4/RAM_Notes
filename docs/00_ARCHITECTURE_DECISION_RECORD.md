# 00 — Architecture Decision Record (ADR)

**Status:** Accepted (2026-12-17)  
**Scope:** Android-only (`minSdk` / `targetSdk` matching modern Android; no Linux/Windows/iOS/Web).

---

## 1. Context & Constraints

We evaluated building **RAM-Notes** (a working-memory ADHD capture & focus app capped at 3–5 active cards) for:
1. **Near-zero cold start** (<80 ms full app, <50 ms widget & quick-capture overlay)
2. **Lowest possible Private Dirty RSS** (~8–15 MB)
3. **No swap / minimal zram pressure** under tight mobile RAM
4. **Zero idle background RAM** (0 MB when not on screen)
5. **Full Android OS reliability** (Home-screen `AppWidgetProvider`, Quick Settings `TileService`, translucent IME overlay, Xiaomi/HyperOS battery/autostart resilience)

---

## 2. Options Explored & Why Each Was Accepted or Rejected

### A. Current Hybrid: Flutter + Native Kotlin Widget — **REJECTED (for Main App)**
* **Why rejected:** `FlutterActivity` boots the Dart VM, AOT isolate, Impeller/Skia graphics pipeline, and `MaterialIcons-Regular.otf` (~60–120 MB RSS, ~300–800 ms cold start). It also forces a two-brain architecture (`Dart ↔ MethodChannel ↔ widget_snapshot.json ↔ widget_pending_ops.jsonl ↔ Kotlin`).
* **What we keep from it:** The native Kotlin `RamNotesWidgetProvider`, `QuickCaptureActivity`, `QuickCaptureTileService`, atomic file-write discipline, and MIUI/battery intent helpers.

### B. Rust UI Frameworks / Plain Rust on Android — **REJECTED**
* **WebView (`Tauri`, `Dioxus` WebView):** Spawns Android's Chromium `WebView` renderer (~120–250+ MB RAM across processes, slow cold start).
* **GPU Canvas (`egui`, `iced`, `Makepad`, `Slint` GL/wgpu):** Android apps still must fork from **Zygote/ART** (`NativeActivity`/`GameActivity`), and GPU-rendered Rust toolkits initialize Vulkan/GLES surfaces (~15–35 MB driver RSS), bundle their own font shaping/rasterizer, and suffer fragile Android IME/keyboard, clipboard, and inset handling. You also still need Kotlin for `RemoteViews` widgets and `TileService`.
* **Plain Rust shared library via JNI:** Unnecessary complexity for an Android-only ~1,500–2,500 LOC app whose hot state is `<4 KB`. JNI `.so` loading adds APK bloat and cold-start `dlopen` latency vs pure ART-compiled Kotlin. *(Note: Plain Rust with `softbuffer` + `tiny-skia` only shines on Linux desktop, which we dropped.)*

### C. Kotlin Multiplatform / Compose Multiplatform (`org.jetbrains.compose`) — **REJECTED**
* **Why rejected:** Desktop targets JVM + Skiko; Android pulls in Jetpack Compose runtime overhead. No desktop target exists anymore.

### D. Jetpack Compose (`androidx.compose`) — **REJECTED**
* **Why rejected:** Unlike classic OS Views, Jetpack Compose is **not** pre-loaded in Android's Zygote. It bundles Compose runtime, slot table, Kotlin Coroutines, and Material3 into the APK, increasing DEX size, private RSS (~20–45 MB), and un-warmed cold start (~100–250 ms). Similarly, **Jetpack Glance** (`androidx.glance`) is heavier than raw `RemoteViews`.

### E. **FINAL CHOICE:** Pure Kotlin + Classic Android View System (`android.app.Activity` + `android.widget.*`) — **ACCEPTED**
* **Why it wins on Android:**
  1. **Zygote Copy-on-Write Memory Sharing:** `android.widget.LinearLayout`, `TextView`, `EditText`, `CheckBox`, `ProgressBar`, `ListView`/`ScrollView`, HWUI (Skia), and system fonts are **already initialized in Zygote** and shared across all apps. Our process pays almost zero private RAM for the UI stack.
  2. **Cold Start ~30–80 ms:** Proven already by `QuickCaptureActivity.kt` in this repo.
  3. **Private RSS ~8–15 MB:** ~5–10× lower than Flutter and lower than Rust GPU canvases or Compose.
  4. **Tiny APK (~300 KB – 1.2 MB)** with R8 full-mode shrinking (`isMinifyEnabled = true`, `isShrinkResources = true`).
  5. **Single Brain:** One Kotlin codebase directly reads/writes the unified store—deleting `MethodChannel`, `widget_snapshot.json`, and `widget_pending_ops.jsonl` sync queues.

---

## 3. Final Approved Stack

| Layer | Choice | Details |
| :--- | :--- | :--- |
| **Language** | **Kotlin** (JVM 17 bytecode, R8 minified) | Only `kotlin-stdlib`; no `kotlinx-coroutines` |
| **UI Toolkit** | **Android View System** (`android.app.Activity`, `android.widget.*`, XML layouts) | No `AppCompatActivity`, no `FragmentActivity`, no `Material Components`, no `Compose` |
| **Theme** | `@android:style/Theme.DeviceDefault.DayNight` (customized via `values/` & `values-night/`) | Native light ("Paper") / dark ("Ink") / system switching via `UiModeManager` / `recreate()` |
| **Icons** | Inline XML `VectorDrawable`s (`res/drawable/ic_*.xml`) | Zero icon font `.ttf`/`.otf` (~1–2 KB total) |
| **Hot State** | Single `<4 KB` atomic file (`hot_state.json`) | Holds `NOW` card, Runway timer, ≤4 Parking Lot items, Study card/gaps/scaffolds; loads in <1 ms in 1 page |
| **Cold / Archive DB** | Built-in `android.database.sqlite.SQLiteOpenHelper` (`archive.db`) | Holds Keepers (permanent) + Cold Buffer (Days 6–30); **zero bytes loaded at app startup**, queried on disk only when Search opens or during Day-6/Day-31 sweep |
| **Async / Timer** | Single `ExecutorService` (1 thread for disk I/DB) + `Handler(Looper.getMainLooper())` | `Handler` ticks runway timer **only** while `MainActivity` is in foreground (`onStart`..`onStop`) |
| **Widget & Overlay** | `AppWidgetProvider` (`RemoteViews`) + `QuickCaptureActivity` + `QuickCaptureTileService` | Direct in-process reads/writes to `HotStateStore` & `ArchiveDatabaseHelper` |

---

## 4. STRICT "WHAT TO AVOID" (Anti-Patterns)

Next sessions MUST NOT introduce any of the following:

1. **NO Cross-Platform / Desktop code:** Do not add Linux, Windows, macOS, Flutter, Dart, Rust, C++ NDK, or WebView code.
2. **NO Heavy AndroidX / Jetpack Libraries:**
   * **NO** `androidx.compose.*` or `androidx.glance.*`
   * **NO** `androidx.appcompat:appcompat` or `com.google.android.material:material`
   * **NO** `androidx.room`, `androidx.work:work-runtime`, `androidx.navigation`, `androidx.lifecycle:lifecycle-viewmodel-ktx`, `dagger/hilt`, `koin`, `retrofit`, `gson`, `moshi`
   * **NO** `kotlinx-coroutines` (adds ~1–2 MB DEX + thread-pool/dispatcher machinery for what 1 `ExecutorService` + `Handler` handles in 15 lines)
   * **NO** `RecyclerView` unless needed (for ≤4 Parking Lot items and ≤50 search results, a simple `LinearLayout` or built-in `android.widget.ListView` avoids pulling in `androidx.recyclerview`)
3. **NO `mlock()` or Foreground Services:** Keep private dirty RSS <15 MB instead of pinning memory or keeping persistent background services alive (which cause battery drain, persistent notifications, and Xiaomi/HyperOS kills).
4. **NO Loading Full Archive at Startup:** Keepers & Cold Buffer live in SQLite (`archive.db`), never deserialized into `MainActivity` memory on cold boot.
5. **NO Over-Engineering / Product Scope Creep:**
   * Strictly **no** rich-text editor, folders, nested hierarchies, tags, analytics dashboards, weekly reviews, or loud/un-dismissable alarms.
   * Keep the `3–5` visible active card cap intact.
