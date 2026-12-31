# PhoneCam Desktop

The desktop application combines:

- **`ui/`** — Native UI and process controller written in [Blood](https://github.com/anomalyco/blood) (`0.0.24`) with `wgpu-native` (`29.0.1.1`). The UI layer itself is cross-platform (Blood targets Linux, macOS, and Windows); the current media workers and packaging scripts target **Linux**.
- **`capture.py` / `companion.py`** — Python 3 standard-library workers managing USB/ADB `scrcpy`, Companion mTLS TCP (default) or opt-in WebRTC, audio metering, MP4 verification, and `v4l2loopback` virtual camera output.
- **`native/monitor.h` / `native/build-client`** — Minimal patch on top of `scrcpy` v5.2 (SHA-256 verified) producing `native/phonecam-client`.
- **`native/webrtc/`** — Optional Go/Pion WebRTC receiver helper (`native/phonecam-webrtc`), enabled with `PHONECAM_COMPANION_TRANSPORT=webrtc`.

## Runtime Usage

From an extracted standalone archive (or from `desktop/` after building):

```bash
./add-launcher   # install XDG desktop entry once (optional)
./run            # launch PhoneCam
./run --status   # check adb device authorization without starting camera
```

### Virtual Camera & Microphone (All Apps & Browsers)

Load `v4l2loopback` once:

```bash
sudo modprobe v4l2loopback video_nr=2 card_label="PhoneCam" exclusive_caps=1
```

While PhoneCam is running, **PhoneCam** (V4L2 `YUYV` on `/dev/video2`, plus PipeWire `Video/Source` when `gst-launch-1.0` `pipewiresink` is installed) and **PhoneCam Mic** (`Audio/Source`, 48 kHz mono) stay available by default across browsers and desktop apps (Isocast, OBS, Google Meet, Zoom, Discord, etc.). Start **Preview** or **Record** to send live video and phone audio. Toggle **Webcam** to **Off** anytime to release the virtual camera.

To persist across reboots:

- `/etc/modules-load.d/v4l2loopback.conf`: `v4l2loopback`
- `/etc/modprobe.d/v4l2loopback.conf`: `options v4l2loopback video_nr=2 card_label="PhoneCam" exclusive_caps=1`

### Keyboard Shortcuts

| Key | Action |
| --- | --- |
| `Space` | Record or stop and save |
| `P` | Open or close preview |
| `R` | Rotate clockwise by 90° |
| `F` | Switch front/rear |
| `T` | Test microphone or stop test |
| `M` | Cycle preview mic: Off, Meter, Listen |
| `V` | Switch preview: In app, Separate |
| `Escape` | Stop current action or quit if idle |
| `Q` | Finish and quit |

### Transport Override & State Files

- Companion defaults to **mTLS TCP** (`tcp`) with HEVC preference and H.264 fallback.
- To opt into WebRTC: `PHONECAM_COMPANION_TRANSPORT=webrtc ./run`.
- To force `scrcpy` over USB instead of Companion TCP via `adb forward`: `PHONECAM_USB_BACKEND=scrcpy ./run`.
- Preferences live at `${XDG_STATE_HOME:-~/.local/state}/phonecam/preferences`.
- Pinned TLS identities live at `${XDG_STATE_HOME:-~/.local/state}/phonecam/tls/` (`0700` dir, `0600` files).
- Recordings are saved in `~/Videos/PhoneCam`. If MP4 validation fails, keep any `Recovery-*` directory until recovered, then remove it manually.

## Building from Source

See [../docs/setup-linux.md](../docs/setup-linux.md) for runtime and build packages. Both `./build` and `./bundle` honor configurable toolchain paths:

| Env var | Default |
| --- | --- |
| `BLOOD_HOME` | `$HOME/.local/blood` |
| `BLOOD_VERSION` | `0.0.24` |
| `CLANG_DIR` | `$BLOOD_HOME/clang23` |
| `WGPU_DIR` | `$BLOOD_HOME/wgpu` |
| `SCRCPY_DIR` | `$HOME/.local/opt/scrcpy-linux-x86_64-v5.2` |
| `DIST_DIR` | `../dist` |

```bash
# 1. Build native scrcpy preview client (requires Meson, Ninja, C compiler, SDL3 & FFmpeg dev libs)
./native/build-client

# 2. (Optional) Build Go WebRTC helper
(cd native/webrtc && go test -race ./... && go build -trimpath -ldflags="-s -w" -o ../phonecam-webrtc .)

# 3. Run Python unit tests, Blood checks/tests, and build ui/phonecam
./build

# 4. Package standalone tarball + SHA-256 into ../dist/
./bundle
```
