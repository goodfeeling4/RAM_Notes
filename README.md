# RAM-Notes

Low-RAM, ADHD-friendly sticky task buckets & runway timer for **Android** and **Linux**, backed by a shared WAL SQLite schema and E2E-encrypted LAN/hotspot QR sync.

## Stack
- **Android:** Pure native Kotlin (JVM 17), classic Views (`android.app.Activity`, `android.widget.*`), `SQLiteOpenHelper`, `AppWidgetProvider`, `TileService`, ZXing QR (`com.google.zxing:core`). Zero Flutter/Compose/AndroidX/Coroutines.
- **Linux:** Rust (`gtk4`, `rusqlite`, `wayland-client` + `wayland-protocols-wlr`, `p256`, `aes-gcm`, `hkdf`, `qrcode`).

## Core Features
- **Task Buckets & Subtasks:** Bucketed tasks with important flag (red dot), take-time presets, 7-day deadline horizon, and expandable subtasks.
- **Runway Timer:** `[15, 25, 45, 60]m` presets, 5-minute exit cue, Android color-wash notification + widget, Linux Wayland top-bar overlay (`--tbar`).
- **30-Day History & Tombstones:** Soft-deleted tasks retained for 30 days with restore/purge and conflict-free sync tombstones.
- **Encrypted LAN/Hotspot Sync:** QR pairing + ECDH/AES-256-GCM + ECDSA-signed sync on port `47474`.
- **Linux Wallpaper:** Renders active tasks onto desktop wallpaper (`--render-wallpaper`).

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

### Uninstall
```bash
./install-linux.sh --uninstall
# or:
ram-notes --uninstall
# or from the repo:
./linux/uninstall.sh
```

## Docs
- [Architecture](docs/00_ARCHITECTURE_DECISION_RECORD.md)
- [Data, Storage & Sync](docs/01_DATA_AND_STORAGE_SPEC.md)
- [UI & Platform Surfaces](docs/02_UI_AND_FEATURE_PARITY_SPEC.md)
- [SQLite Schema & Queries](docs/03_SQLITE_SCHEMA_AND_QUERIES.md)
- [Archive](docs/archive/)
