# 00 — Architecture Decision Record

**Scope:** Android (`minSdk 26`, `targetSdk 35`) + Linux (GTK4 / Wayland)

## Core Decisions
- **Minimal RAM & Cold Start:** No Flutter/Dart VM, WebView, Electron, Compose/Glance, AppCompat/Material, Room, or Coroutines.
- **Shared Data Model:** Android (`SQLiteOpenHelper`, `DB_VERSION = 8`) and Linux (`rusqlite`) share the same `ram_notes.db` WAL schema and field-level LWW merge semantics.
- **0%-CPU Idle Sync:** Passive TCP listener on port `47474` (`SyncForegroundService` on Android; `ram-notes --daemon` / `ram-notesd.service` on Linux). Linux GUI/overlays detect cross-process writes via `PRAGMA data_version`.

## Platform Stack
| Layer | Android | Linux |
| :--- | :--- | :--- |
| **UI** | `Activity` + `android.widget.*` + XML | `gtk4` (`v4_14`) + Cairo/Pango |
| **Storage** | `SQLiteOpenHelper` (`ram_notes.db`, WAL) | `rusqlite` (`ram_notes.db`, WAL, `0600`) |
| **Overlay / Surface** | `AppWidgetProvider`, `TileService`, `TimerNotificationHelper` | `zwlr_layer_shell_v1` (`--tbar-overlay`), `--render-wallpaper` |
| **Crypto / QR** | Android KeyStore + `com.google.zxing:core` | `p256`, `aes-gcm`, `hkdf`, `sha2`, `qrcode` |
