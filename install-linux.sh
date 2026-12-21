#!/usr/bin/env bash
set -euo pipefail

REPO="goodfeeling4/RAM_Notes"
ASSET_NAME="ram-notes-linux-x86_64"
DEFAULT_DOWNLOAD_URL="https://github.com/${REPO}/releases/latest/download/${ASSET_NAME}"
DOWNLOAD_URL="${RAM_NOTES_DOWNLOAD_URL:-$DEFAULT_DOWNLOAD_URL}"
APP_ID="com.ramnotes.linux"
DAEMON_SERVICE="ram-notesd.service"

INSTALL_DAEMON=1
UNINSTALL=0
FROM_FILE=""

print_help() {
    cat <<'EOF'
RAM-Notes Linux Installer

Downloads the latest Linux release binary from GitHub Releases and installs
RAM-Notes as a normal desktop application (Super key + App Launcher search).

USAGE:
  install-linux.sh [OPTIONS]

OPTIONS:
  --no-daemon           Install app & launcher without enabling ram-notesd.service
  --from-file <PATH>    Install from a local ram-notes binary instead of downloading
  --uninstall           Remove installed binary, launcher entry, icon, and service
  -h, --help            Show this help message

ENVIRONMENT:
  RAM_NOTES_DOWNLOAD_URL  Override the release binary URL
EOF
}

while [ $# -gt 0 ]; do
    case "$1" in
        -h|--help)
            print_help
            exit 0
            ;;
        --no-daemon)
            INSTALL_DAEMON=0
            shift
            ;;
        --uninstall)
            UNINSTALL=1
            shift
            ;;
        --from-file)
            if [ $# -lt 2 ] || [ -z "${2:-}" ]; then
                echo "Error: --from-file requires a file path." >&2
                exit 1
            fi
            FROM_FILE="$2"
            shift 2
            ;;
        *)
            echo "Error: Unknown option '$1'. Run with --help for usage." >&2
            exit 1
            ;;
    esac
done

if [ -z "${HOME:-}" ]; then
    echo "Error: HOME environment variable is not set." >&2
    exit 1
fi

BIN_DIR="${HOME}/.local/bin"
BIN_PATH="${BIN_DIR}/ram-notes"
DATA_HOME="${XDG_DATA_HOME:-$HOME/.local/share}"
CONFIG_HOME="${XDG_CONFIG_HOME:-$HOME/.config}"
APPS_DIR="${DATA_HOME}/applications"
DESKTOP_PATH="${APPS_DIR}/${APP_ID}.desktop"
HICOLOR_DIR="${DATA_HOME}/icons/hicolor"
ICON_PATH="${HICOLOR_DIR}/scalable/apps/${APP_ID}.svg"
SERVICE_DIR="${CONFIG_HOME}/systemd/user"
SERVICE_PATH="${SERVICE_DIR}/${DAEMON_SERVICE}"

refresh_desktop_caches() {
    if command -v update-desktop-database >/dev/null 2>&1; then
        update-desktop-database "$APPS_DIR" >/dev/null 2>&1 || true
    fi
    if [ -f "${HICOLOR_DIR}/index.theme" ]; then
        if command -v gtk-update-icon-cache >/dev/null 2>&1; then
            gtk-update-icon-cache -f -t "$HICOLOR_DIR" >/dev/null 2>&1 || true
        elif command -v gtk4-update-icon-cache >/dev/null 2>&1; then
            gtk4-update-icon-cache -f -t "$HICOLOR_DIR" >/dev/null 2>&1 || true
        fi
    fi
    if command -v xdg-desktop-menu >/dev/null 2>&1; then
        xdg-desktop-menu forceupdate >/dev/null 2>&1 || true
    fi
}

if [ "$UNINSTALL" -eq 1 ]; then
    if command -v systemctl >/dev/null 2>&1; then
        systemctl --user disable --now "$DAEMON_SERVICE" >/dev/null 2>&1 || true
    fi
    removed=0
    for target in "$SERVICE_PATH" "$DESKTOP_PATH" "$ICON_PATH" "$BIN_PATH"; do
        if [ -e "$target" ] || [ -L "$target" ]; then
            rm -f "$target"
            echo "Removed: $target"
            removed=$((removed + 1))
        fi
    done
    if command -v systemctl >/dev/null 2>&1; then
        systemctl --user daemon-reload >/dev/null 2>&1 || true
    fi
    refresh_desktop_caches
    if [ "$removed" -eq 0 ]; then
        echo "RAM-Notes is not currently installed in ~/.local."
    fi
    echo "User notes & database preserved at: ${DATA_HOME}/ram-notes"
    exit 0
fi

OS_NAME="$(uname -s)"
if [ "$OS_NAME" != "Linux" ]; then
    echo "Error: This installer is for Linux only (detected: ${OS_NAME})." >&2
    exit 1
fi

ARCH_NAME="$(uname -m)"
if [ -z "$FROM_FILE" ] && [ "$ARCH_NAME" != "x86_64" ] && [ "$ARCH_NAME" != "amd64" ]; then
    echo "Error: Prebuilt GitHub release binaries are x86_64 only (detected: ${ARCH_NAME})." >&2
    echo "Please build from source using linux/install.sh instead." >&2
    exit 1
fi

TMP_DIR="$(mktemp -d)"
cleanup() {
    rm -rf "$TMP_DIR"
}
trap cleanup EXIT

TMP_BIN="${TMP_DIR}/${ASSET_NAME}"

if [ -n "$FROM_FILE" ]; then
    if [ ! -f "$FROM_FILE" ]; then
        echo "Error: File not found: $FROM_FILE" >&2
        exit 1
    fi
    echo "Using local binary: $FROM_FILE"
    cp "$FROM_FILE" "$TMP_BIN"
else
    echo "Downloading latest RAM-Notes Linux binary from GitHub Releases..."
    echo "  $DOWNLOAD_URL"
    if command -v curl >/dev/null 2>&1; then
        curl -fL --retry 3 --connect-timeout 15 -o "$TMP_BIN" "$DOWNLOAD_URL"
    elif command -v wget >/dev/null 2>&1; then
        wget -q --show-progress -O "$TMP_BIN" "$DOWNLOAD_URL" 2>/dev/null || wget -q -O "$TMP_BIN" "$DOWNLOAD_URL"
    else
        echo "Error: curl or wget is required to download RAM-Notes." >&2
        exit 1
    fi
fi

if [ ! -s "$TMP_BIN" ]; then
    echo "Error: Downloaded binary is empty." >&2
    exit 1
fi

MAGIC="$(dd if="$TMP_BIN" bs=1 count=4 2>/dev/null | od -An -tx1 | tr -d ' \n')"
if [ "$MAGIC" != "7f454c46" ]; then
    echo "Error: Downloaded file is not a valid Linux ELF executable." >&2
    exit 1
fi

chmod 0755 "$TMP_BIN"

if command -v ldd >/dev/null 2>&1; then
    MISSING_LIBS="$(ldd "$TMP_BIN" 2>/dev/null | grep "not found" || true)"
    if [ -n "$MISSING_LIBS" ]; then
        echo "Warning: Some shared libraries required by RAM-Notes were not found:" >&2
        echo "$MISSING_LIBS" >&2
        echo "On Pop!_OS / Ubuntu / Debian, install runtime dependencies with:" >&2
        echo "  sudo apt update && sudo apt install -y libgtk-4-1 libsqlite3-0" >&2
    fi
fi

escape_desktop_exec_path() {
    local p="$1"
    p="${p//%/%%}"
    if [[ "$p" =~ ^[A-Za-z0-9/._-]+$ ]]; then
        printf '%s' "$p"
        return
    fi
    p="${p//\\/\\\\}"
    p="${p//\"/\\\"}"
    p="${p//\`/\\\`}"
    p="${p//\$/\\\$}"
    printf '"%s"' "$p"
}

escape_systemd_exec_path() {
    local p="$1"
    if [[ "$p" =~ ^[A-Za-z0-9/._-]+$ ]]; then
        printf '%s' "$p"
        return
    fi
    p="${p//\\/\\\\}"
    p="${p//\"/\\\"}"
    printf '"%s"' "$p"
}

mkdir -p "$BIN_DIR" "$APPS_DIR" "$(dirname "$ICON_PATH")"

STAGE_BIN="${BIN_DIR}/.ram-notes.tmp.$$"
cp "$TMP_BIN" "$STAGE_BIN"
chmod 0755 "$STAGE_BIN"
mv -f "$STAGE_BIN" "$BIN_PATH"

cat > "$ICON_PATH" <<'EOF'
<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 128 128">
  <defs>
    <linearGradient id="bg" x1="12" y1="8" x2="116" y2="120" gradientUnits="userSpaceOnUse">
      <stop offset="0%" stop-color="#3B82F6"/>
      <stop offset="55%" stop-color="#2563EB"/>
      <stop offset="100%" stop-color="#1D4ED8"/>
    </linearGradient>
  </defs>

  <!-- Main rounded sticky-note squircle -->
  <rect x="6" y="6" width="116" height="116" rx="26" fill="url(#bg)"/>

  <!-- Subtle inner border for crisp edge on dark & light launchers -->
  <rect x="7.5" y="7.5" width="113" height="113" rx="24.5" fill="none" stroke="#FFFFFF" stroke-opacity="0.22" stroke-width="2"/>

  <!-- Top sticky-note strip & priority red dot -->
  <rect x="20" y="24" width="54" height="6" rx="3" fill="#FFFFFF" fill-opacity="0.32"/>
  <circle cx="100" cy="27" r="6" fill="#EF4444" stroke="#FFFFFF" stroke-opacity="0.9" stroke-width="2"/>

  <!-- Bold geometric HRAM monogram -->
  <g fill="none" stroke="#FFFFFF" stroke-width="5.5" stroke-linecap="round" stroke-linejoin="round">
    <!-- H -->
    <path d="M 18 49 V 83 M 35 49 V 83 M 18 66 H 35"/>
    <!-- R -->
    <path d="M 43 83 V 49 H 50.5 A 8.5 8.5 0 0 1 50.5 66 H 43 M 51 66 L 59 83"/>
    <!-- A -->
    <path d="M 67 83 L 75.5 49 L 84 83 M 70 72 H 81"/>
    <!-- M -->
    <path d="M 92 83 V 49 L 101 67 L 110 49 V 83"/>
  </g>

  <!-- Bottom runway accent bar -->
  <rect x="20" y="99" width="88" height="5" rx="2.5" fill="#FFFFFF" fill-opacity="0.22"/>
  <rect x="20" y="99" width="46" height="5" rx="2.5" fill="#93C5FD" fill-opacity="0.9"/>
</svg>
EOF
chmod 0644 "$ICON_PATH"

DESKTOP_EXEC="$(escape_desktop_exec_path "$BIN_PATH")"
cat > "$DESKTOP_PATH" <<EOF
[Desktop Entry]
Version=1.0
Type=Application
Name=RAM-Notes
GenericName=Sticky Task Buckets & Focus Timer
Comment=Low-RAM, ADHD-friendly sticky task buckets, Markdown notes, and focus timer
Exec=${DESKTOP_EXEC}
Icon=${APP_ID}
Terminal=false
Categories=Utility;
Keywords=notes;sticky;tasks;todo;timer;adhd;markdown;ram-notes;ramnotes;hram;
StartupNotify=true
StartupWMClass=${APP_ID}
Actions=timer;

[Desktop Action timer]
Name=Open Focus Timer
Exec=${DESKTOP_EXEC} --timer
EOF
chmod 0644 "$DESKTOP_PATH"

if [ "$INSTALL_DAEMON" -eq 1 ]; then
    mkdir -p "$SERVICE_DIR"
    SYSTEMD_EXEC="$(escape_systemd_exec_path "$BIN_PATH")"
    cat > "$SERVICE_PATH" <<EOF
[Unit]
Description=RAM-Notes Unified Daemon (LAN Sync + Native Wallpaper + Lock/Logout Privacy)
After=network.target graphical-session.target
PartOf=graphical-session.target

[Service]
Type=simple
ExecStart=${SYSTEMD_EXEC} --daemon
Restart=on-failure
RestartSec=2

[Install]
WantedBy=graphical-session.target default.target
EOF
    chmod 0644 "$SERVICE_PATH"
fi

refresh_desktop_caches

DAEMON_MSG=""
if [ "$INSTALL_DAEMON" -eq 1 ]; then
    if command -v systemctl >/dev/null 2>&1; then
        if systemctl --user daemon-reload >/dev/null 2>&1 \
            && systemctl --user enable "$DAEMON_SERVICE" >/dev/null 2>&1 \
            && systemctl --user restart "$DAEMON_SERVICE" >/dev/null 2>&1; then
            DAEMON_MSG="enabled and running (${DAEMON_SERVICE})"
        else
            DAEMON_MSG="installed unit file; could not auto-start systemd user service in this session"
        fi
    else
        DAEMON_MSG="installed unit file (systemctl not found)"
    fi
fi

echo ""
echo "Installed binary:  $BIN_PATH"
echo "Installed icon:    $ICON_PATH"
echo "Installed desktop: $DESKTOP_PATH"
if [ "$INSTALL_DAEMON" -eq 1 ]; then
    echo "Installed service: $SERVICE_PATH"
    echo "Background daemon: $DAEMON_MSG"
fi

case ":${PATH:-}:" in
    *":${BIN_DIR}:"*) ;;
    *)
        echo ""
        echo "Tip: ${BIN_DIR} is not in your shell \$PATH. Add it to ~/.bashrc to run 'ram-notes' in a terminal:"
        echo "  export PATH=\"\$HOME/.local/bin:\$PATH\""
        ;;
esac

echo ""
echo "Launcher ready: press Super (Windows key), search \"RAM-Notes\", and press Enter."
