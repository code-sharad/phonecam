# PhoneCam

Record your Android camera and microphone to MP4 (H.265 / H.264) on your
desktop — **offline on your local network**, no cloud account, no OBS setup
required. Optional virtual webcam output (`v4l2loopback`) works with Google Meet
and Zoom.

PhoneCam is structured as a monorepo with two apps sharing one wire protocol:

| Path | Description |
| --- | --- |
| [`desktop/`](desktop/) | Desktop app: cross-platform [Blood UI](https://github.com/anomalyco/blood) (`desktop/ui/`), Python media/mTLS workers (`capture.py`, `companion.py`), patched `scrcpy` v5.2 preview client (`desktop/native/monitor.h`), and optional Go/Pion WebRTC helper (`desktop/native/webrtc/`). Currently targets **Linux**; the Blood UI can be extended to macOS and Windows with platform capture/audio backends. |
| [`android/`](android/) | Android Companion app (Kotlin, minSdk 31 / Android 12+, Camera2 + EGL/GLES2 Studio Looks + `MediaCodec` + mTLS/QR pairing + optional WebRTC). |
| [`docs/`](docs/) | Wire protocol spec ([`companion-protocol.md`](docs/companion-protocol.md)), architecture decisions ([`decisions.md`](docs/decisions.md)), Linux setup ([`setup-linux.md`](docs/setup-linux.md)), and WebRTC RTT notes ([`known-issue-webrtc-rtt-spikes.md`](docs/known-issue-webrtc-rtt-spikes.md)). |
| [`scripts/`](scripts/) | Repo hygiene and verification helpers ([`check-repo.sh`](scripts/check-repo.sh)). |

## Features

- **Companion mode (recommended):** Encrypted TLS 1.3 mTLS with pinned ECDSA P-256 certificates over Mobile Hotspot or Wi-Fi. Pair once via offline QR code (or 6-digit code fallback), then turn USB debugging off completely.
- **USB & Wi-Fi (ADB) modes:** Plug in via USB (automatically uses Companion TCP over `adb forward` for identical image quality and Studio Looks when the Companion app is listening, falling back to `scrcpy` v5.2), or connect over Android 12+ Wireless debugging.
- **HEVC (H.265) TCP default:** Locked 30 fps up to 24 Mbps on 5 GHz Hotspot with zero lag and unified phone timestamps. WebRTC remains opt-in via `PHONECAM_COMPANION_TRANSPORT=webrtc`.
- **In-app or separate preview:** Sharp camera-resolution embedded preview (up to 1920×1080) plus live audio peak metering, or a separate preview window.
- **Virtual webcam:** Optional `/dev/video2` output via `v4l2loopback` for Meet / Zoom.
- **Privacy & offline-first:** Local network only, no telemetry, no screen or system-audio capture. Pairing tokens and codes live in memory only.

## Quick Install (Linux x86-64)

One command installs all required runtime dependencies, configures the
`v4l2loopback` virtual webcam for Google Meet / Zoom, verifies the release
checksum, and adds **PhoneCam** to your application launcher:

```bash
curl -fsSL https://raw.githubusercontent.com/code-sharad/phonecam/main/install.sh | bash
```

Prefer to inspect or download manually? Grab the latest archive and
`SHA256SUMS.txt` from [GitHub Releases](https://github.com/code-sharad/phonecam/releases/latest).
To uninstall later:

```bash
curl -fsSL https://raw.githubusercontent.com/code-sharad/phonecam/main/install.sh | bash -s -- --uninstall
```

## Quick Start

1. **Install the Companion APK** on an Android 12+ phone from [GitHub Releases](https://github.com/code-sharad/phonecam/releases/latest) (or run `adb install -r ~/.local/opt/phonecam/android/phonecam-companion-debug.apk` over USB, or build from [android/README.md](android/README.md)).
2. **Launch PhoneCam** from your application menu (or run `phonecam`).
3. **Pair once:** Open **PhoneCam Companion** on the phone → **Start listening** → **Pair laptop**. On the desktop, click **Connect** → **Companion** → **Show QR code** and scan it with the phone.
4. **Preview & Record:** Choose rear/front camera, rotation, resolution (`720p`/`1080p`), bitrate (`4`–`24` Mbps), and microphone (`Phone` or `Laptop`), then hit **Record** (`Space`). Takes are saved to `~/Videos/PhoneCam`.
5. **Google Meet / Zoom (virtual webcam):** Set **Webcam** to **Meet / Zoom**, keep **Rotate** at **0°**, start **Preview**, reload the browser tab, and pick **PhoneCam** (video only; choose your microphone separately).

## Development

```bash
# Python worker unit tests
cd desktop && python3 -B -m unittest test_capture test_companion

# Optional Go WebRTC helper tests & build
cd desktop/native/webrtc && go test -race ./... && go build -trimpath -ldflags="-s -w" -o ../phonecam-webrtc .

# Build patched scrcpy v5.2 preview client
cd desktop/native && ./build-client

# Blood UI check, tests & build (also runs Python tests)
./desktop/build

# Package standalone Linux archive into dist/
./desktop/bundle

# Android Companion tests & debug APK
cd android && ./gradlew testDebugUnitTest assembleDebug

# Pre-flight hygiene check (ignores, large binaries, secret scan)
./scripts/check-repo.sh
```

See [CONTRIBUTING.md](CONTRIBUTING.md) for conventions, [CHANGELOG.md](CHANGELOG.md) for engineering history and empirical benchmarks, and [docs/setup-linux.md](docs/setup-linux.md) for runtime vs build packages.

## License

Licensed under the [Apache License, Version 2.0](LICENSE). See [NOTICE](NOTICE) for third-party attributions (`scrcpy`, `Blood`, `wgpu-native`, `Pion WebRTC`, `ZXing`, `BouncyCastle`, `Stream WebRTC Android`).
