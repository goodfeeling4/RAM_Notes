#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

if ! command -v cargo >/dev/null 2>&1 && [ -x "$HOME/.cargo/bin/cargo" ]; then
    export PATH="$HOME/.cargo/bin:$PATH"
fi

if ! command -v cargo >/dev/null 2>&1; then
    echo "Error: Rust toolchain (cargo) is required. Install it via https://rustup.rs/:" >&2
    echo "  curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh" >&2
    exit 1
fi

if ! command -v pkg-config >/dev/null 2>&1 || ! pkg-config --exists gtk4 sqlite3; then
    echo "Error: GTK4 / SQLite development libraries are missing." >&2
    echo "On Pop!_OS / Ubuntu / Debian, install them with:" >&2
    echo "  sudo apt update && sudo apt install -y libgtk-4-dev libsqlite3-dev pkg-config build-essential" >&2
    exit 1
fi

echo "Building RAM-Notes (release)..."
cargo build --release --locked

echo "Installing RAM-Notes for desktop launcher and user systemd..."
./target/release/ram-notes --install "$@"
