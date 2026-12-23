#!/usr/bin/env bash
# build-desktop-linux.sh — one-shot: install system deps + Rust, build the
# Mastermind desktop client (Tauri v2) from source, install it to ~/.local/bin.
#
# Usage:
#   bash scripts/build-desktop-linux.sh            # full: deps + rust + build + install
#   bash scripts/build-desktop-linux.sh --no-install   # build only, print binary path
#   SKIP_APT=1 bash scripts/build-desktop-linux.sh     # skip apt install (deps already there)
#
# Works on Debian/Ubuntu (apt), Fedora (dnf), Arch (pacman). Needs sudo for
# the system packages. Rust goes into ~/.cargo (rustup), no root needed.

set -euo pipefail

INSTALL=1
for arg in "$@"; do
  case "$arg" in
    --no-install) INSTALL=0 ;;
    -h|--help) sed -n '2,12p' "$0"; exit 0 ;;
    *) echo "unknown arg: $arg" >&2; exit 2 ;;
  esac
done

say() { printf '\n\033[1;36m== %s\033[0m\n' "$*"; }
die() { printf '\033[1;31mERROR: %s\033[0m\n' "$*" >&2; exit 1; }

REPO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
[ -f "$REPO_DIR/desktop/src-tauri/Cargo.toml" ] || die "run this from a mastermind checkout (no desktop/src-tauri/Cargo.toml in $REPO_DIR)"

# --- 1. system packages -------------------------------------------------------
if [ "${SKIP_APT:-0}" != "1" ]; then
  say "Installing system dependencies"
  if command -v apt-get >/dev/null 2>&1; then
    export DEBIAN_FRONTEND=noninteractive
    # A previous interrupted apt run leaves dpkg half-configured and makes
    # EVERY install fail with "dpkg avbröts". Repair before doing anything
    # (harmless no-op when dpkg is clean).
    sudo dpkg --configure -a || true
    sudo apt-get update -y || true
    sudo apt-get -f install -y || true
    # Tauri v2 build deps + runtime helpers (ffmpeg = screen capture, xdotool = X11 input fallback)
    PKGS=(build-essential curl wget file git pkg-config libssl-dev
          libgtk-3-dev libwebkit2gtk-4.1-dev libjavascriptcoregtk-4.1-dev
          libsoup-3.0-dev libayatana-appindicator3-dev librsvg2-dev libxdo-dev
          ffmpeg xdotool)
    MISSING=()
    for p in "${PKGS[@]}"; do
      if ! dpkg -s "$p" >/dev/null 2>&1; then MISSING+=("$p"); fi
    done
    if [ "${#MISSING[@]}" -gt 0 ]; then
      if ! sudo apt-get install -y "${MISSING[@]}"; then
        echo "apt install failed — retrying after another dpkg repair..."
        sudo dpkg --configure -a || true
        sudo apt-get -f install -y || true
        sudo apt-get install -y "${MISSING[@]}" || {
          echo "!! apt is still broken — fix it manually, then re-run this script:"
          echo "   sudo dpkg --configure -a && sudo apt-get -f install -y"
          echo "   (the failing packages were: ${MISSING[*]})"
          exit 1
        }
      fi
    else
      echo "all apt packages already installed"
    fi
  elif command -v dnf >/dev/null 2>&1; then
    sudo dnf install -y gcc gcc-c++ make curl wget file git pkgconf-pkg-config openssl-devel \
      gtk3-devel webkit2gtk4.1-devel javascriptcoregtk4.1-devel libsoup3-devel \
      libappindicator-gtk3-devel librsvg2-devel xdotool ffmpeg-free || true
  elif command -v pacman >/dev/null 2>&1; then
    sudo pacman -S --needed --noconfirm base-devel curl wget file git openssl \
      gtk3 webkit2gtk-4.1 libsoup3 libayatana-appindicator librsvg xdotool ffmpeg
  else
    echo "No supported package manager found — install Tauri v2 deps manually (gtk3, webkit2gtk-4.1, libsoup3, openssl, librsvg)."
  fi
fi

# --- 2. Rust ------------------------------------------------------------------
say "Checking Rust toolchain"
export PATH="$HOME/.cargo/bin:$PATH"
if ! command -v cargo >/dev/null 2>&1; then
  echo "Installing rustup (minimal profile)..."
  curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh -s -- -y --profile minimal --default-toolchain stable
  # shellcheck disable=SC1091
  source "$HOME/.cargo/env"
fi
cargo --version || die "cargo still not available"
rustc --version

# --- 3. build -----------------------------------------------------------------
say "Building Mastermind desktop (release)"
cd "$REPO_DIR/desktop/src-tauri"
cargo build --release

BIN="$REPO_DIR/desktop/src-tauri/target/release/mastermind-desktop"
[ -x "$BIN" ] || die "build finished but binary missing at $BIN"
say "Built: $BIN"
ls -lh "$BIN"

say "Building mastermind-client CLI (for enroll)"
cd "$REPO_DIR/client"
cargo build --release
CLI="$REPO_DIR/client/target/release/mastermind-client"
[ -x "$CLI" ] || die "client build finished but binary missing at $CLI"
ls -lh "$CLI"

# --- 4. install ---------------------------------------------------------------
if [ "$INSTALL" = "1" ]; then
  say "Installing to ~/.local/bin"
  mkdir -p "$HOME/.local/bin" "$HOME/.local/share/applications"
  install -m 755 "$BIN" "$HOME/.local/bin/mastermind-desktop"
  install -m 755 "$CLI" "$HOME/.local/bin/mastermind-client"
  cat > "$HOME/.local/share/applications/mastermind.desktop" <<EOF
[Desktop Entry]
Type=Application
Name=Mastermind
Comment=Mastermind fleet client
Exec=$HOME/.local/bin/mastermind-desktop
Terminal=false
Categories=Utility;
EOF
  echo "installed: $HOME/.local/bin/mastermind-desktop and mastermind-client"
  case ":$PATH:" in *":$HOME/.local/bin:"*) ;; *) echo "note: ~/.local/bin is not in PATH — run it by full path or add it to PATH" ;; esac
fi

say "Done"
if [ "$INSTALL" = "1" ]; then RUNCMD="$HOME/.local/bin/mastermind-desktop"; else RUNCMD="$BIN"; fi
cat <<EOF
Run it:   $RUNCMD
First-time identity (needs the enroll bundle from the phone):
  mastermind-client enroll bundle.txt
Screen capture backend: ffmpeg x11grab (X11) / grim (wlroots Wayland)
Remote input: /dev/uinput needs the udev rule in docs/DESKTOP.md, or xdotool XTEST fallback
EOF
