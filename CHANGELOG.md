# PhoneCam Engineering Log, Decisions & Roadmap

Living context document for human contributors and AI agents working on PhoneCam.
Captures what is **actually implemented**, **verified test results**, **empirical device findings**, **architectural trade-offs**, **known limitations**, and the **planned roadmap**.

- Protocol specification: [docs/companion-protocol.md](docs/companion-protocol.md)
- User guide & setup: [README.md](README.md)
- Current branch: `main` (Companion app, low-latency tuning, Blood UI overhaul, and Phase 1 Studio Looks; moved into monorepo layout on 2026-12-27)

---

## Quick Orientation for AI Agents

| Component | Path | Tech / Dependencies |
|---|---|---|
| Desktop UI & controller | `desktop/ui/` (`main.blood`, `recorder.blood`, `window.blood`) | Blood `0.0.24`, Clang 23, `wgpu-native` `29.0.1.1` |
| USB / Wi-Fi (ADB) worker | `desktop/capture.py` + `desktop/test_capture.py` | Python 3 stdlib + `adb`, `scrcpy` 5.2, `ffmpeg`/`ffprobe`/`ffplay`, `parec`/`pacat`/`pactl` |
| Native scrcpy preview client | `desktop/native/monitor.h`, `desktop/native/build-client` | Patched scrcpy v5.2 C binary (`desktop/native/phonecam-client`, SDL3 + FFmpeg libs) |
| Companion Linux worker | `desktop/companion.py` + `desktop/test_companion.py` | Python 3 stdlib + `openssl`, `ip`, `avahi-browse`, `qrencode`, `ffmpeg`/`ffprobe`/`ffplay`, `pacat` |
| Native WebRTC receiver | `desktop/native/webrtc/` → `desktop/native/phonecam-webrtc` (~11 MB) | Go `1.24+` (built locally with `1.27.5`), `pion/webrtc/v4` `v4.2.31`, `pion/interceptor` `v0.1.53` (TWCC + NACK + PLI + SR/RR + Ogg/Opus) |
| Companion Android app | `android/` | Kotlin, `minSdk 31`, `compileSdk 35`, `arm64-v8a`, Camera2, EGL/GLES2, `MediaCodec`, `stream-webrtc-android:1.3.10`, BouncyCastle, offline ZXing, `NsdManager`, no Play Services |
| Android build toolchain | `~/.local/android/` (~929 MB) or JDK 17 + Android SDK 35 | Temurin JDK `17.0.21.1`, SDK cmdline-tools v24.0, `platform-tools`, `platforms;android-35`, `build-tools;35.0.0`, Gradle `8.10.2` |
| Go build toolchain | `~/.local/go/` (~276 MB) | Go `1.27.5` `linux/amd64` (SHA-256 verified) |
| Wire protocol spec | `docs/companion-protocol.md` | Single TCP/TLS 1.3 socket (port `42100`), ECDSA P-256 SHA-256 pinning, 13-byte BE framing |
| Standalone bundle | `dist/PhoneCam-standalone-x86_64.tar.gz` (~40 MB) | Built by `./desktop/bundle` |

### Machine & Reference Device Facts (empirically verified)

- **Laptop:** Intel Core i5-12500H (16 threads), Iris Xe GT2 Graphics, 15 GB RAM, `ufw` active, `avahi-daemon` active, `ffmpeg n9.1`, `openssl 4.1.1`, `python3 3.14`, `qrencode`.
- **Reference phone:** Samsung Galaxy M56 (`SM_M566B`).
- **Hotspot topology:** Laptop default gateway (`ip -4 route show default`, e.g. `192.0.2.1`) is the phone itself on Mobile Hotspot — instant discovery with no mDNS needed. Because `ufw` is active on Linux, the **phone listens** and the **laptop initiates all connections** (zero Linux firewall rules).
- **Galaxy M56 Camera2 `SurfaceTexture` matrix:** `BACK` `SENSOR_ORIENTATION=90`, `FRONT` `270`, logged `st=0,-1,0,0, -1,0,0,0, 0,0,1,0, 1,1,0,1`. `SurfaceTexture.getTransformMatrix()` swaps X/Y axes into upright portrait logical space.
- **Laptop decode headroom:** `1080p` H.264 decodes at `86.8 fps` (2.9× real-time) on the laptop — long-distance lag is caused by the **wireless link + TCP buffering**, not laptop CPU.
- **CPU vs VA-API raw RGBA pipe benchmark (`1920×1080`):**
  - H.264 CPU 2-thread AVX2: **`112.7 fps` / `143.7 ms` first frame** (vs VA-API GPU→CPU readback `96.3 fps` / `152.1 ms`).
  - **H.265 / HEVC CPU 2-thread + `-vf scale`:** **`145.8 fps` / `86.0 ms` first frame** (`1.7×` faster first frame, ~50% lower bitrate!).
- **`ffmpeg n9.1` raw HEVC quirk:** `raw .hevc` → Matroska (`-c:v copy`) fails with `"Can't write packet with unknown timestamp"`, and `libopus + apad + -shortest` yields a zero-duration track in MKV. Fixed by muxing raw HEVC directly into MP4 (`-c:v copy -tag:v hvc1 -movflags +faststart`) with deterministic `adelay`/`atrim` + `apad` + `atrim=duration=<target_dur>`.
- **5 GHz Hotspot empirical check (user verified):** Switching Hotspot from 2.4 GHz → 5 GHz eliminated close-range 1080p lag (down to milliseconds). WebRTC addresses the remaining weak/long-distance/through-wall packet loss and future Zoom/Meet live calls.
- **FFmpeg `n9.1` pipe quirk:** `-fflags nobuffer` caused raw H.264 pipe stalls (~1.1 s, ~2/3 frame drops) and broke AAC pipe output. Omitting it while keeping `-flags low_delay -probesize 32768 -analyzeduration 0 -avioflags direct -threads 2 -fps_mode passthrough -flush_packets 1` reduced first `1920×1080` RGBA frame latency from `1.594 s` → `0.151 s`.

---

## Implemented History & Changes

### 2026-12-27 — WebRTC Diagnosis, Fixes & Default Switched to Companion TCP

- **Root cause verified live on Galaxy M56 (`SM_M566B`) over 5 GHz Wi-Fi 6 Hotspot (`1134.2 MBit/s`, `Power save: off`, ICMP `ping` `1.3–5.7 ms`, avg `2.1–2.7 ms`, `0%` loss):**
  - `LiveBitrate` forced `minBitrateBps` up to `11–12 Mbps`, overflowing the queue (`93 ms`, `2.73%` loss).
  - Local preview/`vcam` overflows fired RTCP PLI every `434 ms` (back-to-back `157–254 KB` IDR storms; `62` PLIs, `183` NACKs, `8,813` lost packets, `656` drops).
  - `stream-webrtc-android:1.3.10`'s `HardwareVideoEncoder` does not set `KEY_LOW_LATENCY=1` / `KEY_PRIORITY=0` and constantly triggers `c2.exynos.hevc.encoder` format changes (`3,293` `CCodecBuffers` lines in 14 s, pushing phone `logd` up to `93.7%` CPU earlier).
- **WebRTC fixes kept for opt-in (`PHONECAM_COMPANION_TRANSPORT=webrtc`):**
  - Capped `LiveBitrate` floor at `1.0–2.0 Mbps` (1080p) / `0.5–1.0 Mbps` (720p) with faster backoff; stopped local preview/`vcam` overflows from sending PLI; raised local queues `3 → 8`; raised `canSendPLI()` throttle `400 ms → 1000 ms`; lowered preview `maxDelay` `120 ms → 80 ms`; lowered start bitrate hints `5 Mbps → 3 Mbps`; removed dead TCP `request_keyframe` forwarding in WebRTC mode; emitted fresh `stats` inside `pollStats` callback; added change-checked UI setters in `MainActivity.kt`.
- **Controlled 14 s live A/B benchmark (1080p30 rear HEVC, 24 Mbps, phone mic):**
  - **Fixed WebRTC:** `0` lost / `0` PLIs (huge drop from `8,813` / `62`), *but* still collapsed to `0.4–1.6 Mbps`, bursty `17–47 fps`, `91–882 ms` RTT, `151 ms` queue, `3,293` `CCodecBuffers` lines, `93.1%` phone app CPU.
  - **Companion mTLS TCP:** locked **`30.0 fps`**, **`0` drops**, **full `24 Mbps` ceiling** (`23.83 Mbps` verified), **`0` `CCodecBuffers` lines**, `82.7%` phone app CPU, no Go helper overhead.
- **Decision & wrap-up:** Flipped `companion.py` default `PHONECAM_COMPANION_TRANSPORT` from `"auto"` to `"tcp"` (WebRTC remains opt-in; SRT noted as future UDP option if long-range wall-walk loss recovery is needed). Full trace recorded in [docs/known-issue-webrtc-rtt-spikes.md](docs/known-issue-webrtc-rtt-spikes.md).
- **Verified:** `go test -race ./...`, `gradle testDebugUnitTest assembleDebug` (+ `adb install -r`), and `python3 -m unittest test_companion.py` (`24/24`).

### 2026-12-27 — USB Image Quality & Color Parity (Companion TCP over `adb forward`) + RTT Spike Doc

- **Root cause of worse USB image/color quality vs Wi-Fi:**
  - Verified empirically on Galaxy M56 recordings and `scrcpy 5.2` source (`CameraCapture.java`): `scrcpy` only sets `TEMPLATE_RECORD` + target FPS range (optional zoom/torch), with **no** explicit Camera2 `AE`/`AWB`/`ANTIBANDING`/`NOISE_REDUCTION`/`EDGE`/`TONEMAP`/`COLOR_CORRECTION_ABERRATION` modes, **no** `StudioLook` (`Balanced` @ `0.75` saved on the M56), and hardcoded `h264`.
  - Color stats comparing a USB clip (`scrcpy` 23.8 Mbps H.264) vs a Wi-Fi clip (Companion `Balanced` 0.75 HEVC): crushed shadows (`YMIN=16`, `YLOW=45` vs `YMIN=30`, `YLOW=54`), darker upper midtones (`YHIGH=141` vs `147`), and red/magenta shift (`VAVG=142.1` vs `140.6`).
  - Also ruled out `desktop/native/monitor.h` `sws_getCachedContext` as the cause: live capture matched `ffmpeg` BT.709 decode within `0.68 / 255` (`R=-0.03, G=+0.09, B=-0.32`).
- **Fix:**
  - `companion.py`: added `persist_ip=True`, `transport_override=None`, and `preconnected=None` to `connect_paired()` / `run_session()` so forwarded USB sessions tunnel over mTLS TCP without overwriting `paired.json` `last_ips` with `127.0.0.1` or running WebRTC over loopback.
  - `capture.py`: added `_try_open_usb_companion()` (`adb -d forward tcp:0 tcp:42100` + single-handshake `preconnected` socket) so **USB automatically uses Companion TCP** (same Camera2 ISP tuning, active Studio Look, HEVC up to `24 Mbps`, zero Wi-Fi RTT spikes, unified phone clock) when the paired Companion app is listening, with seamless automatic fallback to `scrcpy 5.2` otherwise (and `PHONECAM_USB_BACKEND=scrcpy` override). Always removes the ephemeral `adb forward` on exit.
- **Deferred big issue documented:** Created [docs/known-issue-webrtc-rtt-spikes.md](docs/known-issue-webrtc-rtt-spikes.md) capturing the user-reported fast-speech / motion `100 ms → 500–1000 ms` WebRTC RTT spikes, frame drops, prior run metrics, code pointers, ranked hypotheses, and step-by-step next-session plan.

### 2026-12-27 — Higher 1080p bitrate and quicker WebRTC feedback

- Added a 24 Mbps ceiling in the desktop UI, media worker and Companion capabilities. WebRTC can send below this ceiling when constrained by the network or encoder.
- Send transport-wide congestion feedback every 25 ms. Prefer the ICE candidate pair RTT and fall back to video RTCP RTT. Back off for packet loss, a growing sender queue or persistent high RTT. Brief RTT spikes alone no longer reset the encoder floor.
- On the M56, changing the feedback interval alone improved the front portrait test from 1.42 to 3.14 Mbps at the same 16 Mbps setting. Both cameras showed bitrate drops before the change, even with zero unrecovered RTP loss.
- The rear-camera 1080p test averaged 6.08 Mbps over WebRTC and reached a median of 8.79 Mbps in the final eight seconds. On the same hotspot the TCP mode recorded 23.83 Mbps HEVC with the 24 Mbps ceiling. Both clips decoded without errors. A longer rear WebRTC run averaged 7.05 Mbps and recovered to about 30 fps after a loss burst. Rear 720p preview also passed. End-to-end latency was not measured.
- The M56 camera capabilities exposed to PhoneCam did not advertise 10-bit output. The live pipeline stays in SDR with the existing Natural and Balanced looks.

### 2026-12-27 — Live bitrate and Camera2 image quality

- Added a 12 Mbps setting and display of received bitrate, FPS, round-trip time and packet loss for WebRTC. The selected bitrate sets the ceiling.
- Start congestion control at up to 5 Mbps. The Android encoder starts with a 2 Mbps floor at 1080p and adjusts it using packet send delay, RTT and loss. A higher startup floor produced over 700 ms of send delay on the M56 and was reverted.
- Apply automatic exposure, white balance and antibanding, plus real-time noise reduction, sharpening and tone mapping, when the camera supports them. Added an optional Balanced look with a luminance curve and restrained saturation. Natural still bypasses shader grading when its adjustments are neutral.
- On the Galaxy M56 5 GHz hotspot, a rear-camera take at the 12 Mbps setting averaged 9.9 Mbps at about 30 fps, decoded all 622 frames at 1920×1080 and matched all 21 sampled preview images. The preview reported 16 drops during the test. A front portrait take decoded 373 frames with matching audio and video durations. It averaged 1.57 Mbps after network RTT briefly reached 545 ms. RTT measures a network round trip. End-to-end latency still needs a timed visual comparison.
- A Samsung Camera reference recorded 1080p60 H.264 at 28 Mbps with BT.709 metadata. Scene framing differed across the comparison clips. They establish the format baseline and do not establish a calibrated color match.

### 2026-12-27 — Galaxy M56 HEVC corruption and recording recovery

- The M56 negotiated H.265 but sent WebRTC generic fragments with a one-byte descriptor and an Annex B frame. Treating each fragment as a complete NAL inserted extra delimiters and descriptor bytes. In a reproduction with no reported loss, 79 video samples became 84 MP4 frames. That damaged both preview and duration accounting.
- The Linux receiver now recognizes that format and retains RFC 7798 support. It offers RTX and waits for an independent picture after unrecovered packet loss. This can briefly freeze the picture on a weak link. The initial redundant keyframe request was removed.
- WebRTC writes timestamped `video.ts` via `go-astits` and preserves RTP intervals through MP4 publication. RTCP sender reports align the two tracks when available. Short takes use arrival time as a fallback. Missing 20 ms Opus packets are replaced with silence after reordering. TCP HEVC uses the phone's frame timestamps for start alignment and average frame rate.
- Tested the M56 over the 5 GHz hotspot using the desktop worker's preview, record, stop and save paths. A rear take decoded all 933 frames at 1920×1080. A front take decoded 402 frames at 1080×1920. In separate CLI tests all 18 sampled preview frames exactly matched decoded MP4 frames. The selected bitrate remains a ceiling. Observed detail can vary with congestion control. A physical clap and a walk behind walls remain unverified.
- Regression coverage includes a loopback M56-style HEVC sender that drops a packet, a check that the remaining 45 pictures retain a two-second timeline, and tests for Opus loss, RTP wraparound, standard HEVC fragmentation and MP4 timing.
- Rebuild the helper from `desktop/native/webrtc` with `go test -race ./... && go build -trimpath -ldflags="-s -w" -o ../phonecam-webrtc .`. Run `./desktop/build && ./desktop/bundle` at the repository root. The worker and native helper must ship together.

### 2026-12-27 — H.265 / HEVC Upgrade + WebRTC Quality/Tiling/Sync Fixes
- **Real-device bugs fixed (from `Recovery-20261227-160523` / `160738` `ffprobe`):**
  - **2×4 tiled preview & `480×270 @ 600 kbps` collapse:** `MAINTAIN_FRAMERATE` + Linux default `212 KiB` UDP buffer + `maxLate=32` caused `QualityScaler` to downscale `1080→720→540→360→270` every ~5 s and trap GCC at ~500 kbps. Fixed with `-vf scale=<w>:<h>:flags=fast_bilinear`, `MAINTAIN_RESOLUTION`, `pc.setBitrate(min, max, max)`, `b=AS:<max+128>`, `4 MiB` UDP `ICEUDPMux`, `maxLate=256/512`, and PLI on packet loss.
  - **`"Audio timing mismatch"`:** `effective_fps` used `startedAt` (before first frame, stretching video +2.3–2.5 s) and `av_offset_ms` hit the old `450 ms` clamp. Fixed using `firstVideoNs → lastVideoNs` span + deterministic `adelay`/`atrim` + `apad` + `atrim=duration=<target_dur>`.
- **H.265 / HEVC (with automatic H.264 fallback everywhere):**
  - `desktop/native/webrtc/`: registers `video/H265` (`level-id=150`/`120`/`93`) ahead of `video/H264` (`codecs.H265Depacketizer` + `hevcState` VPS/SPS/PPS cache, lazy `-f hevc`/`-f h264` preview decoder).
  - `android/`: `Protocol.isHevcKeyframe`, `MediaStreamer` `MIMETYPE_VIDEO_HEVC` on TCP fallback (with H.264 fallback), `CompanionService` `"hevc": true` capability, `WebRtcStreamer` `minBitrateBps = 1.0 Mbps` (`1080p`) / `500 kbps` (`720p`) + `MAINTAIN_RESOLUTION` + `setBitrate`. `stream-webrtc-android:1.3.10` `libjingle_peerconnection_so.so` includes native H.265 SDP/hardware encoder support.
  - `companion.py`: `_finalize_hevc_mp4()` writes `hvc1`-tagged `.mp4` directly (`-c:v copy -tag:v hvc1 -c:a aac -b:a 160k -movflags +faststart`), bypassing `ffmpeg n9.1`'s raw HEVC → MKV timestamp error.

### 2026-12-27 — WebRTC v1.1 Media Plane (Zero-Copy EGL + Pion Go Receiver + TCP Fallback)
- **Why:** User prioritized real-time, zero-lag 1080p front/rear camera performance over APK size / zero native Linux helpers. Existing mTLS TCP (`42100`) remains the offline signaling, pinning, control, and fallback plane (zero STUN/TURN, zero `ufw` inbound rules).
- **Implemented:**
  - **Protocol spec:** Added Section 8 (WebRTC v1.1 `webrtc_offer` / `webrtc_answer`, `capabilities.webrtc = true`) to [docs/companion-protocol.md](docs/companion-protocol.md).
  - **Native Linux receiver (`desktop/native/webrtc/` → `desktop/native/phonecam-webrtc`, `11 MB`):** Go `1.27.5` + `pion/webrtc/v4` `v4.2.31` with `RegisterDefaultInterceptors` (**TWCC** receiver feedback driving Android GCC, **NACK** retransmission, **SR/RR**, stats) + throttled **PLI** on startup/loss/preview drop. Negotiates H.264 (`640032`/`640c2a`/`42e01f`/`42001f`) with injected `x-google-min/start/max-bitrate` hints + Opus `48 kHz` (`useinbandfec=1;stereo=0`). Streams `/dev/shm/phonecam-*/frame` + `frame_seq` + `peak` + optional `pacat --latency-msec=25`, writes raw Annex-B `.h264` + Ogg/Opus `.opus.ogg`, and emits `av_offset_ms` + `effective_fps` + live stats.
  - **Android sender (`android/`):** Added `io.getstream:stream-webrtc-android:1.3.10` (`abiFilters = ["arm64-v8a"]`, debug APK `32 MB`). Added `WebRtcStreamer.kt` + `externalOutputSurface` hook in `MediaStreamer.kt` + `webrtc_offer`/`webrtc_answer` handling in `CompanionService.kt`. Feeds `MediaStreamer`'s GPU-rendered EGL output (full-FOV rotation, front mirroring, **Studio Looks**, shared viewfinder) straight into `SurfaceTextureHelper` / hardware H.264 encoder with zero CPU copy. Configures `MAINTAIN_FRAMERATE`, `maxBitrateBps`, and unprocessed `AudioSource.MIC` (AEC/AGC/NS disabled) for studio audio.
  - **Python orchestration & quick TCP wins (`companion.py`):** Automatic WebRTC negotiation + transparent fallback to TCP if peer lacks `"webrtc": true`, binary missing, or ICE fails within 5 s (`PHONECAM_COMPANION_TRANSPORT=tcp|webrtc|auto` override). Muxes H.264 + Ogg/Opus with `-itsoffset` (`av_offset_ms`, clamped ±450 ms) into `camera.mkv` for `capture.finish()`. Applied quick TCP fallback wins too: `64 KB` socket buffers (`SO_SNDBUF`/`SO_RCVBUF`, down from `256 KB`), `maxsize=3` preview feeder, and capability-gated `request_keyframe` on preview drop.
  - **Bundle (`desktop/bundle`):** Copies `desktop/native/phonecam-webrtc` into `dist/PhoneCam-standalone-x86_64.tar.gz`.
- **Verified:** Go `-race` tests `4/4` (including real UDP4 loopback H.264 WebRTC recording + `320×240` RGBA preview + `frame_seq`), Android `gradle testDebugUnitTest assembleDebug` (`BUILD SUCCESSFUL`, `32 MB` APK), Python `test_companion.py` (including Ogg/Opus MKV → MP4 finalize + WebRTC→TCP fallback).
- **Pending live check:** `adb devices -l` was empty at build time; plug in Galaxy M56 once to install the new `32 MB` APK and verify WebRTC live (720p/1080p, front/back, Studio Looks, close 5 GHz + long-distance/wall walk, clap A/V sync, `transport: "webrtc"` in `stats`).

### 2026-12-27 — Phase 1: Real-Time Studio Looks & Android Studio UI/UX Redesign
- **Implemented:**
  - `android/app/src/main/java/com/phonecam/companion/StudioLook.kt` (+ `StudioLookTest.kt`, 7 tests): 6 GLES2 GPU shader presets (`Natural`, `Clean`, `Soft Skin`, `Warm`, `Cinema`, `B&W`) with real-time `Intensity`, `Warmth`, `Brightness`, and `Vignette` adjustments.
    - `Natural` uses early bypass when sliders are neutral (zero extra GPU cost).
    - `Soft Skin` uses a 5-tap edge-preserving bilateral filter gated by a BT.601 YCbCr feathered skin mask (keeps eyes, brows, lashes, hair, and background sharp).
    - `Vignette` uses unrotated `vOutTexCoord` so centering is invariant to rotation.
  - Wired shader uniforms into `MediaStreamer.kt`, persisted look state in `phonecam_prefs` (shared with Quick Settings tile), and added `set_look` command + `"studio_looks": true` capability in `CompanionService.kt`.
  - Redesigned `MainActivity.kt` + `activity_main.xml`: 2-tab bottom nav (`Studio` | `Connect`), compact persistent top bar (`PhoneCam`, status pill, OLED Dim, Start/Stop), rounded live viewfinder with `LIVE · 1080p` badge, floating active Look badge, `Show/Hide`, **Hold-to-Compare** raw bypass, grid, tap-to-focus reticle, pinch-to-zoom, single-row telemetry ribbon, horizontal Looks swatch strip, segmented `Camera | Adjust` control tray (no endless scrolling), and enhanced OLED dim screen.
- **Verified:** `glslangValidator -l` clean (`highp` & `mediump`), Gradle `testDebugUnitTest assembleDebug` passed (29/29 JVM unit tests, 0 warnings), bundle rebuilt (`30M`), APK (`21M` debug) installed on Galaxy M56 (`PID=11635`, pairing preserved).
- **Trade-offs / Notes:**
  - Kept strictly dependency-free on Android (pure GLSL ES 1.00 shader already running per frame, `<1 ms` GPU cost, zero extra APK size, zero thermal hit).
  - Laptop Blood UI controls for `set_look` are not wired yet (Android protocol endpoint is ready).

### 2026-12-27 — Rotation / FOV Fix & AIMD Adaptive Bitrate
- **Root causes found empirically from Galaxy M56 recordings & logs:**
  - Aspect-ratio stretch (`~3.13×`, `(16/9)²`) and later narrow vertical framing at `0°` came from `SurfaceTexture.getTransformMatrix()` swapping axes on Samsung Camera2.
  - `1080p` and long-distance `720p` lag was caused by RF link saturation at 8–16 Mbps while laptop decode ran at `86.8 fps`.
- **Implemented:**
  - `MediaTransform.compute()` in `MediaStreamer.kt` (+ `MediaTransformTest.kt` with exact logged `m56BackSt`): uses `displayRotDeg = normalizeRotation(90 - reqRot)` when `isSwapped == true` for full-FOV `scale = 1.0` (`0°` = 16:9 landscape, `90°` = 9:16 portrait, `180°` = flipped 16:9, `270°` = flipped 9:16). Zero crop, zero stretch.
  - AIMD dynamic bitrate in `CompanionService.kt` (`stepAdaptiveBitrate()` using `MediaCodec.PARAMETER_KEY_VIDEO_BITRATE`): drops 30% on congestion down to `2 Mbps` (`1080p`) / `1 Mbps` (`720p`), recovers `+500 kbps` every `3 s` when healthy.
  - Tightened preview queues (`PREVIEW_MAX_VIDEO_FRAMES = 6` / `180 ms` on Android; `_PreviewVideoFeeder(..., maxsize=12)` in `companion.py`) and emitted `stats` JSON (`fps`, `dropped`, `battery`, `temp_c`).
- **Verified:** Python 26/26, Android build 0 warnings, installed on M56.
- **Open check:** Verify front camera `0°` / `90°` orientation on device (flip flag is trivial if inverted).

### 2026-12-27 — Low-Latency Pass, Blood Connection UI Overhaul & Android Studio Controls
- **Implemented:**
  - `TCP_NODELAY` + bounded `256 KB` socket buffers on both Android (`CompanionService.kt`) and Linux (`companion.py`).
  - `AsyncFrameWriter` on Android decoupling `MediaCodec`/`AudioRecord` from TLS socket I/O with priority lanes (`ctrl/heartbeat > audio > video`) and keyframe-aligned preview drop + sync-frame request.
  - `MediaCodec` tuning: `KEY_LOW_LATENCY`, `KEY_PRIORITY = 0`, `KEY_OPERATING_RATE`, `BITRATE_MODE_CBR` (with safe fallback), `KEY_I_FRAME_INTERVAL = 1`, compact ~50 ms `AudioRecord` buffer.
  - `companion.py`: tuned `ffmpeg`/`ffplay`/`pacat --latency-msec=25`, `frame_seq` counter to skip re-reading unchanged `8.3 MB` preview frames, keyframe-aligned preview feeder, control command helpers (`set_zoom`, `set_torch`, `set_exposure`, `set_mirror`, `set_lock`, `request_keyframe`).
  - Blood UI (`desktop/ui/window.blood`, `recorder.blood`, `main.blood`): pinned header/tabs/footer with scrollable body, segmented `USB | Companion | Wi-Fi` tabs, unified status card, `Cancel QR` + tab-switch/close/Escape cleanup (closes stdin to remove `/dev/shm/phonecam-qr-*`), fixed dead USB **Check connection** button inside sheet, `fit_preview` aspect clamping, `frame_seq`-gated reads, `25 ms` preview ticks, sanitized worker error lines.
  - Android studio features: shared-EGL `TextureView` viewfinder, rule-of-thirds grid, tap-to-focus reticle, pinch-to-zoom + zoom chips/slider, torch, AE/AF lock, EV slider, mirror front, auto-listen toggle, `PhoneCamTileService` Quick Settings tile, tap-to-copy IPs, dark unpair confirmation.
- **Verified:** Python 26/26 (`test_capture` 9 + `test_companion` 17), Blood `./build` 16/16, Android JVM tests 22/22, installed on M56.

### 2026-12-27 — Companion App MVP (mTLS + Hotspot/Wi-Fi + Pair Once)
- **Implemented:**
  - `docs/companion-protocol.md` v1.
  - `companion.py` + `test_companion.py` (real loopback TLS 1.3 mTLS tests, QR & 6-digit pairing, certificate pinning, synthetic H.264+AAC MP4 mux/verify via `capture.finish()`, stall timeout, `Recovery-*` preservation).
  - `android/` app: `IdentityStore.kt`, `PairingManager.kt`, `Protocol.kt`, `NetworkUtils.kt`, `QrScanActivity.kt`, `CompanionService.kt`, `MediaStreamer.kt`, `MainActivity.kt`, `PhoneCamTileService.kt`.
  - Wired `Transport.Companion` into `capture.py`, `desktop/ui/*.blood` (backward-compatible 10-field preferences), `build`, `bundle`, and `README.md`.
  - Single monotonic phone clock origin (`SystemClock.elapsedRealtimeNanos()`) eliminating the Galaxy M56 cross-clock jump (`>684,000 s`) seen in `scrcpy` separate-clock paths.
  - Security rules: `usesCleartextTraffic="false"`, zero plaintext sockets, single-use 60 s memory-only tokens/codes, `0600` certs/keys in `0700` dir (`~/.local/state/phonecam/tls/`), zero contacts/location/storage/Bluetooth/Play Services permissions.
- **Verified:** First real-phone Hotspot pairing succeeded; MP4 A/V both started at `0.000 s`.

### Earlier Foundation (`git log`)
- `281ce8b`: Verified Blood managing silent 1080p USB previews on Galaxy M56.
- `550e2e1`: Standalone camera MP4 recording with selectable phone/laptop mic and rotation (`capture.py`).
- `b20aa93`: Embedded preview, live mic controls (`Off`/`Meter`/`Listen`), studio settings.
- `7643fc0`: Responsive PhoneCam Blood window layout.
- `06eeaba`: Sharp camera-resolution previews in embedded view (`native/phonecam-client`).

---

## Key Architectural Decisions & Trade-offs

| Decision | Chosen | Rejected / Alternative | Trade-off |
|---|---|---|---|
| **Network direction** | Phone listens (`42100`), laptop dials out | Laptop listens | Zero Linux `ufw` changes; requires phone app/service open (also satisfies Android 12+ camera privacy). |
| **Security & pairing** | Self-signed ECDSA P-256 + mTLS SHA-256 pinning, offline QR (ZXing) + 6-digit fallback | CA/TLS hostnames, plaintext LAN, ADB Wireless Debugging | IP-independent identity survives Hotspot/Wi-Fi/Tailscale IP changes; works with USB debugging OFF; requires one-time APK install & pairing. |
| **Discovery order** | (1) Default gateway IPv4 → (2) mDNS (`_phonecam._tcp`) → (3) cached last IPs → (4) manual `IP:port` | mDNS only / subnet scan | Instant on Mobile Hotspot where mDNS doesn't run; zero battery-draining polling on Android. |
| **Rotation** | On-phone EGL rotation before H.264 encode | MP4 display-matrix metadata | Matches existing `capture.py` contract (true `1080×1920` portrait pixels); costs minimal GPU work. |
| **Effects placement** | Hybrid: lightweight GLSL Looks on phone; AI blur/beautify/AR on laptop | All AI on phone | Keeps Hotspot phone cool & battery-safe; laptop Iris Xe has plenty of headroom; laptop AI works across USB, Wi-Fi (ADB), and Companion + allows clean original recording. |
| **Core dependencies** | Zero pip deps in `capture.py`/`companion.py`; zero Play Services in APK | Flutter / React Native / Snap SDK | Small, auditable, offline-first codebase; heavier features (WebRTC, AI effects) must live in isolated native helpers or optional venvs. |
| **Current transport** | Single TCP + TLS 1.3 socket | Raw UDP | Simple, reliable on strong Wi-Fi/5 GHz/USB; suffers **head-of-line blocking + TCP buffer bloat at weak/long-distance Wi-Fi** (see below). |

---

## Known Issues & Active Bottlenecks

1. **1080p lag (1–2 s, spikes to 5 s) at weak / long-distance Wi-Fi:**
   - **TCP head-of-line blocking:** one lost packet stalls newer video, audio, and heartbeats inside the single ordered TLS stream.
   - **Kernel buffer bloat:** `CompanionService.kt` sets `sendBufferSize = 256 KB` and `companion.py` sets `SO_RCVBUF = 256 KB` (doubled by Linux to `~512 KB`). At ~2 Mbps (`250 KB/s`), kernel buffers alone hold **1–4 s** of stale video while fooling `AsyncFrameWriter` into thinking socket writes aren't blocking.
   - **ABR lag & floor:** `stepAdaptiveBitrate()` ticks every `500 ms` after writes stall, starts at 8–16 Mbps, and floors `1080p` at `2 Mbps` (vs `1 Mbps` for `720p`).
   - **Recording queue depth:** `RECORD_MAX_VIDEO_FRAMES = 120` (~4 s) intentionally avoids dropping saved frames, amplifying live lag on weak links.
   - **Preview feeder & keyframe recovery:** `companion.py` uses `maxsize=12` (~400 ms) and does **not** call `request_keyframe` after dropping preview frames (`KEY_I_FRAME_INTERVAL = 1`).
   - **Uncompressed preview IPC:** `1080p` raw RGBA frames are `8.3 MB` each (vs `3.7 MB` for `720p`) written atomically via `/dev/shm/phonecam-*`.
2. **No virtual webcam (`v4l2loopback`) output yet:** Zoom, Google Meet, Discord, etc. cannot select PhoneCam directly as a webcam yet.
3. **Debug APK packaging:** `app-debug.apk` is `~21 MB` without R8 shrinking or a persistent release signing key (future release signing key must stay out of git and preserve pairing pins across updates).
4. **Laptop UI parity for Studio Looks:** `set_look` is implemented on Android, not yet exposed in the Blood UI.
5. **Front camera orientation:** Needs quick real-device confirmation at `0°` / `90°` after the `MediaTransform` fix.
6. **Git hygiene:** Companion app, low-latency tuning, UI overhaul, and Phase 1 Studio Looks are currently uncommitted on branch `studio`.

---

## Roadmap (Planned — Not Yet Implemented)

### 1. Live WebRTC Verification & Tuning (Next Immediate Step)
- Install the new `32 MB` WebRTC APK on Galaxy M56 and verify live 720p/1080p, rear/front, Studio Looks, close 5 GHz latency, behind-wall GCC adaptation, and clap A/V sync (plus verify `transport: "webrtc"` stats and automatic TCP fallback when `PHONECAM_COMPANION_TRANSPORT=tcp`).
- Optional future codec/perf tweaks: test H.265 (HEVC) on fallback/recording paths and custom `twcc.SendInterval(50ms)` if GCC ramp needs to react faster.

### 2. Virtual Camera Output (`v4l2loopback`) for Zoom / Google Meet
- Feed decoded live frames (from WebRTC, TCP, or USB) into a `v4l2loopback` device (e.g. `/dev/video*`) so Zoom, Google Meet, OBS, and browsers can pick **PhoneCam** directly as a webcam.
- Expose an explicit **Virtual Camera** toggle in the Blood UI; requires `v4l2loopback` kernel module setup doc (one-time host setup).

### 3. Optional "Pro-Camera" Local Recording Mode (Toggleable)
- **User requirement:** MUST be an **optional mode**, *not* the default — because live webcam calls (Zoom / Google Meet) require real-time streaming to the laptop.
- **Modes:**
  - **Live Stream (default / Zoom & Meet / instant MP4):** real-time WebRTC/TCP stream directly to laptop (supports virtual camera + live recording).
  - **Record on Phone + Auto-Transfer (optional, for standalone long-range takes):** phone records lossless master `1080p`/`4K` MP4 directly to internal flash storage (immune to Wi-Fi dropouts/lag) while streaming a lightweight `540p`/`720p` preview to the laptop for framing & Studio Looks monitoring, then auto-transfers the master MP4 over mTLS Wi-Fi/Hotspot to `~/Videos/PhoneCam/` when stopped (with checksum verification + resume).

### 4. Phase 2: Laptop Offline AI Effects (Optional Separate Worker)
- Separate optional Python venv (`onnxruntime` + `opencv-python-headless` + `numpy`, keeping core workers zero-dependency) running on i5-12500H / Iris Xe (OpenVINO optional).
- Features: **portrait background blur** (half-res person segmentation + feathered mask), **natural face-aware retouch** (keeps eyes/brows/hair sharp), works across **Companion, USB, and Wi-Fi (ADB)**, optional **keep clean original** recording toggle, laptop encode via `h264_vaapi` (or `libx264`).
- Add Blood UI controls for both Phase 1 **Studio Looks** (`set_look`) and Phase 2 **AI Effects**.

### 5. Phase 3 (Optional): Face Landmarks & Overlays + Release Polish
- Offline MediaPipe 468-point landmarks on laptop for subtle virtual key light, makeup/eye enhancement, or fun overlays (avoid closed/cloud-licensed SDKs like Snap Camera Kit).
- Persistent Android **release signing key** (outside git so APK updates keep pairing pins) + **R8 shrinking** + ABI split.
- Optional camera extras: ultrawide/telephoto lens selector, manual ISO/shutter/WB, focus peaking.

---

## Verification Snapshot (Latest Known Results)

| Suite | Command | Status |
|---|---|---|
| Python unit & loopback mTLS tests | `python3 -B -m unittest test_capture test_companion` | **32/32 passed** (incl. USB `adb forward` override/cleanup + `persist_ip=False` + `preconnected` TCP) |
| Go WebRTC receiver & loopback tests | `cd desktop/native/webrtc && go test -v -race ./...` | **5/5 passed** (H.265 + H.264 VPS/SPS/PPS, `b=AS`, UDP4 loopback) |
| Blood check, tests & binary build | `./desktop/build` | `ok: check`, **16/16 passed**, `phonecam` built |
| Android JVM unit tests & APK build | `gradle --no-daemon testDebugUnitTest assembleDebug` | **BUILD SUCCESSFUL**, **0 warnings**, `arm64-v8a` APK (`32 MB`) |
| GLSL ES 1.00 validation | `glslangValidator -l` | Clean (`highp` & `mediump`) |
| Bundle | `./desktop/bundle` | `dist/PhoneCam-standalone-x86_64.tar.gz` (rebuilt with USB Companion TCP routing) |
| Live USB verification (`SM_M566B`) | `capture.py` USB (`adb forward` TCP + `scrcpy` fallback) | Rear `1080p` `24.3 Mbps` HEVC `hvc1` (`30 fps`, `0` drops, `0.4 ms` A/V diff, `0` decode errors); Front `1080×1920` `12.6 Mbps` HEVC; `scrcpy` fallback `rc=0`; `paired.json` unchanged & `adb forward` removed |
