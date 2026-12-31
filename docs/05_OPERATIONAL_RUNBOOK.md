# 05 — Operational Runbook

This guide covers building, installing, upgrading, operating, backing up, syncing, and troubleshooting **RAM-Notes** on Linux and Android.

---

## 1. Installation & Upgrades

### Linux — Option A: Prebuilt GitHub Release (`x86_64`)
Installs binary, icon, desktop entry, and systemd user daemon under `~/.local` and `~/.config` (no `sudo` required):
```bash
curl -fsSL https://raw.githubusercontent.com/goodfeeling4/RAM_Notes/main/install-linux.sh | bash
```
- Skip enabling the background daemon: `bash install-linux.sh --no-daemon`
- Install a specific local binary: `bash install-linux.sh --from-file /path/to/ram-notes`

### Linux — Option B: Build & Install from Source
System build dependencies (Pop!_OS / Ubuntu / Debian):
```bash
sudo apt update
sudo apt install -y libgtk-4-dev libsqlite3-dev pkg-config build-essential
```
Build, test, and install:
```bash
cd linux
cargo test
./install.sh
```
`./install.sh` compiles `cargo build --release --locked` and invokes `./target/release/ram-notes --install`.

### Installed Linux File Locations
| Artifact | Path |
| :--- | :--- |
| Executable binary | `~/.local/bin/ram-notes` |
| Desktop launcher | `~/.local/share/applications/com.ramnotes.linux.desktop` |
| App icon | `~/.local/share/icons/hicolor/scalable/apps/com.ramnotes.linux.svg` |
| Systemd user service | `~/.config/systemd/user/ram-notesd.service` |

Ensure `~/.local/bin` is in `$PATH` if launching from a terminal:
```bash
export PATH="$HOME/.local/bin:$PATH"
```

### Uninstall (Preserves User Data)
```bash
ram-notes --uninstall
# or from repo:
./install-linux.sh --uninstall
```
User notes and SQLite database in `~/.local/share/ram-notes` are preserved on uninstall.

### Android — Build & Test
```bash
cd android
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleRelease
```
Release APK output: `android/app/build/outputs/apk/release/app-release.apk`.

---

## 2. Background Daemon Operations (`ram-notesd.service`)

The Linux daemon (`ram-notes --daemon`) serves two roles:
1. Listens on TCP port **`47474`** for encrypted `/pair` and `/sync` requests from paired Android devices.
2. Monitors session lock/unlock events to clear tasks from the COSMIC wallpaper while locked and restore them on unlock (when wallpaper mode is enabled).

### Service Management
```bash
systemctl --user status ram-notesd.service
systemctl --user start ram-notesd.service
systemctl --user stop ram-notesd.service
systemctl --user restart ram-notesd.service
```

### Inspecting Logs
```bash
journalctl --user -u ram-notesd.service -n 100 --no-pager
journalctl --user -u ram-notesd.service -f
```
Key log lines emitted on `stderr`:
- `apilogs listening START port=47474` — TCP listener active
- `apilogs listening ERROR port=47474 err=...` — Port bind failure (check if another `ram-notes` process is already listening)
- `apilogs listening receiving POST http://.../sync from=... status=OK` — Inbound sync succeeded

---

## 3. Data Directory, Backups & Maintenance

### Data Locations
- **Linux (`$XDG_DATA_HOME/ram-notes` or `~/.local/share/ram-notes`):**
  - `ram_notes.db` (+ `-wal`, `-shm`) — SQLite WAL database (`0600`)
  - `device_identity.json` — Local ECDSA P-256 identity keypair
  - `md_notes/<owner_id>/<file>.md` — Disk-mirrored Markdown notes
  - `wallpaper/` — Base image & rendered `Sticky.png`
- **Android:** `/data/data/com.ramnotes.ram_notes/databases/ram_notes.db`

### Safe Online Backup (While Running)
Because SQLite runs in WAL mode, never copy `ram_notes.db` alone without its `-wal` file—use `.backup`:
```bash
sqlite3 ~/.local/share/ram-notes/ram_notes.db ".backup /tmp/ram_notes_backup.db"
tar -czf ~/ram-notes-backup-$(date +%F).tar.gz \
  -C /tmp ram_notes_backup.db \
  -C ~/.local/share/ram-notes md_notes device_identity.json
rm -f /tmp/ram_notes_backup.db
```

### WAL Compaction
```bash
sqlite3 ~/.local/share/ram-notes/ram_notes.db "PRAGMA wal_checkpoint(TRUNCATE);"
```

---

## 4. LAN / Hotspot Sync Operations & Troubleshooting

### Health & Port Check
```bash
# Check local daemon listener
ss -tlnp | grep 47474
curl -s http://127.0.0.1:47474/health
```

### Firewall (UFW / firewalld)
If Android cannot reach the laptop on port `47474` over Wi-Fi or hotspot:
```bash
# UFW (Ubuntu / Pop!_OS)
sudo ufw allow 47474/tcp comment "RAM-Notes LAN Sync"
```

### Common Sync Failure Causes & Fixes
| Symptom | Cause | Resolution |
| :--- | :--- | :--- |
| **Pairing rejected / expired** | QR pairing tokens expire after `120s` (`PAIRING_TTL_MS`). | Reopen the Sync dialog (`S` / `Ctrl+L`) on Linux to mint a fresh QR and scan immediately. |
| **401 / Clock skew error** | Device clocks differ by more than `30s` (`MAX_CLOCK_SKEW_MS = 30_000`). | Enable automatic network time (NTP) on both Linux (`timedatectl set-ntp true`) and Android. |
| **Connection refused** | `ram-notesd.service` is stopped or phone/laptop are on isolated guest Wi-Fi (AP isolation). | Start `ram-notesd.service` or toggle server in Sync dialog; use a phone hotspot if router isolates clients. |
| **Untrusted / key mismatch** | Keys regenerated or device reinstalled. | Revoke the old peer in the Sync dialog (`Revoke paired device`) or click `Regenerate Keys (Unpair All)` and re-pair via QR. |

---

## 5. Desktop Wallpaper & Wayland Top-Bar Operations

### Desktop Wallpaper (COSMIC Desktop)
```bash
ram-notes --wallpaper-on          # Enable wallpaper task rendering & apply immediately
ram-notes --render-wallpaper      # One-shot render & apply to COSMIC background
ram-notes --render-wallpaper /tmp/preview.png  # Render preview PNG without touching desktop config
ram-notes --wallpaper-off         # Disable and restore clean base wallpaper
```
COSMIC background configuration paths read/updated: `~/.config/cosmic/com.system76.CosmicBackground/{v1,dark,light}/all`.

### Wayland Top-Bar Timer (`--tbar`)
Requires a Wayland compositor supporting `zwlr_layer_shell_v1` (e.g., COSMIC, Sway, Hyprland, wlroots-based compositors):
```bash
ram-notes --tbar 25    # Start 25m timer & show top-bar overlay
ram-notes --tbar stop  # Stop timer & hide overlay
ram-notes --timer      # Open standalone timer setter window
```

---

## 6. Release & CI/CD Workflow

Releases are automated via [release.yml](file:///home/shahnebaj/projects/exploring/stiky/adhdsticky/.github/workflows/release.yml):
1. Ensure tests pass on both platforms:
   ```bash
   (cd linux && cargo test)
   (cd android && ./gradlew :app:testDebugUnitTest)
   ```
2. Commit changes cleanly to `main` and create an annotated/lightweight SemVer tag `vX.Y.Z`:
   ```bash
   git tag vX.Y.Z
   git push origin main --tags
   ```
3. GitHub Actions builds:
   - `RAM-Notes-android.apk` (Android release APK)
   - `ram-notes-linux-x86_64` (Linux GTK4 release binary)
   and attaches both to the GitHub Release `vX.Y.Z`.
