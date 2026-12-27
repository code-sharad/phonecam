# PhoneCam Technology & Feature Decisions

Complete log of the technology, architecture, security, UX, and feature decisions made in PhoneCam — including the alternatives considered, why each choice won, known trade-offs, and when to revisit them.

- Related docs: [companion-protocol.md](companion-protocol.md), [CHANGELOG.md](../CHANGELOG.md), [README.md](../README.md)
- Scope: Covers the USB/ADB baseline on branch `studio` (`06eeaba`), Wi-Fi (ADB), the Android Companion MVP, low-latency tuning, rotation/ABR fixes, Phase 1 Studio Looks & UI redesign, WebRTC v1.1, and deferred roadmap decisions.

---

## Quick Index

| # | Decision Area | Chosen Option | Status |
|---|---|---|---|
| 1 | Desktop UI & process controller | Blood `0.0.24` + `wgpu-native` `29.0.1.1` | Existing baseline |
| 2 | USB & ADB media backend | `scrcpy` v5.2 + patched C frame sink (`desktop/native/phonecam-client`) | Active |
| 3 | Wi-Fi (ADB) policy | Android 12+ Wireless debugging only (no `adb tcpip 5555`) | Active |
| 4 | Mobile Hotspot wireless architecture | Native PhoneCam Companion Android app | Active |
| 5 | Android app stack | Kotlin + Camera2 + `MediaCodec` + EGL/GLES2 + Views | Active |
| 6 | Android build toolchain | User-space `~/.local/android/` (JDK 17, SDK CLI, Gradle 8.10.2) | Active |
| 7 | Android crypto & QR libraries | `bcpkix-jdk18on:1.79` + `zxing:core:3.5.3` (`arm64-v8a`, `minSdk 31`) | Active |
| 8 | Network direction & firewall | Phone listens (`42100`), laptop initiates outbound connections | Active |
| 9 | Identity & encryption | Self-signed ECDSA P-256 + mTLS SHA-256 cert pinning | Active |
| 10 | Pairing UX | Offline QR code (laptop displays, phone scans) + 6-digit fallback | Active |
| 11 | Discovery order | Default gateway IPv4 → mDNS → cached IPs → manual `IP:port` | Active |
| 12 | Linux media orchestration | Pure Python 3 stdlib (`capture.py`, `companion.py`) + system CLIs | Active |
| 13 | Control & fallback wire protocol | Single mTLS TCP socket + 13-byte BE binary framing + JSON | Active |
| 14 | Real-time media transport | WebRTC v1.1 (`UDP4`, zero STUN/TURN) + automatic TCP fallback | Active |
| 15 | Linux WebRTC receiver | Go `1.27.5` + `pion/webrtc/v4` (`desktop/native/phonecam-webrtc`) | Active |
| 16 | Android WebRTC sender | `io.getstream:stream-webrtc-android:1.3.10` + zero-copy EGL | Active |
| 17 | Linux decode & preview IPC | 2-thread CPU AVX2 FFmpeg decode + `/dev/shm` RGBA + `frame_seq` | Active |
| 18 | Audio codec & A/V sync | Single `elapsedRealtimeNanos()` origin; AAC-ADTS (TCP) & Opus FEC (WebRTC) | Active |
| 19 | Rotation & aspect ratio | On-phone EGL pixel-space `MediaTransform` (100% FOV, `scale = 1.0`) | Active |
| 20 | Congestion control & latency | TWCC/GCC (WebRTC) + AIMD ABR (TCP) + `TCP_NODELAY` & tight queues | Active |
| 21 | Effects & filters placement | Hybrid: lightweight GLSL Looks on phone, AI blur/retouch on laptop | Active / Planned |
| 22 | Phase 1 Studio Looks | 6 GLSL ES 1.00 presets + fine-tunes + Hold-to-Compare | Active |
| 23 | Android UI/UX architecture | 2-tab `Studio \| Connect` nav, hero viewfinder, QS tile, OLED dim | Active |
| 24 | Desktop connection UI | Pinned-frame modal (`USB \| Companion \| Wi-Fi`), unified status card | Active |
| 25 | Settings, secrets & signing | 10-field `preferences` + `0700`/`0600` `tls/` + memory-only secrets | Active |
| 26 | Packaging & `adb` resolution | `$PWD/tools` → `~/.local/opt/scrcpy-…` → `$PATH` + standalone tarball | Active |
| 27 | Virtual webcam (Zoom / Google Meet) | `v4l2loopback` device (`/dev/video*`) via isolated FFmpeg / `scrcpy --v4l2-sink` + UI toggle | Active (needs `v4l2loopback` loaded) |
| 28 | Deferred / planned features | Local record+transfer, Phase 2/3 AI, release signing | Planned |

---

## 1. Desktop UI & Process Controller

- **Chosen:** **Blood `0.0.24`** + Clang 23 + **`wgpu-native` `29.0.1.1`** (`desktop/ui/main.blood`, `recorder.blood`, `window.blood`).
- **Context:** PhoneCam already started as a verified native Wayland/Vulkan Blood prototype (`281ce8b`) managing `scrcpy` previews, so Companion and Wi-Fi work extended the existing app rather than rewriting the desktop UI.
- **Alternatives considered:**
  - **Electron / Tauri (web stack):** richer built-in widgets, PNG/CSS layout out of the box, much heavier RAM/bundle footprint (Electron) or Rust toolchain requirement (Tauri).
  - **C++ / Qt Quick (QML):** Omarchy's own desktop app convention, mature image/dialog widgets, requires rewriting the working Blood controller and UI.
  - **Python GTK / Tk:** simpler integration with `capture.py`, worse custom Vulkan preview texture throughput and visual polish.
- **Why we chose this:** Preserves continuity with the working native Wayland/Vulkan app, fast native binary (`desktop/ui/phonecam`), zero browser runtime overhead, and built-in Blood unit tests (`blood check`, `blood test`).
- **Trade-offs / revisit if:** Blood lacks a built-in PNG decoder (handled via `qrencode` → raw RGBA) and has tighter ownership/UI constraints (e.g., `Msg` cannot derive `Copy` once it carries `str`). Revisit only if future features (rich multi-window studio, complex video shaders inside UI) outgrow `pkg/ui`.

---

## 2. USB & ADB Wireless Media Backend

- **Chosen:** **`scrcpy` v5.2** with a minimal patched desktop client (`desktop/native/phonecam-client` via `desktop/native/monitor.h` and `desktop/native/build-client`), keeping the upstream Android `scrcpy-server` untouched.
- **Alternatives considered:**
  - **OBS + DroidCam / OBS Virtual Camera:** requires OBS setup and external drivers, which PhoneCam explicitly avoids for offline MP4 recording.
  - **`adb shell screenrecord` / custom ADB shell binary:** screen-only capture or extra maintenance, no direct camera-audio framing/metering.
  - **Unpatched `scrcpy` CLI only:** cannot feed embedded RGBA preview frames or live audio peak levels into the Blood UI.
- **Why we chose this:** Upstream `scrcpy` v5.2 already handles Android 12+ Camera2 video + mic over USB/ADB cleanly; patching only the desktop frame sink keeps the Android side unmodified, publishes frames/peaks to `/dev/shm/phonecam-*` without blocking recording, and stays cleanly Apache 2.0 licensed.
- **Trade-offs:** Inherits `scrcpy` / `adb` limitations on Mobile Hotspot and Samsung separate-clock timestamps (normalized in `capture.py:finish()`).

---

## 3. Wi-Fi (ADB) Policy

- **Chosen:** Support **Android 12+ Wireless debugging (`adb pair` + `adb connect`) only**, matching explicit **`IP:port` / `host:port`** endpoints, with unified quality/timeout defaults (`8 Mbps`, `12 s` stall/mic-test timeout).
- **Alternatives considered:**
  - **Legacy `adb tcpip 5555` fallback:** fixed port `5555` across disconnects, *but* requires USB once per reboot and exposes an **unencrypted** TCP port (`0.0.0.0:5555`) on the phone.
  - **Accepting `adb-<id>._adb-tls-connect._tcp` mDNS serials in `adb devices -l`:** survives Android's ephemeral Wireless debugging port rotations, adds serial-matching ambiguity and depends on working multicast mDNS.
  - **Separate Wi-Fi-specific bitrate/timeout defaults up front:** premature complexity before measuring real-device Wi-Fi behavior.
- **Why we chose this:** TLS-encrypted mutual authentication with zero cable needed when both devices share a Wi-Fi router; strict `IP:port` parity validation between `capture.py` and `main.blood` (per-label `<= 63`, host `<= 253`, no leading zeros) avoids mismatched `adb devices -l` comparisons.
- **Trade-offs / limitation discovered:** On Android/Samsung, **Mobile Hotspot turns Wi-Fi STA off** (`wifi_on = 0`), and Android refuses to start `service.adb.tls.port` without a Wi-Fi client connection — Samsung's **Wi-Fi sharing** only repeats an existing Wi-Fi router. That real-world blocker motivated Decision #4.

---

## 4. Mobile Hotspot Wireless Architecture (Companion App)

- **Chosen:** Build a lightweight **PhoneCam Companion Android app** (`android/`) communicating directly over encrypted sockets on the Hotspot / Wi-Fi LAN.
- **Alternatives considered:**
  - **USB cable only:** fastest and zero extra code, but does not solve cable-free shooting.
  - **Hotspot bridge via `adb tcpip 5555` (+ gateway auto-detect):** quick to add and works on Hotspot, *but* stays **unencrypted**, binds `*:5555` on all interfaces, requires USB after every phone reboot, and keeps Developer Options / USB debugging enabled.
  - **`adb tcpip 5555` wrapped in Tailscale:** both reference devices run Tailscale, *but* without root Android's `adbd` still listens unencrypted on `swlan0:5555` too and still resets on reboot.
  - **Bluetooth Classic (PAN/RFCOMM):** practical throughput (~1–2 Mbps) is far too slow for 1080p 30 fps H.264 (4–16 Mbps). Useful only as a future BLE wake/discovery hint.
  - **Existing third-party apps (DroidCam, IP Webcam, Camo):** often unencrypted by default, closed-source, or poorly integrated with PhoneCam's Blood UI, mic selection, and atomic MP4/recovery workflow.
- **Why we chose this:** It is the **only** clean, reboot-proof, truly encrypted, cable-free way on stock Android to get the "pair once, always reconnect" experience of LocalSend/KDE Connect over **Mobile Hotspot** — with zero USB debugging or Developer Options after one-time APK install.
- **Trade-offs:** Larger engineering scope (separate Kotlin APK + Linux receiver). Also respects Android 12+ privacy: apps cannot silently open the camera in the background, so the user opens the app (or Quick Settings tile) once to listen.

---

## 5. Android App Stack

- **Chosen:** **Native Kotlin** + **Camera2** + **`MediaCodec` (H.264)** + **`AudioRecord`** + **EGL14 / OpenGL ES 2.0** + **plain Android Views / AppCompat / Material 3** (`android/`).
- **Alternatives considered:**
  - **Flutter / React Native:** cross-platform UI convenience, but larger APKs, bridge latency, and harder low-level access to `SurfaceTexture` → EGL → `MediaCodec.createInputSurface()` and monotonic A/V timestamps.
  - **CameraX:** simpler API for standard camera apps, but extra abstraction layer over `SessionConfiguration`, EGL shaders, `CONTROL_ZOOM_RATIO`, and zero-copy `MediaCodec` / WebRTC surfaces.
  - **Jetpack Compose:** modern declarative UI, but adds compiler plugin overhead, build time, and dependencies for a compact 2-tab camera control UI.
- **Why we chose this:** Direct hardware encoder/shader access, tight timestamp control, small clean codebase, and minimal runtime overhead on a phone already running Mobile Hotspot.
- **Trade-offs:** Slightly more verbose View/XML and Camera2 boilerplate (`MediaStreamer.kt`, `MainActivity.kt`), mitigated by pure-JVM extracted helpers (`MediaTransform`, `StudioLook`, `PairingManager`, `Protocol`) with fast unit tests.

---

## 6. Android Build Toolchain

- **Chosen:** **Local user-space install under `~/.local/android/`** (~929 MB: Temurin JDK `17.0.21.1`, Android SDK `cmdline-tools;latest` v24.0, `platform-tools`, `platforms;android-35`, `build-tools;35.0.0`, Gradle `8.10.2`), with `android/` kept inside the main `phonecam` repo.
- **Alternatives considered:**
  - **Android Studio:** several GB GUI IDE unnecessary for headless CLI builds.
  - **System `/usr` packages:** pollutes OS packages and differs from PhoneCam's user-space convention (`~/.local/blood`).
  - **GitHub Actions CI only:** slow edit-compile-install loop when iterating on real Galaxy M56 Camera2/EGL bugs.
  - **Separate Git repo for `android/`:** risks protocol drift between desktop `companion.py` and Android Kotlin code.
- **Why we chose this:** Keeps `docs/companion-protocol.md`, desktop, and APK version-locked in one repo; matches `~/.local/blood`; enables fast local Gradle builds and SHA-verified downloads with zero changes to `/usr`.
- **Trade-offs:** No checked-in `gradlew` jar/script yet (uses `~/.local/android/gradle/bin/gradle` directly; easy to add later for portability).

---

## 7. Android Libraries, ABI & Platform Targets

- **Chosen:** `minSdk 31` (Android 12+), `compileSdk 35`, `targetSdk 35`, `abiFilters = ["arm64-v8a"]`, `android:usesCleartextTraffic="false"`, `android:allowBackup="false"`, and minimal deps in [android/app/build.gradle.kts](../android/app/build.gradle.kts):
  - `org.bouncycastle:bcpkix-jdk18on:1.79` (self-signed ECDSA P-256 X.509 cert generation)
  - `com.google.zxing:core:3.5.3` (offline pure-Java QR decoding from Camera2 Y-plane)
  - `androidx.core:core-ktx:1.15.0`, `appcompat:1.7.0`, `material:1.12.0`
  - `io.getstream:stream-webrtc-android:1.3.10` (added with WebRTC v1.1 — see Decision #16)
  - **Zero** Google Play Services, Firebase, analytics, or storage/location/contacts/Bluetooth permissions.
- **Alternatives considered:**
  - **Hidden `sun.security` / internal Android APIs for X.509 generation:** fragile across Android versions and blocked by hidden-API restrictions.
  - **ML Kit / Play Services Barcode Scanner:** requires Google Play Services (breaks de-Googled/offline-first phones).
  - **`journeyapps:zxing-android-embedded`:** pulls its own camera activity, conflicting with our custom Camera2/UI styling.
  - **Multi-ABI universal APK (`armeabi-v7a`, `x86_64`, etc.):** inflates WebRTC native `.so` size dramatically for unused architectures.
- **Why we chose this:** Matches PhoneCam's Android 12+ baseline, keeps certificate generation clean without touching global JCA provider slot 1, stays 100% offline/FOSS, and restricts native WebRTC libraries to `arm64-v8a` (modern Android phones).
- **Trade-offs:** Debug APK grew from `~21 MB` to `~32 MB` after adding WebRTC; R8 shrinking and release signing are planned.

---

## 8. Network Direction & Firewall Model

- **Chosen:** **Phone listens on TCP port `42100`**, and the **laptop initiates all outbound connections** (both mTLS TCP signaling and initial WebRTC UDP ICE checks).
- **Alternatives considered:**
  - **Laptop listens, phone connects out:** requires opening inbound ports in Linux `ufw` (active on the reference laptop) and forces the phone to discover the laptop's changing DHCP IP.
  - **External relay / cloud signaling server:** breaks offline-first, local-only privacy, and adds latency/accounts.
- **Why we chose this:** Zero `ufw` firewall rules needed on Linux; on Mobile Hotspot the phone's IP is always the laptop's default gateway (`192.0.2.1`), making outbound connection instant; stops camera/mic cleanly whenever the phone app/service stops.
- **Trade-offs:** The phone app (or Quick Settings tile) must be started to listen before the laptop can connect.

---

## 9. Identity, Encryption & Authentication

- **Chosen:** **Self-signed ECDSA P-256 certificates** generated once per device + **mutual TLS (prefer TLS 1.3, min TLS 1.2)** with **strict SHA-256 DER fingerprint pinning** (`check_hostname = false`, no CA).
- **Alternatives considered:**
  - **Public CA / Let's Encrypt TLS certs:** impossible/impractical for ephemeral offline LAN/Hotspot IPs (`192.0.2.1`, `192.168.x.x`).
  - **Plaintext TCP / HTTP on Hotspot:** vulnerable to snooping/hijacking on shared Wi-Fi or rogue APs.
  - **SSH / WireGuard tunnel:** extra keys/daemons/setup burden, unnecessary shell surface.
  - **Account/OAuth login:** violates offline-first, no-cloud design.
- **Why we chose this:** Forward secrecy, strong mutual authentication, and **IP-independent identity** — paired devices reconnect seamlessly even when switching between Hotspot, home Wi-Fi, and Tailscale IPs. Unpaired clients are rejected at the app layer before any `start`/`preview`/`record` command can execute.
- **Trade-offs:** Requires a one-time pairing step and preserving the app's signing key across future release updates (otherwise reinstalling with a different key resets app-private storage and requires re-pairing).

---

## 10. Pairing UX

- **Chosen:** **Offline QR code (primary)** — laptop generates a single-use 128-bit random token (60 s TTL), renders a crisp PNG/RGBA QR via `/usr/bin/qrencode` inside the Blood UI, and the phone scans it with Camera2 + ZXing. **Fallback:** single-use **6-digit numeric code** (60 s TTL, max 3 attempts).
- **Alternatives considered:**
  - **Phone shows QR, laptop scans with webcam:** many laptops/desktops lack a webcam or have it covered/in use, and it forces awkward positioning.
  - **6-digit code only:** works, but requires manually typing a code and possibly an IP on every initial setup.
  - **Manual certificate fingerprint comparison:** error-prone for everyday users.
  - **NFC / BLE tap pairing:** extra permissions and hardware quirks not needed for initial one-time setup.
- **Why we chose this:** Zero typing on Mobile Hotspot, works with no laptop webcam, 100% offline, constant-time token/fingerprint verification against MITM, and secrets are memory-only (never logged, saved, or echoed in error messages).
- **Trade-offs:** Requires camera permission before QR scanning (which PhoneCam Companion needs anyway). Note: `desktop/ui/recorder.blood` currently passes `--code` to `companion.py pair-code` as an argv flag while Blood `IoChild` stdin writes are not yet wired (documented in code for future tightening).

---

## 11. Device Discovery Order

- **Chosen:** Deduped ordered candidate list in `companion.py`:
  1. **Explicit `host:port`** (if typed by user)
  2. **Default gateway IPv4** (`ip -4 route show default`)
  3. **mDNS / NSD** (`_phonecam._tcp.local.` via `NsdManager` ↔ `avahi-browse -rpt`)
  4. **Cached last IPs** per paired device (covers static Wi-Fi and Tailscale `100.x.y.z`)
- **Alternatives considered:**
  - **mDNS only:** failed empirically on Android Mobile Hotspot (`swlan0`) and can be blocked by AP isolation or `ufw`.
  - **Active subnet port scan (`nmap`-style sweep):** slow, noisy, and questionable on shared networks.
  - **Manual IP entry only:** poor everyday UX when IPs change.
  - **Bluetooth discovery:** adds Bluetooth permissions and pairing friction.
- **Why we chose this:** Instant zero-config connection on Mobile Hotspot (`default via 192.0.2.1 dev wlo1`), automatic discovery on normal Wi-Fi routers, resilient fallback over Tailscale/static IPs, and zero battery-draining scans on the phone.
- **Trade-offs:** Assumes the phone is the Hotspot gateway when on Hotspot (true for standard Android tethering).

---

## 12. Linux Media Orchestration Stack

- **Chosen:** **Pure Python 3 standard library** (`capture.py`, `companion.py`) invoking existing system CLIs (`openssl`, `ip`, `avahi-browse`, `qrencode`, `ffmpeg`, `ffprobe`, `ffplay`, `parec`, `pacat`, `pactl`).
- **Alternatives considered:**
  - **Third-party Python packages (`cryptography`, `PyAV`, `aiortc`, `qrcode`):** not installed on the system, forces venv management and C wheel dependencies for core functionality.
  - **Full C++ / Rust rewrite of `capture.py` + `companion.py`:** faster micro-overhead, but much slower to iterate on FFmpeg muxing, process cleanup, and atomic MP4 recovery.
- **Why we chose this:** Zero pip dependencies, trivial bundling (`./desktop/bundle`), preserves `capture.py:finish()` MP4 validation and `Recovery-*` safety, and keeps heavy native work isolated to dedicated helpers (`desktop/native/phonecam-client`, `desktop/native/phonecam-webrtc`).
- **Trade-offs:** Spawns subprocesses (`ffmpeg`, `ffplay`, `pacat`) for decode/mux/playback; acceptable because the core pipeline is already I/O- and hardware-encoder-bound, and `1080p` CPU decode runs well above real-time.

---

## 13. Control & Fallback Wire Protocol

- **Chosen:** **Single TLS 1.3 TCP socket** (port `42100`) with a **13-byte big-endian binary header** (`1B type | 4B len | 8B pts_us | payload`) carrying `CTRL_JSON` (`0x01`), `VIDEO_H264` (`0x02`), `AUDIO_AAC` (`0x03`), and empty `HEARTBEAT` (`0x04`, 2 s interval, 12 s timeout).
- **Alternatives considered:**
  - **HTTP/REST + WebSockets:** extra framing/upgrade overhead, less natural for raw Annex-B video + monotonic timestamps.
  - **gRPC / Protobuf:** schema codegen and heavy runtime deps on both Python and Android for ~5 message types.
  - **Dual TCP sockets (control + media):** avoids control blocking behind video, but doubles connection/firewall/auth lifecycle complexity — unnecessary once WebRTC carries media.
- **Why we chose this:** ~100 lines per side, zero external serialization libraries, atomic auth handshake, easy loopback testing, and clean reuse as the **authenticated signaling + control plane** for WebRTC v1.1.
- **Trade-offs:** In TCP fallback mode, packet loss on weak Wi-Fi causes head-of-line blocking across the single ordered TLS stream — solved primarily by WebRTC v1.1 (Decision #14).

---

## 14. Real-Time Media Transport Upgrade (WebRTC v1.1)

- **Chosen:** **WebRTC v1.1 over `UDP4` (zero STUN/TURN)** for `preview` and `record` media, signaled strictly inside the pinned mTLS TCP socket (`webrtc_offer` / `webrtc_answer`), with **automatic transparent fallback to TCP** if unavailable or if ICE fails within 5 s (`PHONECAM_COMPANION_TRANSPORT=tcp|webrtc|auto`).
- **Alternatives considered:**
  - **Staying on TCP/TLS only:** simple and solid on strong 5 GHz, *but* real-world testing showed 1–5 s lag spikes and head-of-line blocking at weak/long-distance Wi-Fi, plus kernel TCP buffers (`256 KB` → `~512 KB` on Linux) held 1–4 s of stale video at ~2 Mbps.
  - **Custom raw UDP + FEC/ARQ protocol:** re-invents DTLS-SRTP, NACK, PLI, jitter buffering, TWCC, and GCC poorly from scratch.
  - **Full Internet WebRTC (public STUN/TURN):** breaks offline-first local privacy and requires external servers.
  - **SRT / RTSP:** SRT adds latency-biased ARQ tuning; RTSP has weak native Android congestion control and no built-in mutual auth.
- **Why we chose this:** Battle-tested **UDP + DTLS-SRTP** (bound cryptographically to the pinned mTLS SDP fingerprints), **TWCC + GCC** real-time congestion control, **NACK + PLI** selective loss recovery without head-of-line blocking, zero STUN/TURN/internet, zero `ufw` inbound rules (laptop initiates UDP checks), and seamless fallback if an AP blocks UDP.
- **Trade-offs:** Increases APK size (`~32 MB` debug) and adds a second binary (`desktop/native/phonecam-webrtc`, `~11 MB`). Also still needs live Galaxy M56 verification (pending USB plug-in to install the `32 MB` build).

---

## 15. Linux WebRTC Receiver Stack

- **Chosen:** **Go `1.27.5`** + **`github.com/pion/webrtc/v4` `v4.2.31`** + **`pion/interceptor` `v0.1.53`** compiled to a standalone static-ish binary `desktop/native/phonecam-webrtc` (`~11 MB`, toolchain in `~/.local/go/`).
- **Alternatives considered:**
  - **Python `aiortc`:** pulls heavy native wheels (`av`, `cryptography`, `pylibsrtp`), slower GC/event loop under 1080p RTP, weaker TWCC/interceptor maturity.
  - **C++ `libwebrtc`:** massive build system (GN/Ninja, tens of GB, hours to build) and painful maintenance.
  - **Rust `webrtc-rs`:** viable, though `rustc`/`cargo` weren't installed and Pion has the most mature Go WebRTC ecosystem and faster compile times.
  - **GStreamer `webrtcbin`:** heavy plugin dependency matrix across user desktops.
- **Why we chose this:** Clean `go test -race`, fast single-binary builds (`11 MB`), built-in `RegisterDefaultInterceptors` (TWCC, NACK, SR/RR, throttled PLI), and zero impact on `companion.py`'s zero-pip-dependency design.
- **Trade-offs:** Adds Go (`~276 MB`) as a build-time dependency only (end users just get the prebuilt `desktop/native/phonecam-webrtc` binary in the bundle).

---

## 16. Android WebRTC Sender Stack

- **Chosen:** **`io.getstream:stream-webrtc-android:1.3.10`** (`WebRtcStreamer.kt`) fed by **`MediaStreamer`'s existing EGL output** via `externalOutputSurface` → `SurfaceTextureHelper` → hardware H.264 `VideoEncoderFactory` (`MAINTAIN_FRAMERATE`, zero CPU copy), with `JavaAudioDeviceModule` using unprocessed `AudioSource.MIC` (AEC/AGC/NS disabled).
- **Alternatives considered:**
  - **Self-building Google `libwebrtc` AAR:** huge disk/build overhead for no gain over a maintained Maven Central build.
  - **Second independent Camera2 session for WebRTC:** Android camera hardware often forbids or throttles dual concurrent sessions and duplicates shader work.
  - **CPU pixel readback (`glReadPixels` / YUV conversion):** destroys latency, heats the phone, and wastes battery.
  - **Default voice-communication audio processing (AEC/AGC/NS):** optimizes for speakerphone calls, not clean studio microphone recording.
- **Why we chose this:** Single Camera2 + EGL pipeline automatically shares **full-FOV rotation**, **front mirroring**, **Studio Looks**, and the **local viewfinder** with both WebRTC and TCP fallback at zero CPU copy cost; unprocessed mic preserves natural voice tone.
- **Trade-offs:** Pulls native `arm64-v8a` WebRTC `.so` into the APK (`~32 MB` debug before R8/release optimization).

---

## 17. Linux Video Decode & Preview IPC

- **Chosen:** **2-thread CPU AVX2 FFmpeg decode** as default (`--hwaccel vaapi` kept opt-in), writing raw RGBA atomically to `/dev/shm/phonecam-*/frame` followed by a tiny ASCII `frame_seq` counter; **no `-fflags nobuffer`**, using `-flags low_delay -probesize 32768 -analyzeduration 0 -avioflags direct -threads 2 -fps_mode passthrough -flush_packets 1`; **keyframe-aligned preview dropping** (`_PreviewVideoFeeder`, `maxsize=12` initial → `maxsize=3` latest TCP fallback).
- **Alternatives considered:**
  - **VA-API hardware decode by default:** empirically benchmarked on the i5-12500H / Iris Xe for raw RGBA pipe output — **`96.3 fps` / `152.1 ms` first frame** vs 2-thread CPU AVX2 **`112.7 fps` / `143.7 ms`**, because GPU→CPU readback negates VA-API's gain for raw RGBA output.
  - **`-fflags nobuffer`:** empirically tested on installed `ffmpeg n9.1` — caused raw H.264 pipe stalls (`~1.1 s`, dropped 2/3 of frames), `Frame num gap` in `ffplay`, and `0`-byte output on `ffmpeg -f aac`.
  - **`-vf fps=20`:** introduced frame-rate-conversion buffering (`1.594 s` first frame vs `0.151 s` after removal).
  - **Dropping arbitrary H.264 P-frames on queue overflow:** smears/corrupts decoded frames until the next IDR; dropping *until the next SPS/IDR keyframe* (and requesting a keyframe) keeps preview clean.
  - **Polling `8.3 MB` `frame` blindly every Blood tick:** wastes memory bandwidth; reading the 4-byte `frame_seq` first skips unchanged frames, and Blood polls at `25 ms`.
- **Why we chose this:** Every single flag and default was verified empirically on the actual laptop hardware, FFmpeg `n9.1`, and real Galaxy M56 footage (`1.594 s` → `0.151 s` startup).
- **Trade-offs:** Native `1080p` RGBA frames are `8.3 MB` each in `/dev/shm` (RAM-only, fast on this 15 GB machine, never hits disk).

---

## 18. Audio Codec, Processing & Timestamp Sync

- **Chosen:**
  - **Single monotonic clock origin** on Android (`SystemClock.elapsedRealtimeNanos()`) shared by video and sample-counted audio.
  - **TCP mode:** 48 kHz mono **AAC-LC with 7-byte ADTS headers** (`128 kbps`, `probesize 4096` decode, `pacat --latency-msec=25`).
  - **WebRTC mode:** 48 kHz mono **Opus** with `useinbandfec=1;stereo=0`, muxed as `.opus.ogg` + `-itsoffset` (`av_offset_ms`, clamped `±450 ms`) into `camera.mkv` for `capture.finish()`.
  - **Unprocessed `MediaRecorder.AudioSource.MIC`** (AEC/AGC/NS off).
- **Alternatives considered:**
  - **Trusting raw vendor `MediaCodec` + `AudioRecord` timestamps:** caused the Galaxy M56 cross-clock jump (`>684,000 s`) seen in `scrcpy`.
  - **Uncompressed PCM16 over wireless:** `768 kbps` extra bandwidth + no in-band FEC packet-loss concealment.
  - **FFmpeg AAC decode `-probesize 16384`:** buffered `~1.02 s` of 128 kbps AAC before emitting audio.
- **Why we chose this:** Real-phone MP4 recordings immediately showed both audio and video starting at **`0.000000 s`** with clean sync, low latency, and natural studio voice quality.
- **Trade-offs:** When laptop mic is paired with wireless phone video, independent clocks still rely on `capture.finish()` end-aligned trimming (clap check recommended for long takes).

---

## 19. Rotation, Orientation & Aspect Ratio

- **Chosen:** **On-phone EGL pixel-space rotation (`MediaTransform`)** before `MediaCodec` encoding, checking `abs(stMatrix[1]) > abs(stMatrix[0])` to detect axis-swapped `SurfaceTexture` matrices and using `displayRotDeg = normalizeRotation(90 - reqRot)` when swapped so every rotation (`0°`/`90°`/`180°`/`270°`) outputs **100% of the sensor FOV (`scale = 1.0`, zero crop, zero stretch)**, plus `fit_preview` clamping on the laptop Blood UI.
- **Alternatives considered:**
  - **MP4 display-matrix rotation metadata only:** breaks players that ignore rotation tags and mismatches `capture.py`'s existing contract expecting true portrait pixels (`1080×1920`).
  - **Naive square NDC rotation (`uMVPMatrix`) without checking `stMatrix`:** caused an empirical **`~3.13×` (`(16/9)² = 3.16×`) horizontal stretch** on the Galaxy M56 (`st=0,-1,0,0,-1,0,0,0,0,0,1,0,1,1,0,1`).
  - **Center-cropping portrait logical `(u,v)` into `16:9` at `reqRot=0`:** fixed stretch, *but* threw away 69% of the sensor (narrow zoomed-in crop) instead of rotating back to full wide `16:9` like a real camera app.
- **Why we chose this:** Pure JVM-tested math verified directly against real Galaxy M56 pixels (`PhoneCam-20261227-145834-yt7ituuy.mp4`) and the logged `m56BackSt` matrix: `0°` = full `16:9` landscape, `90°` = full `9:16` portrait, matching the native camera app.
- **Trade-offs:** Front-camera `0°`/`90°` orientation still needs a quick live check on the M56 (one-line tweak if inverted).

---

## 20. Congestion Control & Latency Tuning

- **Chosen:**
  - **Primary (WebRTC):** TWCC receiver feedback driving Android GCC congestion control + NACK + throttled PLI + `MAINTAIN_FRAMERATE`.
  - **TCP fallback:** `TCP_NODELAY = true`, bounded socket buffers (tightened from `256 KB` → `64 KB` alongside WebRTC v1.1), `AsyncFrameWriter` (priority: `ctrl/heartbeat > audio > video`, preview queue `6` frames / `180 ms`), `MediaCodec` low-latency tuning (`KEY_LOW_LATENCY`, `KEY_PRIORITY=0`, `KEY_OPERATING_RATE`, `BITRATE_MODE_CBR` with fallback, `KEY_I_FRAME_INTERVAL=1`), and **AIMD adaptive bitrate** (`PARAMETER_KEY_VIDEO_BITRATE`: `-30%` on congestion down to `2 Mbps` 1080p / `1 Mbps` 720p, `+500 kbps` every `3 s` when healthy).
- **Alternatives considered:**
  - **Static fixed bitrate (e.g., always 16 Mbps):** saturated Mobile Hotspot RF links at 1080p and long-distance 720p, building multi-second queues even though the laptop decoded at `86.8 fps`.
  - **Synchronous TLS writes on encoder threads:** stalled `MediaCodec` and `glThread` during Wi-Fi bursts.
  - **Unbounded queues to avoid dropping frames:** traded frame drops for multi-second unusable preview lag.
- **Why we chose this:** Prevents buffer bloat and keeps latency low across both close 5 GHz and weak long-distance links without restarting the encoder or dropping keyframes blindly.
- **Trade-offs:** On TCP fallback in `record` mode, `RECORD_MAX_VIDEO_FRAMES = 120` still favors keeping saved frames over cutting live preview latency — WebRTC (and the planned optional local record+transfer mode) solves that cleanly.

---

## 21. Filter, Blur & AR Effects Placement

- **Chosen:** **Hybrid split** — lightweight GPU color/smoothing **Looks on the phone**, heavy **AI background blur, face retouch, and AR landmarks on the laptop**.
- **Alternatives considered:**
  - **All AI effects on the phone:** Galaxy M56 already runs Camera2 + H.264 + AAC + TLS + Mobile Hotspot AP simultaneously; adding AI segmentation/face mesh causes thermal throttling, battery drain, and dropped frames.
  - **All effects (including simple color grades) on the laptop:** misses the nearly free `<1 ms` GPU shader already running per frame on the phone, and adds laptop re-encode work even for simple warmth/contrast.
  - **Proprietary AR SDKs (Snap Camera Kit, Banuba, DeepAR):** closed-source, licensing/accounts/watermarks, often cloud-tethered and heavy — incompatible with PhoneCam's offline, private, open philosophy.
- **Why we chose this:** Uses the **i5-12500H (16 threads) + Iris Xe** where heavy compute belongs, keeps the phone cool, lets laptop AI work uniformly across **Companion, USB, and Wi-Fi (ADB)**, and allows non-destructive "keep clean original" recording later.
- **Trade-offs:** On-phone Studio Looks are baked into the streamed/recorded pixels; laptop AI effects (Phase 2) will live in an isolated optional Python venv so core workers stay zero-dependency.

---

## 22. Phase 1 Studio Looks Design

- **Chosen:** **6 natural, film-grade GLSL ES 1.00 presets** in `StudioLook.kt` / `MediaStreamer.kt`: `Natural` (early zero-cost bypass), `Clean` (clamped 4-tap micro-sharpen), `Soft Skin` (5-tap edge-preserving bilateral filter with feathered BT.601 YCbCr skin mask), `Warm`, `Cinema`, and `B&W`, plus `Intensity`, `Warmth`, `Brightness`, and `Vignette` (centered on unrotated `vOutTexCoord`) and **Hold-to-Compare** raw bypass.
- **Alternatives considered:**
  - **3D LUT `.cube` / PNG texture assets:** extra asset pipeline and texture fetches for looks easily expressed cleanly in compact GLSL math.
  - **Uniform Gaussian blur for "beauty" mode:** turns skin, eyes, lashes, hair, and text plastic/blurry.
  - **Always running full shader math even on `Natural`:** wastes GPU fetches when no look is selected.
- **Why we chose this:** Zero new dependencies, zero extra APK assets, `<1 ms` GPU cost, natural pro-camera results across skin tones (chrominance-based mask), offline `glslangValidator -l` verified (`highp` & `mediump`), and applied identically to both phone preview and laptop stream/recording.
- **Trade-offs:** Skin-tone chrominance mask is a heuristic (not AI face segmentation) — true face-aware retouch and bokeh blur are intentionally scoped to Phase 2 on the laptop.

---

## 23. Android Companion UI/UX Architecture

- **Chosen:** **2-tab bottom-nav layout (`Studio` | `Connect`)**, compact persistent top bar (status pill, OLED Dim, Start/Stop), smart initial tab (`Studio` if paired, `Connect` if unpaired), hero live viewfinder (`TextureView` sharing the encoder's `oesTextureId`, rule-of-thirds grid, tap-to-focus reticle, pinch-to-zoom, active Look badge, Show/Hide, Hold-to-Compare), single-row telemetry ribbon, horizontal color-swatch Looks strip, segmented `Camera | Adjust` tray, opt-in Auto-listen toggle, **Quick Settings tile** (`PhoneCamTileService`), true-black OLED dim overlay, tap-to-copy IPs, and dark Unpair confirmation.
- **Alternatives considered:**
  - **Single long scrolling column (original MVP):** forced users to scroll past giant connection/pairing cards just to adjust zoom, looks, or start streaming.
  - **Silent background camera/mic startup:** forbidden on Android 12–15 for privacy and bad battery behavior.
  - **Opening a second Camera2 stream for the phone preview:** wastes power and can fail on some Android devices.
- **Why we chose this:** Thumb-friendly one-handed ergonomics modeled on pro camera apps (Blackmagic Camera / Halide / Pixel Camera), zero endless scrolling on the shooting screen, zero extra GPU/camera cost for the viewfinder, and full compliance with Android 14/15 foreground-service camera/mic rules.
- **Trade-offs:** Launching from the Quick Settings tile opens `MainActivity` when stopped (required by Android 14/15 FGS rules) instead of silently starting camera in the background.

---

## 24. Desktop Connection UI Overhaul

- **Chosen:** Pinned-header / pinned-tabs / pinned-footer modal (`desktop/ui/window.blood`, `recorder.blood`) with concise segmented tabs (**`USB` | `Companion` | `Wi-Fi`**), scrollable middle body, unified status card with colored dot & single notice line, explicit **`Cancel QR`** button, safe tab-switch/close/Escape cleanup (closing `pair-qr` stdin so `/dev/shm/phonecam-qr-*` deletes immediately), `fit_preview` aspect clamping, and sanitized worker error lines (`extract_error_line`).
- **Alternatives considered:**
  - **Separate setup CLI / extra OS windows:** worse UX for non-technical users.
  - **Locking tab switches while QR polling:** traps users for up to 60 s if they misclicked.
  - **Showing raw subprocess stderr/stdout on failure:** risks echoing secrets or confusing users with stack traces.
- **Why we chose this:** Fixed real usability bugs discovered during testing (including the dead USB **Check connection** button inside the sheet, duplicate `"Working…"` notices, wrong `.Companion` fallback error text, and modal lockouts) without adding desktop dependencies.

---

## 25. Settings, Secrets & Packaging Hygiene

- **Chosen:**
  - **Backward-compatible 10-field positional `preferences`** (`camera rotation microphone quality bitrate view monitor transport wifi_endpoint companion_endpoint`, `-` when unset) — still reads older 7-, 8-, and 9-field files.
  - **`0700` dir / `0600` files** under `${XDG_STATE_HOME:-~/.local/state}/phonecam/tls/`; pairing tokens and 6-digit codes are strictly memory-only and never written, logged, or echoed.
  - **Env-var-driven Android release signing** (`PHONECAM_KEYSTORE_*`), never committing keystores or secrets.
- **Alternatives considered:**
  - **Switching `preferences` to SQLite/JSON:** breaks seamless upgrades from existing 7/8/9-field files for little benefit on 10 scalar settings.
  - **Auto-saving **Listen** preview mode:** risks startling feedback through laptop speakers on next launch (kept unsaved: restores as `Meter` or `Off`).
  - **Committing a debug/release keystore in Git:** severe key-compromise risk.

---

## 26. `adb` Resolution & Standalone Bundle

- **Chosen:** `./desktop/run` sets `PATH="$PWD/tools:$HOME/.local/opt/scrcpy-linux-x86_64-v5.2:$PATH"` and `./desktop/bundle` packages `desktop/ui/phonecam`, `capture.py`, `companion.py`, `desktop/native/phonecam-client`, `desktop/native/phonecam-webrtc`, `docs/companion-protocol.md`, `android/phonecam-companion-debug.apk`, `wgpu-native`, and `scrcpy 5.2` into `dist/PhoneCam-standalone-x86_64.tar.gz`.
- **Alternatives considered:**
  - **Putting `$PATH` ahead of `~/.local/opt/scrcpy-linux-x86_64-v5.2`:** caused checkout runs to pick `/usr/bin/adb` (`37.0.0p1`) while bundled runs picked `tools/adb` (`37.0.4`), risking adb server restarts that drop active Wi-Fi debugging connections.
  - **Requiring users to install Blood/Go/Android toolchains:** impractical for deploying to another Omarchy/Linux laptop.
- **Why we chose this:** Consistent `adb` binary across dev and bundle runs, self-contained single-folder archive for end users.

---

## 27. Virtual Webcam (`v4l2loopback`)

- **Chosen:** Expose an optional **Webcam (`Off` / `Meet / Zoom`)** toggle backed by `v4l2loopback` (`exclusive_caps=1`, preferring a device labeled `PhoneCam`), feeding decoded `yuv420p` through an **isolated** FFmpeg process on Companion/WebRTC (matching `separate` mode) and `--v4l2-sink=/dev/videoN` on the `scrcpy` fallback. The Blood UI probes `python3 capture.py vcam` so missing-driver setup instructions appear inline before starting Preview.
- **Alternatives considered:** Coupling `-f v4l2` as a second output on the RGBA preview FFmpeg process (caused any V4L2 open/busy error or stall to kill the embedded preview); OBS-only virtual camera workflow (extra setup overhead).
- **Trade-offs:** Requires one-time host kernel module loading (`sudo modprobe v4l2loopback video_nr=2 card_label="PhoneCam" exclusive_caps=1`). Carries video only; microphones are selected separately in Meet / Zoom. Preview restarts on setting changes still briefly close `/dev/videoN`.

---

## 28. Deferred & Planned Decisions (Not Yet Implemented)

| Feature | Planned Direction | Alternative(s) Rejected / Deferred | Why Deferred / Notes |
|---|---|---|---|
| **Long-range lossless recording** | **Optional toggle**: *Record on Phone + Auto-Transfer* master MP4 (`1080p`/`4K`) over mTLS with lightweight live preview | Making local recording the *default* | Live webcam calls (Zoom/Meet) require real-time streaming to the laptop, so live stream stays default. |
| **Phase 2: Background blur & face retouch** | Separate optional Python venv (`onnxruntime` + `opencv-python-headless` + `numpy`) on laptop i5-12500H/Iris Xe + `h264_vaapi` encode | Running segmentation/face AI on Galaxy M56; adding heavy pip deps to core `companion.py` | Keeps phone cool and core workers zero-dependency; works across USB, Wi-Fi (ADB), and Companion. |
| **Phase 3: Face landmarks & AR overlays** | Offline MediaPipe 468-point landmarks on laptop | Snap Camera Kit / Banuba / DeepAR | Avoids closed SDKs, licensing, accounts, watermarks, and cloud dependencies. |
| **Laptop UI `set_look` controls** | Wire existing `set_look` protocol command into Blood UI | Phone-only Look control | Android protocol endpoint is already ready (`capabilities.studio_looks == true`). |
| **Android release packaging** | Persistent out-of-git release keystore + R8 shrinking | Shipping `32 MB` debug APK long-term | Preserves pairing pins across APK updates while shrinking size significantly. |
| **H.265 (HEVC) & TWCC interval** | Evaluate H.265 / `twcc.SendInterval(50ms)` only if live WebRTC testing needs more range/quality | Premature codec switch | H.264 already has universal hardware support and low decode overhead. |
