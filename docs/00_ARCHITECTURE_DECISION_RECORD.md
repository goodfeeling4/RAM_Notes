# 00 — Architecture Decision Record

**Scope:** Android (`minSdk 26`, `targetSdk 35`) + Linux (GTK4 / Wayland)

## Core Decisions
- **Minimal RAM & Cold Start:** No Flutter/Dart VM, WebView-based app shell, Electron, Compose/Glance, AppCompat/Material, Room, or Coroutines.
- **Shared Data Model:** Android (`SQLiteOpenHelper`, `DB_VERSION = 13`) and Linux (`rusqlite`, `SCHEMA_VERSION = 13`) share the same `ram_notes.db` WAL schema, field-level LWW merge semantics, and tombstone types.
- **0%-CPU Idle Sync:** Passive TCP listener on port `47474` (`SyncForegroundService` on Android; `ram-notes --daemon` / `ram-notesd.service` on Linux). Linux GUI/overlays detect cross-process writes via `PRAGMA data_version` and filesystem `.md` fingerprints.
- **Keyboard-First Linux UX & Modal Safety:** Linux modals share a `PopupHost` overlay stack (`popup.rs`) with unsaved-edit dismissal protection, paired with window-capture keyboard navigation across buckets, tasks, popups, timer, and Markdown editor.

## Platform Stack
| Layer | Android | Linux |
| :--- | :--- | :--- |
| **UI** | `Activity` + `android.widget.*` + XML | `gtk4` (`v4_14`) + Cairo/Pango |
| **Storage** | `SQLiteOpenHelper` (`ram_notes.db`, WAL) | `rusqlite` (`ram_notes.db`, WAL, `0600`) |
| **Overlay / Surface** | `AppWidgetProvider`, `TileService`, `TimerNotificationHelper` | `zwlr_layer_shell_v1` (`--tbar-overlay`), COSMIC `--render-wallpaper` |
| **Crypto / QR** | Android KeyStore + `com.google.zxing:core` | `p256`, `aes-gcm`, `hkdf`, `sha2`, `qrcode` |
| **Markdown** | Custom `MarkdownEngine` + WebView preview | `pulldown-cmark` + GTK `TextView` live preview |
