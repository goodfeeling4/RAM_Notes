#!/usr/bin/env bash
set -euo pipefail

BIN_PATH="${HOME}/.local/bin/ram-notes"
if [ -x "$BIN_PATH" ]; then
    exec "$BIN_PATH" --uninstall
fi

DATA_HOME="${XDG_DATA_HOME:-$HOME/.local/share}"
CONFIG_HOME="${XDG_CONFIG_HOME:-$HOME/.config}"

if command -v systemctl >/dev/null 2>&1; then
    systemctl --user disable --now ram-notesd.service >/dev/null 2>&1 || true
fi

rm -f \
    "$CONFIG_HOME/systemd/user/ram-notesd.service" \
    "$DATA_HOME/applications/com.ramnotes.linux.desktop" \
    "$DATA_HOME/icons/hicolor/scalable/apps/com.ramnotes.linux.svg" \
    "$BIN_PATH"

if command -v systemctl >/dev/null 2>&1; then
    systemctl --user daemon-reload >/dev/null 2>&1 || true
fi
if command -v update-desktop-database >/dev/null 2>&1; then
    update-desktop-database "$DATA_HOME/applications" >/dev/null 2>&1 || true
fi

echo "RAM-Notes uninstalled. User data preserved at: $DATA_HOME/ram-notes"
