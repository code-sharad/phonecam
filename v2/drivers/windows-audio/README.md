# Windows 11 Virtual Camera & Virtual Microphone Driver Architecture

This directory tracks the Windows 11 native virtual device artifacts required for
zero-setup production support in `phonecam-platform-windows`.

## 1. Virtual Camera — `IMFCreateVirtualCamera` (Driverless, User-Mode)
- **Minimum OS:** Windows 11 (build `22000+`).
- **API:** Media Foundation Frame Server `IMFCreateVirtualCamera` with
  `MFVirtualCameraType_SoftwareCameraSource` and `MFVirtualCameraAccess_CurrentUser`.
- **Format:** Packed `YUY2` (`1920×1080` or `1280×720` @ 30 fps) — matches Linux `v4l2loopback`
  and works across OBS, Isocast, Chrome, Edge, Firefox, Discord, Zoom, and Teams.
- **IPC:** Named shared-memory section `Local\PhoneCamVirtualCamFrameV1` (`PhoneCam` UI/daemon
  writes YUY2 frames continuously, including standby frames when idle, so the camera remains
  selectable even before Preview/Record starts).
- **Signing:** Standard Authenticode code signing on `PhoneCamMfSource.dll` + installer (no
  kernel driver, no WHQL needed).

## 2. Virtual Microphone — Signed WDK / SysVAD Audio Driver
Windows has **no** user-mode equivalent to `IMFCreateVirtualCamera` or PipeWire `pw-cat`.
For zero-setup production quality:
- **Upstream base:** Fork MIT-licensed `VirtualDrivers/Virtual-Audio-Driver` (Microsoft WDK `SysVAD`
  sample architecture).
- **Device identity:** `PhoneCamVirtualAudioDriver`, friendly capture endpoint name **`PhoneCam Mic`**.
- **Format:** 48 kHz, mono, 16-bit PCM (`s16le`), bounded 200 ms jitter ring.
- **IPC:** `Local\PhoneCamVirtualMicRingV1` / device IOCTL feed driven by `WindowsVirtualMic`.
- **Signing prerequisites (external, cannot be done on Linux):**
  1. Extended Validation (EV) Code Signing Certificate **or** SignPath Foundation approval (if
     qualifying OSS).
  2. Microsoft Partner Center Hardware Developer account.
  3. Attestation Signing (or full WHQL HLK submission) so the driver installs cleanly on Windows 11
     with Secure Boot **enabled** (never test-signing mode).
  4. Bundle the signed `.inf` / `.cat` / `.sys` in the WiX/NSIS installer and invoke `pnputil /add-driver ... /install`.

## 3. Build Host Requirements (Windows 11)
- Visual Studio 2022 Build Tools (`x64` C++ workload)
- Windows 11 SDK + Windows Driver Kit (WDK) matching the SDK build
- `cargo build --release --target x86_64-pc-windows-msvc`
