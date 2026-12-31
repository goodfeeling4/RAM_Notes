# 02 — UI & Platform Surfaces Spec

## Visual System
- **Themes:** `Paper` (light) and `Ink` (dark).
- **Color Hierarchy:**
  - **Accent Blue (`#2563EB` Paper / `#3B82F6` Ink):** Active buttons, focus outlines, overdue pill count number, and deadline card ramp.
  - **Important Task Text (`#B91C1C` Paper / `#FCA5A5` Ink):** Reserved exclusively for important task titles (`is_important`).
  - **Neutral Slate (`#334155` Paper / `#CBD5E1` Ink):** Danger buttons, callout borders, and the overdue pill button background/border/clock icon (with blue count number).
  - **Timer Zones:** Green (`>50%`), Amber (`<=50%`), Red (`<=20%` or completed).

## Android Surfaces
- **`MainActivity`:** Horizontal bucket cards, task cards (important text styling, optional take-time & deadline, expandable subtasks, direct `.md` link button per task & subtask, per-bucket bottom-left overdue pill), `OverdueTasksActivity` floating popup, `MarkdownEditorActivity` (CommonMark/GFM/math/callout `.md` editor & live WebView previewer), `TaskFormBinder` editor with unsaved-edit dismissal guard, theme toggle, LAN QR Sync (`QrScanActivity` + `SyncForegroundService`), `DeletedHistoryActivity` (30-day restore/purge + unlinked `.md` bucket).
- **Home Widgets:**
  - `RamNotesWidgetProvider` + `RamNotesWidgetService` + `WidgetConfigureActivity` (per-widget bucket binding, scrollable tasks/subtasks, bottom-left overdue pill).
  - `TimerWidgetProvider` (runway timer + presets).
- **Overlays & System:** `QuickCaptureActivity` (floating add-task), `TimerSetterActivity` (scrollable timer setter), `QuickCaptureTileService` (Quick Settings tile), `TimerNotificationHelper` (progressive color-wash notification).

## Linux Surfaces & CLI (`ram-notes`)
- **GTK4 GUI (`app.rs`, `editor.rs`, `markdown_editor.rs`, `timer_window.rs`, `popup.rs`):**
  - Horizontal buckets with live drag-and-drop reordering, click/F2-to-rename titles, keyboard-focused active bucket highlight, and keyboard navigation across buckets and task cards.
  - Per-bucket bottom-left overdue pill (`button.overdue-pill-btn`) opening the per-bucket Overdue popup.
  - Modal `PopupHost` stack with `Esc` / outside-click unsaved-edit shake/hint guard.
  - Full `pulldown-cmark` Markdown editor & live split previewer (`Ctrl+B/I/K/S/F`, `Esc`, Find & Replace).
  - Task editor (`Enter` in title or `Ctrl+Enter`/`Ctrl+S` to save, `Alt+I/P/D/T/S/X/1-5`), timer popup (`Up/Down/Left/Right`, `1-4`, `T`, `X`, `Enter`), 30-day deleted history + unlinked `.md` bucket, QR Sync dialog + `ram-notesd.service` daemon controls.
- **CLI Flags:**
  - `--install [--no-daemon]`: Install binary (`~/.local/bin/ram-notes`), desktop launcher entry (`com.ramnotes.linux.desktop`), app icon (`com.ramnotes.linux.svg`), and `ram-notesd.service` user unit.
  - `--uninstall`: Remove installed binary, desktop entry, app icon, and `ram-notesd.service` (preserves user data).
  - `--timer`: Launch timer-only window.
  - `--daemon`: Run headless LAN sync + wallpaper lock/unlock daemon on port `47474`.
  - `--tbar [MINS|stop]`: Start/update or stop the Wayland top-bar timer overlay.
  - `--tbar-overlay`: Run the `zwlr_layer_shell_v1` click-through top-bar overlay process.
  - `--render-wallpaper [PATH]`: Render active tasks onto desktop wallpaper.
  - `--wallpaper-on` / `--wallpaper-off`: Enable or disable wallpaper rendering.
  - `-h`, `--help`: Print CLI usage.
