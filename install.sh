#!/usr/bin/env bash
set -euo pipefail

# PhoneCam Linux desktop installer
# Installs all required runtime dependencies, configures v4l2loopback for
# Google Meet / Zoom virtual camera output, downloads the verified release
# tarball from GitHub Releases, and registers the launcher entry.
#
# Usage:
#   curl -fsSL https://raw.githubusercontent.com/code-sharad/phonecam/main/install.sh | bash
#   bash install.sh [--version v0.1.0] [--skip-deps] [--skip-vcam] [--uninstall]

REPO="${PHONECAM_REPO:-code-sharad/phonecam}"
VERSION="${PHONECAM_VERSION:-latest}"
INSTALL_DIR="${PHONECAM_INSTALL_DIR:-$HOME/.local/opt/phonecam}"
BIN_DIR="${PHONECAM_BIN_DIR:-$HOME/.local/bin}"
APPS_DIR="${XDG_DATA_HOME:-$HOME/.local/share}/applications"
ARCHIVE_NAME="PhoneCam-standalone-x86_64.tar.gz"
SKIP_DEPS=0
SKIP_VCAM=0
UNINSTALL=0

info() { printf '\033[1;34m==>\033[0m %s\n' "$*"; }
warn() { printf '\033[1;33mWARN:\033[0m %s\n' "$*" >&2; }
die()  { printf '\033[1;31mERROR:\033[0m %s\n' "$*" >&2; exit 1; }

usage() {
    cat <<EOF
PhoneCam Linux Installer

Usage:
  install.sh [options]

Options:
  --version <tag>   Install a specific release tag (default: latest)
  --skip-deps       Skip system package installation
  --skip-vcam       Skip v4l2loopback virtual webcam setup (Meet / Zoom)
  --uninstall       Remove PhoneCam app files, CLI symlink, and launcher
  -h, --help        Show this help message

Environment overrides:
  PHONECAM_REPO         GitHub repo (default: $REPO)
  PHONECAM_VERSION      Release tag or 'latest'
  PHONECAM_INSTALL_DIR  Install directory (default: $INSTALL_DIR)
  PHONECAM_BIN_DIR      CLI symlink directory (default: $BIN_DIR)
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --version)
            [[ $# -ge 2 ]] || die "--version requires a release tag."
            VERSION="$2"
            shift 2
            ;;
        --skip-deps)
            SKIP_DEPS=1
            shift
            ;;
        --skip-vcam)
            SKIP_VCAM=1
            shift
            ;;
        --uninstall)
            UNINSTALL=1
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            die "Unknown option: $1 (try --help)"
            ;;
    esac
done

uninstall_phonecam() {
    info "Removing PhoneCam from $INSTALL_DIR..."
    rm -rf "$INSTALL_DIR"
    rm -f "$BIN_DIR/phonecam"
    rm -f "$APPS_DIR/phonecam.desktop" "$APPS_DIR/phonecam-prototype.desktop"
    info "PhoneCam desktop app removed."
    cat <<EOF

Kept intact (remove manually if you no longer want them):
  - Recordings:  $HOME/Videos/PhoneCam
  - Preferences: ${XDG_STATE_HOME:-$HOME/.local/state}/phonecam
  - Virtual cam: /etc/modules-load.d/v4l2loopback.conf and /etc/modprobe.d/v4l2loopback.conf
EOF
}

if (( UNINSTALL )); then
    uninstall_phonecam
    exit 0
fi

# Platform checks
[[ "$(uname -s)" == "Linux" ]] || die "This installer currently supports Linux only."
[[ "$(uname -m)" == "x86_64" ]] || die "Prebuilt binaries currently support x86_64 only (detected: $(uname -m))."

for tool in curl tar sha256sum; do
    command -v "$tool" >/dev/null 2>&1 || die "Missing required download tool: $tool"
done

SUDO=""
if [[ "$(id -u)" -ne 0 ]]; then
    if command -v sudo >/dev/null 2>&1; then
        SUDO="sudo"
    else
        die "sudo is required to install system packages and configure v4l2loopback (or re-run with --skip-deps --skip-vcam)."
    fi
fi

detect_pm() {
    if command -v pacman >/dev/null 2>&1; then
        echo "pacman"
    elif command -v apt-get >/dev/null 2>&1; then
        echo "apt"
    elif command -v dnf >/dev/null 2>&1; then
        echo "dnf"
    else
        echo "unknown"
    fi
}

install_arch_kernel_headers() {
    local kver pkg
    kver="$(uname -r)"
    if [[ -e "/usr/lib/modules/$kver/build" ]]; then
        return 0
    fi
    case "$kver" in
        *-lts*)     pkg="linux-lts-headers" ;;
        *-zen*)     pkg="linux-zen-headers" ;;
        *-hardened*) pkg="linux-hardened-headers" ;;
        *)          pkg="linux-headers" ;;
    esac
    info "Installing kernel headers ($pkg) for v4l2loopback..."
    $SUDO pacman -S --needed --noconfirm "$pkg" || warn "Could not install $pkg; v4l2loopback DKMS build may fail."
}

install_deps() {
    local pm
    pm="$(detect_pm)"
    info "Installing runtime dependencies via $pm..."
    case "$pm" in
        pacman)
            local pkgs=(python ffmpeg sdl3 libpulse pipewire gst-plugin-pipewire openssl iproute2 avahi qrencode xdg-utils)
            if (( ! SKIP_VCAM )); then
                pkgs+=(v4l2loopback-dkms)
                install_arch_kernel_headers
            fi
            $SUDO pacman -S --needed --noconfirm "${pkgs[@]}"
            ;;
        apt)
            $SUDO apt-get update
            local pkgs=(python3 ffmpeg pulseaudio-utils openssl iproute2 avahi-utils qrencode xdg-utils)
            for opt_pkg in pipewire-bin gstreamer1.0-pipewire gstreamer1.0-tools gstreamer1.0-plugins-good; do
                if apt-cache show "$opt_pkg" >/dev/null 2>&1; then
                    pkgs+=("$opt_pkg")
                fi
            done
            if apt-cache show libsdl3-0 >/dev/null 2>&1; then
                pkgs+=(libsdl3-0)
            else
                warn "Package libsdl3-0 is not available in your apt repositories (Ubuntu 25.04+ / Debian 13+ ship it)."
                warn "USB/ADB scrcpy preview requires SDL3; Companion mode works with FFmpeg alone."
            fi
            if (( ! SKIP_VCAM )); then
                pkgs+=(v4l2loopback-dkms "linux-headers-$(uname -r)")
            fi
            $SUDO env DEBIAN_FRONTEND=noninteractive apt-get install -y "${pkgs[@]}" \
                || {
                    if (( ! SKIP_VCAM )); then
                        warn "Full apt install failed (possibly kernel headers/v4l2loopback). Retrying core dependencies..."
                        local core=(python3 ffmpeg pulseaudio-utils openssl iproute2 avahi-utils qrencode xdg-utils)
                        apt-cache show libsdl3-0 >/dev/null 2>&1 && core+=(libsdl3-0)
                        apt-cache show pipewire-bin >/dev/null 2>&1 && core+=(pipewire-bin)
                        $SUDO env DEBIAN_FRONTEND=noninteractive apt-get install -y "${core[@]}"
                    else
                        return 1
                    fi
                }
            ;;
        dnf)
            local pkgs=(python3 SDL3 pulseaudio-utils pipewire-utils pipewire-gstreamer gstreamer1-plugins-good openssl iproute avahi-tools qrencode xdg-utils)
            if dnf info ffmpeg >/dev/null 2>&1; then
                pkgs+=(ffmpeg)
            else
                pkgs+=(ffmpeg-free)
            fi
            $SUDO dnf install -y "${pkgs[@]}"
            if (( ! SKIP_VCAM )); then
                if ! $SUDO dnf install -y v4l2loopback; then
                    warn "Could not install v4l2loopback via dnf (on Fedora it is typically provided by RPM Fusion)."
                fi
            fi
            ;;
        *)
            warn "Unsupported package manager. Install these runtime packages manually:"
            warn "  python3, ffmpeg, sdl3, pipewire (pw-cat), gstreamer pipewire plugin (optional), pulseaudio tools (pactl/parec/pacat), openssl, iproute2, avahi-utils, qrencode, xdg-utils, v4l2loopback"
            ;;
    esac
}

find_existing_phonecam_vcam() {
    local entry name
    for entry in /sys/devices/virtual/video4linux/video*; do
        [[ -f "$entry/name" ]] || continue
        name="$(cat "$entry/name" 2>/dev/null || true)"
        if [[ "$name" == "PhoneCam" ]]; then
            basename "$entry" | sed 's/^video//'
            return 0
        fi
    done
    return 1
}

pick_free_video_nr() {
    local nr
    for nr in $(seq 2 15); do
        if [[ ! -e "/dev/video${nr}" && ! -e "/sys/class/video4linux/video${nr}" ]]; then
            echo "$nr"
            return 0
        fi
    done
    echo 2
}

configure_vcam() {
    info "Configuring v4l2loopback virtual webcam (all apps & browsers)..."
    local mod_load="/etc/modules-load.d/v4l2loopback.conf"
    local mod_opt="/etc/modprobe.d/v4l2loopback.conf"
    local video_nr=""

    if video_nr="$(find_existing_phonecam_vcam)"; then
        local opt_line="options v4l2loopback video_nr=${video_nr} card_label=\"PhoneCam\" exclusive_caps=1"
        $SUDO install -d /etc/modules-load.d /etc/modprobe.d
        printf 'v4l2loopback\n' | $SUDO tee "$mod_load" >/dev/null
        printf '%s\n' "$opt_line" | $SUDO tee "$mod_opt" >/dev/null
        info "Virtual camera device /dev/video${video_nr} (PhoneCam) is already active."
        return 0
    fi

    video_nr="$(pick_free_video_nr)"
    local opt_line="options v4l2loopback video_nr=${video_nr} card_label=\"PhoneCam\" exclusive_caps=1"
    $SUDO install -d /etc/modules-load.d /etc/modprobe.d
    printf 'v4l2loopback\n' | $SUDO tee "$mod_load" >/dev/null
    printf '%s\n' "$opt_line" | $SUDO tee "$mod_opt" >/dev/null

    if $SUDO modprobe v4l2loopback video_nr="$video_nr" card_label="PhoneCam" exclusive_caps=1; then
        info "Virtual webcam ready at /dev/video${video_nr} (card label: PhoneCam)."
    else
        warn "Could not load v4l2loopback right now."
        if command -v mokutil >/dev/null 2>&1 && mokutil --sb-state 2>/dev/null | grep -qi "SecureBoot enabled"; then
            warn "Secure Boot is ENABLED. Enroll your DKMS MOK key or sign v4l2loopback before rebooting."
        else
            warn "If Secure Boot is enabled, sign the module or disable Secure Boot; otherwise reboot after kernel headers finish installing."
        fi
    fi
}

if (( ! SKIP_DEPS )); then
    install_deps
else
    info "Skipping system dependency installation (--skip-deps)."
fi

if (( ! SKIP_VCAM )); then
    configure_vcam
else
    info "Skipping v4l2loopback virtual webcam setup (--skip-vcam)."
fi

# Resolve release download URLs
if [[ "$VERSION" == "latest" ]]; then
    release_base="https://github.com/$REPO/releases/latest/download"
    releases_page="https://github.com/$REPO/releases/latest"
else
    release_base="https://github.com/$REPO/releases/download/$VERSION"
    releases_page="https://github.com/$REPO/releases/tag/$VERSION"
fi

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

info "Downloading PhoneCam ($VERSION) from $REPO..."
curl -fL --progress-bar "$release_base/$ARCHIVE_NAME" -o "$tmp/$ARCHIVE_NAME" \
    || die "Failed to download $release_base/$ARCHIVE_NAME"
curl -fsSL "$release_base/SHA256SUMS.txt" -o "$tmp/SHA256SUMS.txt" \
    || die "Failed to download $release_base/SHA256SUMS.txt"

info "Verifying SHA-256 checksum..."
(
    cd "$tmp"
    expected_line="$(grep -E "[[:space:]]${ARCHIVE_NAME}$" SHA256SUMS.txt || true)"
    [[ -n "$expected_line" ]] || die "Checksum entry for $ARCHIVE_NAME not found in SHA256SUMS.txt."
    printf '%s\n' "$expected_line" | sha256sum -c -
)

info "Extracting PhoneCam to $INSTALL_DIR..."
tar -xzf "$tmp/$ARCHIVE_NAME" -C "$tmp"
[[ -x "$tmp/PhoneCam/run" ]] || die "Unexpected archive layout: missing PhoneCam/run."

mkdir -p "$(dirname "$INSTALL_DIR")" "$BIN_DIR"
rm -rf "$INSTALL_DIR"
mv "$tmp/PhoneCam" "$INSTALL_DIR"

ln -sfn "$INSTALL_DIR/run" "$BIN_DIR/phonecam"
"$INSTALL_DIR/add-launcher"

cat <<EOF

PhoneCam desktop installed successfully!
  App folder: $INSTALL_DIR
  Launcher:   PhoneCam (in your application menu)
  CLI:        $BIN_DIR/phonecam
EOF
case ":$PATH:" in
    *":$BIN_DIR:"*) ;;
    *) printf '\n  Note: add %s to your PATH to run '\''phonecam'\'' directly from a terminal.\n' "$BIN_DIR" ;;
esac
companion_apk=phonecam-companion.apk
if [[ ! -f "$INSTALL_DIR/android/$companion_apk" && -f "$INSTALL_DIR/android/phonecam-companion-debug.apk" ]]; then
    companion_apk=phonecam-companion-debug.apk
fi
cat <<EOF

Next steps:
  1. Install the Android Companion app on your phone (Android 12+):
       Download: $releases_page
       (or via USB: adb install -r "$INSTALL_DIR/android/$companion_apk")
  2. Open PhoneCam Companion on the phone -> Start listening -> Pair laptop.
  3. Launch PhoneCam on Linux -> Connect -> Companion -> Show QR code and scan it.
  4. Virtual webcam (PhoneCam) and virtual microphone (PhoneCam Mic) are enabled
     by default while PhoneCam is running—refresh your browser or app to pick them.

Update:    re-run the same curl command.
Uninstall: curl -fsSL https://raw.githubusercontent.com/$REPO/main/install.sh | bash -s -- --uninstall
EOF
