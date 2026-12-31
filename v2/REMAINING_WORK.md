# PhoneCam v2 — Remaining Work & Future Roadmap

Single consolidated checklist of everything left to ship PhoneCam v2 to production on **Linux** and **Windows 11** (macOS is explicitly out of scope).

---

## Already Done & Verified on Linux
- **Protocol & fixtures:** [proto/v1/frame_vectors.json](../proto/v1/frame_vectors.json), [proto/v1/control_vectors.json](../proto/v1/control_vectors.json), `phonecam-proto` golden tests.
- **Core engine:** `phonecam-core` — `PairedStore` atomic `0700`/`0600` persistence, `Preferences::load`/`save` (atomic, defaults `virtual_cam_enabled=true` & `virtual_mic_enabled=true`, sanitizes `Listen`), deterministic `SessionState` rotation-parity machine, backend traits.
- **Media pipeline:** `phonecam-media` — single-decode Annex-B H.264/HEVC → padded `YUYV422`, AAC-ADTS → `s16le` + `peak_dbfs_s16le`, pure-Rust `make_standby_yuyv` / `yuyv_to_rgba` / `yuyv_to_rgba_scaled`, crash-safe `Mp4Recorder` (`Recovery-*` staging, `-tag:v hvc1`, `ffprobe` validation, atomic `hard_link`).
- **Transport:** `phonecam-transport` — in-process `rcgen` ECDSA P-256 + `rustls` mTLS TCP with strict SHA-256 DER pinning (`ring` provider, zero WebRTC in v2 core).
- **Linux backend:** `phonecam-platform-linux` — dynamic `v4l2loopback` discovery (`YUYV` ioctl + optional `gst-launch-1.0 pipewiresink`), real non-monitor `PhoneCam Mic` via `pw-cat` (`F_SETPIPE_SZ=4096`), bounded 200 ms audio ring, standby frame retention.
- **Windows backend contracts:** `phonecam-platform-windows` — Windows 11 (`build >= 22000`) gate, `GetBestRoute` default gateway lookup, `WindowsVirtualCam` / `WindowsVirtualMic` contract validation & doctor checks.
- **CLI:** `phonecam-cli` (`phonecam-v2 doctor [--json]`, `status`, `standby`, `probe`, `pair-code`, `stream`).
- **Native GPU UI:** `phonecam-ui` on pinned `anomalyco/rune` (`fe9b5cfd5409a32d66958d3ecad4645197ae2c75`), `#![forbid(unsafe_code)]`, live `session_worker` wired to `phonecam-transport` + `phonecam-media` + `Mp4Recorder` + Linux virtual devices, single-decode `NativeSurface` (`Format::Rgbx`), headless `--snap` scenes verified, loopback mTLS mock-phone end-to-end test.
- **v1 Linux compatibility:** v1 Blood/Python desktop app still works on Linux with `vcam = true` default and persistent system-wide camera + mic (`desktop/virtual_devices.py`).

---

## 1. Windows 11 Native Virtual Camera (`PhoneCamMfSource.dll`)
**Blocker:** Requires a Windows 11 build host with Visual Studio 2022 Build Tools (`x64` C++) and Windows 11 SDK.

- [ ] Implement COM `IMFMediaSource` / `IMFMediaStream` DLL (`PhoneCamMfSource.dll`) supporting packed `YUY2` (`1920x1080` and `1280x720` @ 30 fps) and continuous standby frame emission when no live stream is active.
- [ ] Register in user mode via `IMFCreateVirtualCamera` with `MFVirtualCameraType_SoftwareCameraSource` and `MFVirtualCameraAccess_CurrentUser` (no kernel driver, no test-signing).
- [ ] Map named shared-memory section `Local\PhoneCamVirtualCamFrameV1` (define fixed header: magic, version, width, height, stride, seq counter, timestamp, YUY2 payload bytes; double-buffered or seqlock).
- [ ] Link COM activation & shared-memory writer in [vcam.rs](crates/phonecam-platform-windows/src/vcam.rs) (`WindowsVirtualCam::start`, `push_yuyv_frame`, `stop`).
- [x] Read the Windows build from the registry with `RegGetValueW`.
- [ ] Authenticode-sign `PhoneCamMfSource.dll`, `phonecam-ui.exe`, and `phonecam-v2.exe`.
- [ ] Verify discovery & live streaming in: **Windows Camera app**, **OBS**, **Isocast** (if available on Windows), **Chrome**, **Edge**, **Firefox**, **Discord**, **Zoom**, **Teams**.

---

## 2. Windows 11 Signed Virtual Microphone (`PhoneCamVirtualAudioDriver`)
**Blocker:** Windows has no user-mode equivalent to `IMFCreateVirtualCamera` or PipeWire `pw-cat`. Requires Windows 11 SDK + matching WDK + external code signing.

- [ ] Fork MIT-licensed `VirtualDrivers/Virtual-Audio-Driver` (Microsoft WDK `SysVAD` sample architecture) into a dedicated repo or `v2/drivers/windows-audio/src/`.
- [ ] Configure capture endpoint identity: driver ID `PhoneCamVirtualAudioDriver`, friendly name `PhoneCam Mic`, format `48 kHz / mono / 16-bit PCM (s16le)`, bounded 200 ms jitter ring.
- [ ] Implement the shared-memory / IOCTL bridge matching `Local\PhoneCamVirtualMicRingV1` and link it in [vmic.rs](crates/phonecam-platform-windows/src/vmic.rs).
- [ ] Obtain signing credentials:
  - [ ] EV Code Signing Certificate **or** SignPath Foundation OSS approval.
  - [ ] Microsoft Partner Center Hardware Developer account.
  - [ ] Run Attestation Signing (or full WHQL HLK submission) so `.inf` / `.cat` / `.sys` install cleanly on Windows 11 with **Secure Boot enabled**.
- [ ] Verify `pnputil /add-driver ... /install` installs silently inside the installer, removes cleanly on uninstall, and never creates a fake speaker sink.
- [ ] Verify `PhoneCam Mic` appears in Windows Sound Settings, OBS, Chrome, Edge, Firefox, Discord, Zoom, and Teams with low latency and no crackle/underrun.

---

## 3. Real Android Phone End-to-End Verification
**Blocker:** Phone was unreachable at `10.48.30.116:42100` during offline build/verification.

- [x] Commit the Android capture tuning and tests separately from the Rust desktop preview.
- [ ] Run live CLI verification against a real phone on the same Wi-Fi/hotspot:
  ```bash
  cd v2
  cargo run --bin phonecam-v2 -- doctor
  cargo run --bin phonecam-v2 -- pair-code --code <6-digit> --addr <phone-ip>:42100
  cargo run --bin phonecam-v2 -- probe
  cargo run --bin phonecam-v2 -- stream --mode preview --seconds 15
  cargo run --bin phonecam-v2 -- stream --mode record --seconds 10
  ```
- [ ] Run `cargo run --bin phonecam-ui` interactively and verify:
  - [ ] Virtual camera (`PhoneCam`) and virtual mic (`PhoneCam Mic`) appear before clicking Preview/Record.
  - [ ] Preview decodes once (check CPU usage) and feeds both GPU preview and virtual camera.
  - [ ] Audio peak meter moves smoothly with voice; `PhoneCam Mic` receives clean 48 kHz mono audio in Isocast, OBS, Chrome, and Firefox.
  - [ ] Portrait/landscape aspect ratio pillarboxing matches v1 (no stretching or cropping).
  - [ ] Live `0° <-> 180°` and `90° <-> 270°` rotation works during recording; cross-parity rotation is blocked during recording and restarts cleanly during preview.
  - [ ] Disconnecting Wi-Fi or killing the phone app cleanly reverts both UI preview and `/dev/videoN` to standby and finalizes any active recording.
  - [ ] Re-launch persists `preferences.json` and resets `MonitorMode::Listen` back to `Meter`.
- [ ] Add Android **in-app release build** verification with real release keystore secrets (so `release.yml` ships `app-release.apk` instead of `app-debug.apk`).
- [ ] Long-duration soak test (30+ minutes continuous 1080p30 HEVC + audio): monitor RSS memory, fd count, A/V drift, thermal throttling, and reconnection stability.

---

## 4. Hosted CI, Release Signing & Installers
- [ ] Push branch and verify GitHub Actions [ci.yml](../.github/workflows/ci.yml) `rust-v2` matrix passes on both `ubuntu-latest` and `windows-latest` (confirm `choco install ffmpeg` + Rune MSVC build + `cargo clippy --workspace --all-targets -- -D warnings`).
- [ ] Add Windows driver build job (manual dispatch / release tag) on a Windows runner with WDK + signing secrets.
- [ ] Configure GitHub Secrets for Android release signing (`PHONECAM_KEYSTORE_BASE64`, `PHONECAM_KEYSTORE_PASSWORD`, `PHONECAM_KEY_ALIAS`, `PHONECAM_KEY_PASSWORD`) and verify [release.yml](../.github/workflows/release.yml) produces signed `app-release.apk`.
- [x] Build portable v2 preview archives with Rust dependency SBOMs and SHA-256 checksums.
- [ ] Build native installers / packages:
  - [ ] **Windows 11:** WiX or NSIS installer bundling `phonecam-ui.exe`, `phonecam-v2.exe`, `PhoneCamMfSource.dll`, and signed `PhoneCamVirtualAudioDriver` (`.inf`/`.cat`/`.sys`).
  - [ ] **Linux:** `.deb` (Debian/Ubuntu), `.rpm` (Fedora), Arch `PKGBUILD`, and/or AppImage with dynamic `v4l2loopback` setup script (`mokutil --sb-state` warning when Secure Boot is enabled) and `pipewire` / `gstreamer` recommendations.
- [x] Generate signed GitHub attestations for release archives, APKs, and checksums.
- [ ] Sign platform installers and native Windows binaries.
- [ ] If a future installer redistributes FFmpeg, review the exact build and its licensing and source distribution obligations. [FFmpeg licensing](https://ffmpeg.org/legal.html)

---

## 5. Post-v2 Feature Parity & Architecture Polish
- [ ] **In-UI pairing flow:** add a minimal 6-digit pairing modal + QR pairing flow inside `phonecam-ui` (currently pairs via `phonecam-v2 pair-code`).
- [ ] **Live speaker monitor (`MonitorMode::Listen`):** implement real-time audio playback sink (`cpal` / PipeWire / WASAPI) with safe launch reset to `Meter`.
- [ ] **Live camera controls in UI:** expose zoom, exposure EV, torch, AF/AE lock, mirror, focus tap, and studio looks (`CtrlMessage::SetZoom`, `SetExposure`, `SetTorch`, `SetLock`, `SetMirror`, `SetFocus`, `SetLook`) already defined in `phonecam-proto`.
- [ ] **Auto-reconnect & sleep/wake recovery:** automatically retry connecting to the paired phone with exponential backoff when the phone app comes online or laptop wakes from suspend.
- [ ] **USB / `adb forward` transport option in v2:** add optional `adb` port-forwarding transport helper feeding the exact same `mTLS TCP` framing loop (keeps zero WebRTC).
- [ ] **Native Linux PipeWire video sink:** replace optional `gst-launch-1.0 pipewiresink` subprocess with `pipewire-rs` (or keep GStreamer as fallback) to remove the extra process on Linux.
- [ ] **System tray & background daemon:** optional minimize-to-tray so `PhoneCam` and `PhoneCam Mic` stay available across apps even when the main window is closed; clean startup/autostart toggle.
- [ ] **Multi-phone selector and pairing UI:** expose the device list, rename, and trust removal in the desktop UI. The CLI already provides `paired` and `forget`.
- [ ] **Shared session engine:** the CLI and GUI share the transport and capture acknowledgement logic. Consolidate the remaining media lifecycle and recording error handling.
- [ ] **Structured logging & crash diagnostics:** add `tracing` + rotating log file inside `state_dir/logs/` and bundle logs via `phonecam-v2 doctor --bundle`.
- [ ] **Update `install.sh` / launcher cutover:** keep v1 Blood/Python intact until v2 passes the live phone + Windows 11 matrix above; then switch default desktop entry to `phonecam-ui` and archive v1.

---

## Quick Verification Commands
```bash
# Full v2 unit, loopback mTLS e2e, and Clippy checks
export PATH="$HOME/.cargo/bin:$PATH"
cd v2
cargo test --workspace
cargo clippy --workspace --all-targets -- -D warnings

# Headless UI visual regression captures (no display server needed)
cargo run --bin phonecam-ui -- --snap /tmp/ui-light.png
cargo run --bin phonecam-ui -- --snap /tmp/ui-dark.png --scene dark
cargo run --bin phonecam-ui -- --snap /tmp/ui-rec.png --scene recording

# Repo hygiene (no secrets, binaries, or stray files)
cd ..
./scripts/check-repo.sh
```
