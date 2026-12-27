# Linux Setup & Dependencies

This guide separates **runtime packages** (needed to run a prebuilt release tarball) from **build toolchains** (needed to compile PhoneCam from source).

## 1. Runtime Dependencies

Required to run PhoneCam on x86-64 Linux (Wayland/Vulkan):

- Python 3 (standard library only — no `pip` packages)
- FFmpeg (`ffmpeg`, `ffprobe`, `ffplay`) and shared libs (`libavformat`, `libavcodec`, `libavutil`, `libswscale`, `libswresample`)
- SDL3
- PulseAudio tools (`pactl`, `parec`, `pacat`, usually via `pipewire-pulse` or `pulseaudio-utils`)
- OpenSSL (`openssl`)
- `iproute2` (`ip`), `avahi` (`avahi-browse`, optional for Wi-Fi mDNS), `qrencode` (for QR pairing)
- `xdg-open` (`xdg-utils`)
- Optional: `v4l2loopback` kernel module for Google Meet / Zoom virtual camera

### Arch Linux / Omarchy

```bash
sudo pacman -S --needed python ffmpeg sdl3 libpulse openssl iproute2 avahi qrencode xdg-utils
# Optional virtual webcam:
sudo pacman -S --needed v4l2loopback-dkms
```

### Debian / Ubuntu

```bash
sudo apt-get update
sudo apt-get install -y python3 ffmpeg libsdl3-0 pulseaudio-utils openssl iproute2 avahi-utils qrencode xdg-utils
# Optional virtual webcam:
sudo apt-get install -y v4l2loopback-dkms
```

### Fedora

```bash
sudo dnf install -y python3 ffmpeg SDL3 pulseaudio-utils openssl iproute avahi-tools qrencode xdg-utils
# Optional virtual webcam:
sudo dnf install -y v4l2loopback
```

*(Note: standalone bundles include `libwgpu_native.so`, `scrcpy` v5.2 server/tools + `adb`, and PhoneCam's patched `phonecam-client`.)*

## 2. Build Toolchains

### Patched `scrcpy` preview client (`desktop/native/build-client`)

Needs `meson`, `ninja`, a C compiler, `pkg-config`, `curl`, and development headers for SDL3 and FFmpeg:

- **Arch:** `sudo pacman -S --needed meson ninja gcc pkgconf curl sdl3 ffmpeg`
- **Debian/Ubuntu:** `sudo apt-get install -y meson ninja-build gcc pkg-config curl libsdl3-dev libavcodec-dev libavformat-dev libavutil-dev libswscale-dev libswresample-dev`
- **Fedora:** `sudo dnf install -y meson ninja-build gcc pkgconf-pkg-config curl SDL3-devel ffmpeg-free-devel`

### Blood UI (`desktop/build`)

- [Blood `v0.0.24`](https://github.com/anomalyco/blood/releases/tag/v0.0.24) (`blood-0.0.24-linux-x86_64.tar.gz`)
- Clang 23 (`clang`)
- [`wgpu-native` `v29.0.1.1`](https://github.com/gfx-rs/wgpu-native/releases/tag/v29.0.1.1) (`wgpu-linux-x86_64-release.zip`)
- Wayland, XCB, xkbcommon, FreeType, HarfBuzz, and Fontconfig development headers
- Optional: `bubblewrap` (`bwrap`) if `wgpu-native` headers are staged in `$HOME/.local/blood/wgpu` rather than `/usr/local`.

### Optional Go WebRTC helper (`desktop/native/webrtc`)

- Go `1.24+` (Go `1.24`–`1.27` supported; see `desktop/native/webrtc/go.mod`)

### Android Companion (`android/`)

- JDK 17 (e.g. Eclipse Temurin 17)
- Android SDK command-line tools with `platform-tools`, `platforms;android-35`, `build-tools;35.0.0`
- Gradle `8.10.2` is fetched automatically by `android/gradlew`.

## 3. Standalone `scrcpy` Tools for Running from Source

To avoid restarting `adb` with mismatched versions, place `scrcpy-linux-x86_64-v5.2` at `~/.local/opt/scrcpy-linux-x86_64-v5.2` or pass `SCRCPY_DIR=/path/to/scrcpy-linux-x86_64-v5.2` to `./desktop/run` and `./desktop/bundle`.
