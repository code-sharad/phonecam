<div align="center">

# PhoneCam

**Turn your Android phone into a low-latency desktop camera, microphone recorder, and virtual webcam.**

Offline on your local network — no cloud account, no telemetry, no OBS setup required.

[![CI](https://github.com/code-sharad/phonecam/actions/workflows/ci.yml/badge.svg)](https://github.com/code-sharad/phonecam/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/code-sharad/phonecam?label=release)](https://github.com/code-sharad/phonecam/releases/latest)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)
[![Linux](https://img.shields.io/badge/desktop-Linux%20x86__64-informational.svg)](docs/setup-linux.md)
[![Android](https://img.shields.io/badge/android-12%2B%20(arm64)-3DDC84.svg)](android/README.md)

[Install](#installation) · [Quick Start](#quick-start) · [How It Works](#how-it-works) · [Google Meet / Zoom](#google-meet--zoom-virtual-webcam) · [Development](#building-from-source) · [Docs](#documentation)

</div>

---

## Features

| Category | What You Get |
| --- | --- |
| **Encrypted Companion Mode** | TLS 1.3 mTLS with pinned ECDSA P-256 certificates over Mobile Hotspot or Wi-Fi. Pair once via offline QR code (or 6-digit code fallback), then turn USB debugging off completely. |
| **USB & Wi-Fi (ADB) Modes** | Plug in over USB (automatically uses Companion TCP via `adb forward` for matching color tuning and Studio Looks, with `scrcpy` v5.2 fallback) or Android 12+ Wireless debugging. |
| **Sharp, Low-Latency Video** | HEVC (H.265) with H.264 fallback over TCP by default — locked 30 fps up to 24 Mbps on 5 GHz Hotspot with unified phone timestamps. Optional WebRTC transport is opt-in. |
| **Studio Looks (Android)** | Real-time EGL/GLES2 color looks applied directly on the phone before encoding, with consistent results across Wi-Fi and USB Companion mode. |
| **Audio & Preview** | Record Phone or Laptop microphone with live peak metering, mic test clip playback, and either an in-app camera-resolution preview (up to 1920×1080) or a separate window. |
| **Virtual Webcam** | Out-of-the-box `/dev/video2` output via `v4l2loopback` for Google Meet, Zoom, and other browser/desktop video apps. |
| **Offline & Private** | Local network only. Never captures your phone screen or system audio. Pairing tokens and 6-digit codes exist in memory only. |

> **Cross-platform roadmap:** The desktop UI in [`desktop/ui/`](desktop/ui/) is built with [Blood](https://github.com/anomalyco/blood), which supports Linux, macOS, and Windows. Today's runtime workers and installer target **Linux x86-64**; macOS and Windows media backends can be added alongside the shared UI.

---

## How It Works

```mermaid
flowchart LR
    Phone["Android Companion App<br/>Camera2 · Studio Looks · MediaCodec"]
    Link["mTLS TCP :42100<br/>(Hotspot / Wi-Fi / USB adb forward)"]
    Desktop["PhoneCam Desktop<br/>Blood UI · capture.py · companion.py"]
    MP4["MP4 Recordings<br/>~/Videos/PhoneCam"]
    Vcam["Virtual Webcam<br/>/dev/video2 (Meet / Zoom)"]
    Preview["Live Preview & Mic Meter<br/>In-app or Separate Window"]

    Phone -- "HEVC / H.264 + AAC" --> Link --> Desktop
    Desktop --> MP4
    Desktop --> Vcam
    Desktop --> Preview
```

- **Phone listens on TCP port `42100`; desktop initiates connections.** No inbound firewall ports are needed on Linux (`ufw` friendly).
- **Discovery order:** explicit `host:port` → default gateway IPv4 (instant on Mobile Hotspot) → mDNS (`_phonecam._tcp`) → cached last IPs.
- **Fallback transports:** WebRTC (`PHONECAM_COMPANION_TRANSPORT=webrtc`) via the bundled Go/Pion helper and `scrcpy` v5.2 over USB/Wi-Fi ADB.

---

## Requirements

| Component | Requirement |
| --- | --- |
| **Desktop** | x86-64 Linux (Wayland/Vulkan), `sudo` access for installing runtime packages and `v4l2loopback` |
| **Phone** | Android 12+ (`minSdk 31`, `arm64-v8a`) |
| **Network** | 5 GHz Mobile Hotspot (recommended), local Wi-Fi, or USB cable |

---

## Installation

The Rust desktop preview is available separately for Linux and Windows 11.
See [v2 setup and build instructions](v2/README.md) for requirements and feature
availability.

### 1. Linux Desktop (One Command)

Run this in a terminal to install all required runtime dependencies (`pacman`, `apt`, or `dnf`), configure the `v4l2loopback` virtual webcam for Google Meet / Zoom, verify the release SHA-256 checksum, and add **PhoneCam** to your application launcher:

```bash
curl -fsSL https://raw.githubusercontent.com/code-sharad/phonecam/main/install.sh | bash
```

The app is installed into `~/.local/opt/phonecam`, symlinked at `~/.local/bin/phonecam`, and registered at `~/.local/share/applications/phonecam.desktop`.

<details>
<summary><b>Installer options</b></summary>

```bash
# Inspect before running
curl -fsSL https://raw.githubusercontent.com/code-sharad/phonecam/main/install.sh -o install.sh
bash install.sh --help

# Install a pinned release tag
curl -fsSL https://raw.githubusercontent.com/code-sharad/phonecam/main/install.sh | bash -s -- --version v0.1.0

# Skip system packages or virtual webcam setup
curl -fsSL https://raw.githubusercontent.com/code-sharad/phonecam/main/install.sh | bash -s -- --skip-deps --skip-vcam
```

| Environment Variable | Default | Purpose |
| --- | --- | --- |
| `PHONECAM_REPO` | `code-sharad/phonecam` | GitHub repository slug |
| `PHONECAM_VERSION` | `latest` | Release tag to download |
| `PHONECAM_INSTALL_DIR` | `~/.local/opt/phonecam` | Desktop install location |
| `PHONECAM_BIN_DIR` | `~/.local/bin` | CLI symlink directory |

</details>

<details>
<summary><b>Manual download & checksum verification</b></summary>

Download `PhoneCam-standalone-x86_64.tar.gz` and `SHA256SUMS.txt` from [GitHub Releases](https://github.com/code-sharad/phonecam/releases/latest), then:

```bash
grep PhoneCam-standalone-x86_64.tar.gz SHA256SUMS.txt | sha256sum -c -
tar -xzf PhoneCam-standalone-x86_64.tar.gz
cd PhoneCam
./add-launcher   # adds PhoneCam to your app menu
./run            # launches PhoneCam
```

Install runtime dependencies listed in [docs/setup-linux.md](docs/setup-linux.md).

</details>

### 2. Android Companion App

Download **`phonecam-companion-debug.apk`** directly on your phone from [GitHub Releases](https://github.com/code-sharad/phonecam/releases/latest) and install it.

Or, if your phone is connected via USB with debugging enabled:

```bash
adb install -r ~/.local/opt/phonecam/android/phonecam-companion-debug.apk
```

After installing, you can turn USB debugging off completely when using **Companion** mode.

> **Note:** Until release signing secrets are configured, GitHub Releases ship the debug APK. Always keep the same signing key across upgrades when building your own release APK (see [android/README.md](android/README.md)) so app-private mTLS pairings remain intact.

---

## Quick Start

### Pair Once (Companion Mode)

1. Open **PhoneCam Companion** on your phone → tap **Start listening** → tap **Pair laptop**.
2. Launch **PhoneCam** on your laptop (from the app menu or by running `phonecam`).
3. Click **Connect** → **Companion** → **Show QR code**, and scan it with the phone (or use the 6-digit code fallback).

Both devices pin each other's certificate permanently. On future sessions, just tap **Start listening** on the phone and open **PhoneCam**.

### Preview & Record

1. Choose **Rear** or **Front** camera, clockwise rotation (`0°`/`90°`/`180°`/`270°`), resolution (`720p`/`1080p`), and bitrate (`4`–`24` Mbps).
2. Pick **Phone** or **Laptop** as the microphone and click **Test mic** if you want a quick level check.
3. Choose **In app** or **Separate** preview, and set **Preview mic** to `Off`, `Meter`, or `Listen` *(use headphones for Listen)*.
4. Press **Record** (or `Space`). Press **Stop & save** when finished — MP4 takes are saved to `~/Videos/PhoneCam`.

### Connection Modes

| Mode | Best For | Setup | Video Codec |
| --- | --- | --- | --- |
| **Companion** *(recommended)* | 5 GHz Mobile Hotspot or Wi-Fi | Pair once via QR / 6-digit code; no USB debugging | HEVC (H.265) / H.264 |
| **USB** | Maximum reliability & zero wireless jitter | Plug in cable with USB debugging; uses Companion TCP over `adb forward` if listening, else `scrcpy` v5.2 | HEVC (Companion) / H.264 (`scrcpy`) |
| **Wi-Fi (ADB)** | Android 12+ Wireless debugging without Companion app | Same Wi-Fi network; pair via Wireless debugging settings | H.264 (`scrcpy`) |

---

## Google Meet / Zoom Virtual Webcam

`install.sh` automatically installs and configures `v4l2loopback` (`video_nr=2`, `card_label="PhoneCam"`, `exclusive_caps=1`).

1. Open **PhoneCam** and set **Webcam** to **Meet / Zoom**.
2. Keep **Rotate** at **0°** (landscape).
3. Start **Preview** (or **Record**).
4. Reload your Google Meet / Zoom tab and select **PhoneCam** as your camera *(video only — pick your microphone separately)*.

---

## Keyboard Shortcuts

| Key | Action |
| --- | --- |
| `Space` | Record or stop and save |
| `P` | Open or close preview |
| `R` | Rotate clockwise by 90° |
| `F` | Switch front / rear camera |
| `T` | Test microphone or stop test |
| `M` | Cycle preview mic: Off, Meter, Listen |
| `V` | Switch preview: In app, Separate |
| `Escape` | Stop current action or quit if idle |
| `Q` | Finish and quit |

---

## Configuration & Storage

| Path | Contents |
| --- | --- |
| `~/Videos/PhoneCam` | Saved MP4 recordings (and `Recovery-*` folders if a take fails validation) |
| `${XDG_STATE_HOME:-~/.local/state}/phonecam/preferences` | Remembered UI settings and last endpoints (`Listen` is never persisted) |
| `${XDG_STATE_HOME:-~/.local/state}/phonecam/tls/` | Local ECDSA P-256 identity and pinned peer certificates (`0700` dir, `0600` files) |
| `/etc/modules-load.d/v4l2loopback.conf` | Auto-load `v4l2loopback` on boot |
| `/etc/modprobe.d/v4l2loopback.conf` | Virtual camera options (`video_nr=2`, `card_label="PhoneCam"`) |

### Environment Overrides

| Variable | Values | Purpose |
| --- | --- | --- |
| `PHONECAM_COMPANION_TRANSPORT` | `tcp` *(default)*, `webrtc`, `auto` | Opt into the Go/Pion WebRTC transport for Companion mode |
| `PHONECAM_USB_BACKEND` | `auto` *(default)*, `scrcpy` | Force `scrcpy` over USB instead of Companion TCP via `adb forward` |

---

## Updating & Uninstalling

```bash
# Update to the latest release
curl -fsSL https://raw.githubusercontent.com/code-sharad/phonecam/main/install.sh | bash

# Uninstall desktop app, CLI symlink, and launcher entry
# (keeps ~/Videos/PhoneCam and pairing keys intact)
curl -fsSL https://raw.githubusercontent.com/code-sharad/phonecam/main/install.sh | bash -s -- --uninstall
```

---

## Troubleshooting

<details>
<summary><b><code>phonecam: command not found</code> after installing</b></summary>

Add `~/.local/bin` to your shell `PATH`:

```bash
export PATH="$HOME/.local/bin:$PATH"
```

Or launch **PhoneCam** from your desktop application menu.

</details>

<details>
<summary><b>Virtual webcam (<code>/dev/video2</code>) did not load</b></summary>

- **Kernel headers missing:** Install headers for your running kernel and re-run `sudo modprobe v4l2loopback video_nr=2 card_label="PhoneCam" exclusive_caps=1`.
- **Secure Boot enabled:** Sign the DKMS module or disable Secure Boot in BIOS/UEFI, then reboot.

</details>

<details>
<summary><b><code>libsdl3-0</code> missing on Ubuntu 24.04 or older Debian</b></summary>

Ubuntu 25.04+ and Debian 13+ ship `libsdl3-0` in default repositories. Companion mode works with FFmpeg alone; USB/ADB `scrcpy` preview requires SDL3.

</details>

<details>
<summary><b>Companion cannot find the phone on Wi-Fi</b></summary>

- On **Mobile Hotspot**, PhoneCam auto-connects using your laptop's default gateway IP (no mDNS needed).
- On a **Wi-Fi router**, ensure `avahi-daemon` is running and AP isolation is disabled, or enter the phone's IPv4 address shown in the Companion app directly.

</details>

---

## Repository Layout

```text
phonecam/
├── install.sh              # One-line Linux desktop installer (--uninstall supported)
├── desktop/                # Desktop app (Linux runtime today; cross-platform Blood UI)
│   ├── ui/                 # Blood 0.0.24 UI & controller (main/recorder/window.blood)
│   ├── native/             # Patched scrcpy v5.2 client (monitor.h) & Go WebRTC helper
│   ├── capture.py          # USB / Wi-Fi ADB media worker
│   ├── companion.py        # Companion mTLS TCP / WebRTC worker
│   └── build / bundle / run / add-launcher
├── android/                # Android Companion app (Kotlin, Camera2, EGL/GLES2, MediaCodec)
├── docs/                   # Protocol spec, architecture decisions, Linux setup, WebRTC notes
├── scripts/                # Repo hygiene verification (check-repo.sh)
└── .github/workflows/      # CI and tagged Release automation
```

---

## Building from Source

See [docs/setup-linux.md](docs/setup-linux.md) for required build toolchains, [desktop/README.md](desktop/README.md) for desktop options, and [android/README.md](android/README.md) for Android build & release signing.

```bash
# 1. Python worker unit tests
cd desktop && python3 -B -m unittest test_capture test_companion

# 2. Optional Go WebRTC helper tests & build
cd desktop/native/webrtc && go test -race ./... && go build -trimpath -ldflags="-s -w" -o ../phonecam-webrtc .

# 3. Patched scrcpy v5.2 preview client
cd desktop/native && ./build-client

# 4. Blood UI check, tests & build (also runs Python tests)
./desktop/build

# 5. Package standalone Linux tarball + SHA-256 into dist/
./desktop/bundle

# 6. Android Companion tests & debug APK
cd android && ./gradlew testDebugUnitTest assembleDebug

# 7. Repo hygiene check (ignores, binaries, secrets)
./scripts/check-repo.sh
```

---

## Documentation

- [desktop/README.md](desktop/README.md) — Desktop runtime flags, toolchain env vars, and packaging
- [android/README.md](android/README.md) — Android prerequisites, unit tests, and release signing
- [docs/setup-linux.md](docs/setup-linux.md) — Runtime packages vs build toolchains (Arch, Debian/Ubuntu, Fedora)
- [docs/companion-protocol.md](docs/companion-protocol.md) — Wire protocol v1, mTLS pairing, and framing spec
- [docs/decisions.md](docs/decisions.md) — Architectural decision log and trade-offs
- [docs/known-issue-webrtc-rtt-spikes.md](docs/known-issue-webrtc-rtt-spikes.md) — Empirical WebRTC RTT findings and why TCP is default
- [CHANGELOG.md](CHANGELOG.md) — Engineering history and benchmark notes
- [CONTRIBUTING.md](CONTRIBUTING.md) — Contribution guidelines and PR checklist

---

## License

Licensed under the [Apache License, Version 2.0](LICENSE). See [NOTICE](NOTICE) for third-party attributions (`scrcpy`, `Blood`, `wgpu-native`, `Pion WebRTC`, `ZXing`, `BouncyCastle`, and `Stream WebRTC Android`).
