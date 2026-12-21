# 02 — UI & Platform Surfaces Spec

## Visual System
- **Themes:** `Paper` (light) and `Ink` (dark).
- **Accents:** Urgency/deadline blue (`#2563EB`), important red dot (`ic_important_dot`), timer zones (Green `>50%`, Amber `<=50%`, Red `<=20%` or completed).

## Android Surfaces
- **`MainActivity`:** Bucket list, task cards (important red dot, take-time, deadline, expandable subtasks, direct `.md` link button per task & subtask), `MarkdownEditorActivity` (full CommonMark/GFM/math/callout `.md` editor & live WebView previewer), `TaskFormBinder` editor, theme toggle, LAN QR Sync (`QrScanActivity` + `SyncForegroundService`), `DeletedHistoryActivity` (30-day restore/purge).
- **Home Widgets:**
  - `RamNotesWidgetProvider` + `RamNotesWidgetService` + `WidgetConfigureActivity` (per-widget bucket binding, scrollable tasks/subtasks).
  - `TimerWidgetProvider` (runway timer + presets).
- **Overlays & System:** `QuickCaptureActivity` (floating add-task), `TimerSetterActivity` (scrollable timer setter), `QuickCaptureTileService` (Quick Settings tile), `TimerNotificationHelper` (progressive color-wash notification).

## Linux Surfaces & CLI (`ram-notes`)
- **GTK4 GUI (`app.rs`, `editor.rs`, `markdown_editor.rs`, `timer_window.rs`):** Buckets, tasks, subtasks, direct `.md` link button on every task & subtask opening full `pulldown-cmark` Markdown editor & live split previewer, task editor (important checkbox, take-time, deadline, subtasks), timer popup, 30-day deleted history, QR Sync dialog + `ram-notesd.service` daemon controls.
- **CLI Flags:**
  - `--install [--no-daemon]`: Install binary (`~/.local/bin/ram-notes`), desktop launcher entry (`com.ramnotes.linux.desktop`), app icon (`com.ramnotes.linux.svg`), and `ram-notesd.service` user unit.
  - `--uninstall`: Remove installed binary, desktop entry, app icon, and `ram-notesd.service` (preserves user data).
  - `--timer`: Launch timer-only window.
  - `--daemon`: Run headless LAN sync server on port `47474`.
  - `--tbar [mins|stop]`: Start/update or stop the Wayland top-bar timer overlay.
  - `--tbar-overlay`: Run the `zwlr_layer_shell_v1` click-through top-bar overlay process.
  - `--render-wallpaper [path]`: Render active tasks onto desktop wallpaper.
  - `--wallpaper-on` / `--wallpaper-off`: Enable or disable wallpaper rendering.
  - `-h`, `--help`: Print CLI usage.
