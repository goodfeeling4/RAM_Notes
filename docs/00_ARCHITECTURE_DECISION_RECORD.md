# 00 — Architecture Decision Record

**Status:** Accepted & Implemented (2026-12-17) · **Scope:** Android-only (`minSdk 26`, `targetSdk 35`)

## Decision: Pure Kotlin + Classic Android View System
- **Goals:** Fast cold start, minimal Private Dirty RSS, zero idle background RAM, reliable home widget & Quick Settings tile.
- **Why Classic Views:** `android.app.Activity`, `android.widget.*`, HWUI, and system fonts are pre-loaded in Android's Zygote and shared via Copy-on-Write. R8 full-mode shrinking (`isMinifyEnabled = true`, `isShrinkResources = true`) yields a ~102 KB release APK.
- **Rejected:** Flutter/Dart VM, WebView, GPU-canvas Rust UI, JNI `.so` overhead, Jetpack Compose/Glance, AppCompat/Material, Room/WorkManager/Coroutines.

## Approved Stack & Rules
| Layer | Choice |
| :--- | :--- |
| **UI** | `android.app.Activity` + `android.widget.*` + XML layouts + `Theme.DeviceDefault` + XML `VectorDrawable`s |
| **Hot State** | `<4 KB` atomic `hot_state.json` (`NOW` card, timer, ≤4 Parking Lot, Study card/gaps/scaffolds) |
| **Archive** | Lazy `SQLiteOpenHelper` (`archive.db`) — opened only on Search or Day-6/31 sweep |
| **Timer** | `Handler(Looper.getMainLooper())` ticking only while `MainActivity` is foregrounded (`onStart..onStop`) |
| **Widget / Overlay** | `RamNotesWidgetProvider` + `QuickCaptureActivity` + `QuickCaptureTileService` sharing `RamNotesRepository` |

**Avoid:** Persistent background services, `WorkManager`, `mlock()`, AndroidX/Compose/Coroutines, loading archive at startup, folders/tags/rich-text/alarms.
