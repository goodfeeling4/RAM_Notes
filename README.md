# RAM-Notes

Low-RAM, ADHD-friendly sticky task buckets, Markdown workspace, & runway timer for **Android** and **Linux**, backed by a shared WAL SQLite schema (`DB_VERSION = 13`) and E2E-encrypted LAN/hotspot QR sync.

## Stack
- **Android:** Pure native Kotlin (JVM 17), classic Views (`android.app.Activity`, `android.widget.*`), `SQLiteOpenHelper`, `AppWidgetProvider`, `TileService`, ZXing QR (`com.google.zxing:core`). Zero Flutter/Compose/AndroidX/Coroutines.
- **Linux:** Rust (`gtk4`, `rusqlite`, `pulldown-cmark`, `wayland-client` + `wayland-protocols-wlr`, `p256`, `aes-gcm`, `hkdf`, `qrcode`).

## Core Features
- **Task Buckets & Subtasks:** Bucketed tasks with drag-and-drop column reordering, Important task styling, optional duration & 7-day urgency deadline ramp, per-bucket bottom-left Overdue popup, expandable subtasks, and pinned-task protection.
- **Markdown Workspace:** Direct `.md` attachment per task and subtask with disk mirroring (`md_notes/`), live split preview, LaTeX-to-Unicode math, and Find & Replace.
- **Keyboard-Driven Linux UI:** Full keyboard navigation across buckets (`Left`/`Right`, `1`–`9`), task cards (`Up`/`Down`/`J`/`K`, `Enter`/`E`, `P`, `M`, `Space`/`V`, `Del`), global shortcuts (`N`, `B`, `F2`, `O`, `T`, `H`, `S`), and `Enter`-to-save in task popups.
- **Runway Timer:** Frequent duration chips (`[15, 25, 45, 60]m` defaults), 5-minute exit cue, Android color-wash notification + widget, Linux Wayland top-bar overlay (`--tbar`).
- **30-Day History & Tombstones:** Soft-deleted tasks and unlinked `.md` files retained for 30 days with restore/purge and conflict-free sync tombstones.
- **Encrypted LAN/Hotspot Sync:** QR pairing + ECDH/AES-256-GCM + ECDSA-signed sync on port `47474`.
- **Linux Wallpaper:** Renders active tasks onto desktop wallpaper (`--render-wallpaper`) with lock/logout privacy via `ram-notesd.service`.

## Build & Test
- **Android:**
  ```bash
  cd android
  ./gradlew :app:testDebugUnitTest
  ./gradlew :app:assembleRelease
  ```
- **Linux:**
  ```bash
  cd linux
  cargo test
  cargo build --release
  ```

## Linux Installation (Pop!_OS / Ubuntu / Debian)

### Quick Install from GitHub Releases (Recommended)
```bash
curl -fsSL https://raw.githubusercontent.com/goodfeeling4/RAM_Notes/main/install-linux.sh | bash
```
Or download [`install-linux.sh`](install-linux.sh) and run:
```bash
bash install-linux.sh
```
This downloads the latest `ram-notes-linux-x86_64` release binary from GitHub and installs:
- Binary: `~/.local/bin/ram-notes`
- Desktop entry: `~/.local/share/applications/com.ramnotes.linux.desktop`
- App icon: `~/.local/share/icons/hicolor/scalable/apps/com.ramnotes.linux.svg`
- User daemon: `~/.config/systemd/user/ram-notesd.service` (pass `--no-daemon` to skip enabling the daemon)

### Build & Install from Source
```bash
sudo apt update
sudo apt install -y libgtk-4-dev libsqlite3-dev pkg-config build-essential
cd linux
./install.sh
```
Or run the Rust binary installer directly:
```bash
cd linux
cargo build --release --locked
./target/release/ram-notes --install
```

### Launch in Linux (Super key)
Press the **Super** (Windows) key, type `RAM-Notes`, and press **Enter** (also searchable by `hram`, `notes`, `sticky`, `timer`, or `todo`).

### Linux CLI Quick Reference
- `ram-notes` — Launch desktop app
- `ram-notes --timer` — Launch timer-only window
- `ram-notes --daemon` — Run LAN sync + wallpaper lock/unlock daemon (`47474`)
- `ram-notes --tbar [MINS|stop]` — Start/update or stop Wayland top-bar timer overlay
- `ram-notes --wallpaper-on` / `--wallpaper-off` / `--render-wallpaper [PATH]` — Control desktop wallpaper task rendering
- `ram-notes --install [--no-daemon]` / `--uninstall` — Install or remove desktop integration

### Uninstall
```bash
./install-linux.sh --uninstall
# or:
ram-notes --uninstall
# or from the repo:
./linux/uninstall.sh
```

## Docs
- [Architecture Decision Record](docs/00_ARCHITECTURE_DECISION_RECORD.md)
- [Data, Storage & Sync Spec](docs/01_DATA_AND_STORAGE_SPEC.md)
- [UI & Platform Surfaces Spec](docs/02_UI_AND_FEATURE_PARITY_SPEC.md)
- [SQLite Schema & Queries](docs/03_SQLITE_SCHEMA_AND_QUERIES.md)
- [Full System Explanation & Keyboard Reference](docs/04_FULL_EXPLANATION.md)
- [Operational Runbook](docs/05_OPERATIONAL_RUNBOOK.md)
- [Archive](docs/archive/)
