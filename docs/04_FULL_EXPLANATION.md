# 04 — Full System Explanation

RAM-Notes is a dual-platform (**Linux + Android**) ADHD-friendly sticky task board, Markdown note workspace, and runway focus timer designed for **minimal memory overhead, instant startup, offline-first durability, and zero-cloud encrypted peer-to-peer sync**.

---

## 1. Design Philosophy & Runtime Architecture

| Principle | How It Is Implemented |
| :--- | :--- |
| **Low-RAM Native UI** | Linux uses pure Rust + **GTK4 (`v4_14`)** + Cairo/Pango. Android uses pure **Kotlin** + classic XML `View`s (`Activity`, `AppWidgetProvider`, `TileService`). Zero Electron, WebView app shell, Flutter, Compose, or Coroutines. |
| **Single Source of Truth** | Both platforms persist into an identical **SQLite WAL** schema (`ram_notes.db`, `user_version = 13`). |
| **0%-CPU Idle Sync** | Background sync uses a passive TCP listener on port `47474` (`ram-notesd.service` on Linux, `SyncForegroundService` on Android) with no cloud polling. |
| **Cross-Process Live Refresh** | Linux GUI (`app.rs`), top-bar overlay (`tbar.rs`), and daemon (`sync.rs`) poll `PRAGMA data_version` and `.md` disk fingerprints so any external edit or sync updates open surfaces within ~400ms. |
| **Keyboard-First Desktop UX** | All Linux windows, boards, task cards, popups, timer wheels, and Markdown editor panes are operable without touching the mouse. |

### Linux Module Map (`linux/src/`)
- `main.rs` — CLI dispatcher (`--install`, `--uninstall`, `--daemon`, `--timer`, `--tbar`, `--tbar-overlay`, `--render-wallpaper`, `--wallpaper-on/off`, `--help`).
- `app.rs` — Main GTK4 window, bucket board, live drag-and-drop bucket reordering, task cards, per-bucket Overdue popup, 30-day History view, LAN Sync dialog, and window-capture keyboard navigation.
- `popup.rs` — Shared modal overlay stack (`PopupHost` / `PopupHandle`) handling scrim clicks, `Esc` routing (`on_escape`), and dirty-state shake/hint nudging so unsaved edits are never silently lost.
- `editor.rs` — Task Add/Edit popup (bucket transfer, title, optional duration, description, Important/Pin flags, subtask editor with duration budget validation, quick deadline chips, inline calendar & 24h time pickers).
- `markdown_editor.rs` — Standalone Markdown editor & live split previewer (`pulldown-cmark`) with LaTeX-to-Unicode math formatting, checkbox toggling, Find & Replace, `.md` import/export, and disk mirroring.
- `timer_window.rs` — Scroll/keyboard-driven Hour & Minute wheels, 4 dynamic frequent duration presets, start/stop controls, and `--tbar` floating overlay toggle.
- `tbar.rs` — Wayland `zwlr_layer_shell_v1` top-bar ambient runway timer overlay (click-through edge bar showing remaining fraction & Green/Amber/Red zone).
- `wallpaper.rs` — In-process Cairo/Pango desktop wallpaper renderer for COSMIC desktop with lock/logout privacy (cleans tasks when screen locks, restores on unlock).
- `models.rs` — CRDT/LWW domain structs, sorting, urgency level calculation, overdue partitioning, retention & purge rules, and Android-compatible JSON/SQLite serialization.
- `storage.rs` — SQLite WAL persistence (`0600`), schema migration (`SCHEMA_VERSION = 13`), disk `.md` mirroring/ingestion, and trusted peer / nonce replay tables.
- `crypto.rs` & `sync.rs` — Device identity (`ECDSA P-256`), pairing (`ECDH P-256` + `HKDF-SHA256`), encrypted sync (`AES-256-GCM`), replay protection (`seen_nonces`, `MAX_CLOCK_SKEW_MS = 30_000`), and systemd user service helpers.
- `install.rs` — Self-contained `--install` / `--uninstall` installer embedding the SVG app icon, `.desktop` entry, and `ram-notesd.service` unit.

---

## 2. Domain Model & Task Lifecycle

### Buckets (`TaskBucket`)
- By default, a single `"Task Bucket"` (`bucket_default`) exists. Users can create, rename (click or `F2`), drag-and-drop reorder, and delete non-default buckets (blocked if a bucket contains a pinned task).
- **Bucket Ordering:** Uses `sort_order` + `order_updated_at_ms` LWW so reordered columns sync identically across devices.

### Tasks (`TaskNote`)
- **Optional Duration & Deadline:** Both `take_time_minutes` and `deadline_at_ms` default to `0` (unset) unless explicitly chosen. Tasks with explicit duration/deadline sort ahead of unset tasks.
- **Urgency Visual Ramp (Levels `0..10`):** Tasks with upcoming deadlines gradually brighten from card surface (`0`) toward full white (`10`) over a 7-day horizon (`deadline-level-0` .. `deadline-level-10`, switching to dark text `.deadline-dark-text` when contrast requires).
- **Important vs. Overdue Colors:**
  - `is_important = true` renders the task title in red (`#B91C1C` Paper / `#FCA5A5` Ink).
  - Overdue / danger controls use neutral slate (`#334155` Paper / `#CBD5E1` Ink) so important tasks retain visual priority.
  - The per-bucket bottom-left overdue pill displays a neutral slate clock icon with a **blue overdue count** (`#2563EB` Paper / `#3B82F6` Ink).
- **Overdue Partitioning:** Any task with `deadline_at_ms > 0 && deadline_at_ms <= now_ms` moves out of the main upcoming list into that bucket's bottom-left **Overdue popup** (`overdue_tasks`), keeping main cards focused on upcoming work.
- **Pinning (`is_pinned`):** Pinned tasks sort first, cannot be deleted, and are protected from 30-day history auto-purge until unpinned.

### Subtasks (`SubTask`)
- Subtasks support optional `take_time_minutes` and independent `.md` note links.
- When the parent task has a manually set duration (`manual_take_time = true`), subtask durations are validated so their sum never exceeds the parent task's total duration.
- Subtasks sort unchecked-first, then by duration (`take_time_minutes`), then creation order.

### Markdown Notes & Disk Mirroring
- Every task and subtask can link a `.md` file stored in SQLite (`md_file_name`, `md_content`, `md_updated_at_ms`) and mirrored to `<data_dir>/md_notes/<owner_id>/<md_file_name>`.
- Edits made externally on disk to mirrored `.md` files are automatically ingested into SQLite on the next fingerprint check and synced to paired devices.
- Unlinked or orphaned `.md` files move into `unlinked_md_history` (visible in the History view's left-hand lavender/indigo column) with 30-day retention, pinning, restore, and purge support.

### 30-Day Deleted History
- Deleting a task moves it into `deleted_history` for `30` days (`HISTORY_RETENTION_DAYS = 30`).
- Tasks can be restored back to their original bucket (recreating the bucket if needed) or permanently purged (recording a `purged_tasks` tombstone so deleted items do not resurrect during LAN sync).

---

## 3. Runway Timer & Ambient Surfaces

- **Duration Selection:** Scrollable Hour (`0..23`) and Minute (`0..59`) wheels plus 4 most-frequently-used duration presets persisted via usage history (`[15, 25, 45, 60]m` defaults).
- **Color Zones & Exit Cue:**
  - **Green:** `> 50%` remaining
  - **Amber:** `<= 50%` remaining
  - **Red:** `<= 20%` remaining (or within the final 5 minutes, `FINAL_EXIT_CUE_SECONDS = 300`, and when expired)
- **Linux Top-Bar Overlay (`--tbar-overlay`):** Uses Wayland `zwlr_layer_shell_v1` to draw a lightweight, click-through top-screen spectrum bar tracking remaining fraction.
- **Linux Desktop Wallpaper (`--render-wallpaper`):** Renders pinned/upcoming/overdue task columns onto a clean base wallpaper (`Sticky.png`) for COSMIC Desktop (`~/.config/cosmic/com.system76.CosmicBackground`). When `ram-notes --daemon` runs, D-Bus/session lock detection automatically switches to the clean wallpaper when locked/logged out and re-renders tasks upon unlock.

---

## 4. End-to-End Encrypted LAN / Hotspot Sync

All sync runs directly over TCP port `47474` on local Wi-Fi or a phone hotspot—no internet or external server is required.

1. **Identity:** Each device generates an **ECDSA P-256** signing keypair (`device_identity.json` on Linux, Android KeyStore on Android) and derives a `device_id`.
2. **QR Pairing (`POST /pair`):**
   - Laptop generates a 2-minute (`120_000ms`) one-time pairing token + ephemeral/persisted **ECDH P-256** public key encoded in the QR code.
   - Phone scans the QR, verifies the token, performs ECDH key agreement + **HKDF-SHA256** to derive a 256-bit shared AES key, and posts its own public keys back to `/pair`.
   - Both sides store the peer in `trusted_peers`.
3. **Encrypted Bidirectional Merge (`POST /sync`):**
   - Payload is serialized `HotState` encrypted with **AES-256-GCM** using the per-peer `shared_key_b64`.
   - Request headers carry `X-Device-Id`, `X-Sync-Ts`, `X-Sync-Nonce`, and `X-Sync-Sig` (ECDSA P-256 signature over method, path, timestamp, nonce, and ciphertext digest).
   - Receiver enforces `|now - ts| <= 30_000ms` (`MAX_CLOCK_SKEW_MS`) and rejects replayed nonces via SQLite `seen_nonces`.
   - Receiver merges incoming state using field-level LWW + tombstones, saves atomically to SQLite, and returns the merged state encrypted and signed in the HTTP response so both devices converge in one round trip.

---

## 5. Linux Keyboard-Driven Reference

### Main Board (`app.rs`)
Global shortcuts are captured at the `ApplicationWindow` level, so they work immediately on startup and after popups close. Single-key shortcuts automatically pause while typing inside a bucket title `Entry` or any open modal popup.

| Shortcut | Action |
| :--- | :--- |
| `Left` / `Right` | Switch active/focused bucket (blue border highlight) and scroll into view |
| `1` – `9` | Jump focus directly to bucket 1–9 |
| `Up` / `Down` or `K` / `J` | Move focus between task cards inside the active bucket (and inside the Overdue popup) |
| `N` or `Ctrl+N` | Open **Add Task** popup in the focused bucket |
| `B` or `Ctrl+Shift+N` | Create a new bucket and immediately select its title for typing |
| `F2` | Rename the focused bucket inline (`Enter` saves, `Esc` cancels) |
| `O` or `Ctrl+O` | Open the focused bucket's **Overdue** popup |
| `T` or `Ctrl+T` | Open **Focus Timer** popup |
| `H` or `Ctrl+H` | Toggle **30-Day Deleted History** (`Esc` exits back to buckets) |
| `S` or `Ctrl+L` | Open **Direct Hotspot / LAN Sync** dialog |
| `Ctrl+Shift+T` | Toggle **Paper** (light) / **Ink** (dark) theme |

### Focused Task Card
| Shortcut | Action |
| :--- | :--- |
| `Enter` or `E` | Edit task (or `Enter` / `R` in History to restore task) |
| `P` | Pin / unpin task (preserves focus on the task) |
| `M` | Open linked Markdown `.md` editor & preview |
| `Space` or `V` | Expand / collapse description & subtasks |
| `Delete` or `BackSpace` | Delete task to 30-day history (or permanently purge in History), moving focus to the next task |

### Task Add / Edit Popup (`editor.rs`)
| Shortcut | Action |
| :--- | :--- |
| `Enter` (in Title, Important, or Pin) | **Save task** immediately |
| `Ctrl+Enter` or `Ctrl+S` | **Save task** from any field (including Description & Subtasks) |
| `Tab` / `Shift+Tab` | Move cleanly across all fields (including out of Description) |
| `Enter` (in Subtask input) | Add or save subtask and stay in Subtask input |
| `Alt+I` / `Alt+P` | Toggle **Important** / **Pin task** |
| `Alt+S` | Focus Subtask input |
| `Alt+D` / `Alt+T` | Toggle & focus Date calendar / 24h Time picker |
| `Alt+1` – `Alt+5` | Apply quick deadline chip (`+1h`, `+3h`, `+1d`, `+3d`, `+7d`) |
| `Alt+X` / `Alt+BackSpace` | Clear deadline |
| `Esc` | Cancel active subtask edit → close open date/time picker → dismiss popup (nudges if unsaved changes exist) |

### Focus Timer (`timer_window.rs`)
| Shortcut | Action |
| :--- | :--- |
| `Up` / `Down` (`K` / `J`, `+` / `-`, `PgUp` / `PgDn`) | Step focused Hours or Minutes wheel (`±1` or `±5`) |
| `Left` / `Right` | Switch between Hours and Minutes wheels |
| `1` – `4` | Select one of the 4 frequent preset chips |
| `Enter` / `Ctrl+Enter` / `Ctrl+S` | Start timer and close popup |
| `T` | Toggle floating Wayland top-bar timer (`--tbar`) |
| `X` / `Delete` / `BackSpace` | Stop / reset timer |
| `Esc` | Close timer popup (or hide `--timer` window) |

### Markdown Editor (`markdown_editor.rs`) & Sync Dialog
| Context | Shortcut | Action |
| :--- | :--- | :--- |
| **Markdown Editor** | `Ctrl+S` | Save note & mirror to disk |
| **Markdown Editor** | `Ctrl+B` / `Ctrl+I` / `Ctrl+K` | Bold / Italic / Link wrap selection |
| **Markdown Editor** | `Ctrl+F` | Open Find & Replace (`Enter` next, `Shift+Enter` prev, `Enter` in Replace replaces one) |
| **Markdown Editor** | `Tab` / `Shift+Tab` | Indent / unindent line |
| **Markdown Editor** | `Esc` | Close Find bar if visible, otherwise close editor (auto-saves if dirty) |
| **LAN Sync Dialog** | `Enter` (in Peer IP field) | Sync now with peer |
