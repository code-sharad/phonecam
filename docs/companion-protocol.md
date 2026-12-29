# PhoneCam Companion Protocol v1

Single-source-of-truth specification shared by the Android Companion app (`android/`) and the Linux media worker (`companion.py`).

## 1. Roles & Network Topology

- **Phone (`android/`)**: listens on TCP port **`42100`** (configurable for tests via `--port` / UI) as a **TLS 1.3 server** while the app is open (or foreground streaming service is active). Uses zero background battery and stops camera/mic immediately on disconnect or heartbeat timeout.
- **Laptop (`companion.py`)**: initiates all outbound TLS connections. Because `ufw` is often enabled on Linux, the laptop never needs an inbound firewall port open.
- **Discovery order (Linux):**
  1. **Default gateway IPv4** from `ip -4 route show default` (`default via <ip> ...`) — instant on Mobile Hotspot (no mDNS needed).
  2. **mDNS / NSD** (`_phonecam._tcp.local.`) advertised by Android `NsdManager`, queried via `avahi-browse -rpt _phonecam._tcp` when available.
  3. **Cached last IPs** stored per paired device (covers static Wi-Fi and Tailscale `100.x.y.z`).
  4. **Explicit address** typed by the user (`host:port` or `IP:port`).

## 2. Cryptographic Identity & Mutual TLS (mTLS)

- Both devices generate an **ECDSA P-256** self-signed X.509 certificate + private key once (`CN=phonecam-laptop` / `CN=phonecam-android`, validity 10 years, permissions `0600` on Linux, app-private storage / Android Keystore on Android).
- **TLS version:** minimum **TLS 1.2**, prefer **TLS 1.3**.
- **No CA / no hostname check:** `check_hostname = false`. Security comes strictly from **SHA-256 pinning of the peer's DER-encoded X.509 certificate** (`sha256(cert_der)` as 64 lowercase hex characters).
- **Linux storage** (`${XDG_STATE_HOME:-~/.local/state}/phonecam/tls/`, directory `0700`, files `0600`):
  - `laptop.key`, `laptop.crt` (PEM)
  - `paired.json` (JSON object mapping `device_id` -> `{device_id, name, cert_pem, sha256, last_ips: [...], port: 42100, paired_at}`).
- **Android storage** (app-private internal files / Encrypted prefs):
  - Identity cert + key (ECDSA P-256)
  - Paired laptop records: `{device_id, name, cert_pem, sha256, paired_at}`
- Unpaired clients can **never** send `start`/`preview`/`record` commands; only `pair_request` is accepted during an explicit 60-second pairing window opened by the user on the phone.

## 3. Wire Framing (Single TLS Socket)

Every message on the TLS stream uses a fixed **13-byte big-endian header**:

```
offset 0..0   uint8   msg_type
offset 1..4   uint32  payload_len  (bytes, max 8 * 1024 * 1024)
offset 5..12  uint64  pts_us       (monotonic microseconds from stream start; 0 for CTRL/HEARTBEAT)
offset 13..   bytes   payload      (payload_len bytes)
```

Message types (`msg_type`):

| Value | Name | Direction | Payload |
|---|---|---|---|
| `0x01` | `CTRL_JSON` | both | UTF-8 JSON object |
| `0x02` | `VIDEO_H264` | phone -> laptop | H.264 Annex-B access unit (SPS/PPS repeated before IDR keyframes) |
| `0x03` | `AUDIO_AAC` | phone -> laptop | One raw AAC-ADTS frame (48 kHz mono, 128 kbps) |
| `0x04` | `HEARTBEAT` | both | Empty (`payload_len = 0`), sent every `2000 ms` while idle or streaming |

Connection timeout: **12 seconds** without any received frame or `HEARTBEAT` closes the socket (and on the phone stops camera & mic immediately; on the laptop finishes partial MP4 or preserves `Recovery-*`).

## 4. Handshake & Pairing

### A. Normal (already paired) connection

1. Phone accepts TLS connection with `wantClientAuth = true` (does **not** fail handshake immediately before checking whether pairing mode is active; or uses two checks in app layer: `isPaired(peerCertSha256)` vs `isPairingActive()`).
2. Laptop connects using its `laptop.crt`/`laptop.key`, verifies the server cert SHA-256 matches the pinned `device.sha256` (if pairing is not requested).
3. Laptop sends `CTRL_JSON`:
   ```json
   {"type": "hello", "v": 1, "role": "laptop", "device_id": "<laptop_sha256_prefix>", "name": "<hostname>"}
   ```
4. Phone checks:
   - TLS peer certificate was presented AND its SHA-256 matches a paired laptop.
   - Sends `CTRL_JSON`:
     ```json
     {"type": "hello_ok", "v": 1, "device_id": "<phone_sha256_prefix>", "name": "<model>", "capabilities": {"video": ["720", "1080"], "fps": 30, "bitrates": [4, 8, 12, 16, 24], "audio_hz": 48000, "rotation_egl": true}}
     ```
   - Otherwise sends `{"type": "error", "code": "unpaired", "message": "Laptop is not paired."}` and closes.

### B. One-time pairing (Offline QR code — primary; 6-digit SAS — fallback)

**Primary QR flow** (no webcam needed on laptop, zero typing on Hotspot):

1. User taps **Pair laptop** on phone -> phone enables pairing window for **60 seconds**, listens on port `42100`, and opens its camera QR scanner.
2. Laptop generates a **single-use 128-bit random token** (32 lowercase hex chars, valid for 60 s in memory only) and displays a QR code containing compact JSON:
   ```json
   {"v": 1, "kind": "phonecam-pair", "laptop_fp": "<64-hex-sha256>", "token": "<32-hex>", "name": "<hostname>"}
   ```
3. Phone scans the QR, obtains `{laptop_fp, token, name}`, and stores `(laptop_fp, token, expires_at)` as the **only** pending pairing target.
4. Laptop discovers phone (`gateway`, `mDNS`, or typed IP) and opens a TLS connection with `laptop.crt`/`laptop.key`.
   - Laptop verifies the peer cert is accepted provisionally during pairing (`pair_mode`), checks `phone_fp` is echoed back consistently inside the pinned handshake, and sends:
     ```json
     {"type": "pair_request", "v": 1, "token": "<32-hex>", "device_id": "<laptop_sha256_prefix>", "name": "<hostname>"}
     ```
5. Phone verifies:
   - Pairing window is open and unexpired.
   - `token` matches the scanned QR token (constant-time compare) AND is consumed immediately (single-use).
   - TLS peer cert SHA-256 equals the scanned `laptop_fp` (constant-time compare).
   - Saves laptop cert PEM + SHA-256 pin.
   - Replies:
     ```json
     {"type": "pair_ok", "v": 1, "device_id": "<phone_sha256_prefix>", "name": "<model>", "phone_fp": "<64-hex-sha256>"}
     ```
6. Laptop verifies `phone_fp` matches the actual TLS peer certificate SHA-256 from `ssock.getpeercert(binary_form=True)`, then saves phone cert PEM + SHA-256 pin in `paired.json`.

**Fallback 6-digit SAS flow** (when QR scanning is unavailable):

1. User taps **Pair with code** on phone -> phone generates a **single-use 6-digit numeric code** valid 60 s and displays it.
2. Laptop connects in pairing mode and sends `{"type": "pair_code", "v": 1, "code": "<6-digits>", "device_id": "...", "name": "..."}`.
3. Phone checks constant-time match (max 3 attempts per window, then closes pairing window), saves laptop pin, and replies `pair_ok` with `phone_fp`. Laptop verifies `phone_fp == actual peer SHA-256` and saves pin.

*(Note: After either pairing method succeeds, the token/code is wiped from memory and never logged, saved, or echoed in error messages.)*

## 5. Streaming Control Messages (`CTRL_JSON`)

### Laptop -> Phone: `start`
```json
{
  "type": "start",
  "mode": "preview",
  "lens": "back",
  "rotation": 0,
  "quality": "1080",
  "bitrate_mbps": 8,
  "fps": 30,
  "audio": true
}
```
- `mode`: `"preview"`, `"record"`, or `"test"` (audio-only mic test, no video, auto-stops after ~4 s).
- `lens`: `"back"` or `"front"`.
- `rotation`: `0`, `90`, `180`, or `270` (clockwise degrees). Phone rotates via EGL before `MediaCodec` so portrait `90`/`270` outputs actual `720x1280` or `1080x1920` H.264 frames, matching `capture.py`'s existing MP4 contract.
- `quality`: `"720"` (`1280x720` landscape) or `"1080"` (`1920x1080` landscape).
- `bitrate_mbps`: `4`, `8`, `12`, `16`, or `24`.
- `audio`: `true` to capture phone microphone (AAC-ADTS 48 kHz mono) and send `AUDIO_AAC`; `false` for video-only (e.g., laptop mic or preview mic off).

### Phone -> Laptop: `started`
```json
{
  "type": "started",
  "width": 1920,
  "height": 1080,
  "fps": 30,
  "audio": true,
  "audio_hz": 48000,
  "audio_channels": 1
}
```

### Laptop -> Phone: `stop`
```json
{"type": "stop"}
```
Phone stops camera & audio cleanly, replies `{"type": "stopped", "reason": "requested"}`, and returns to idle listening (keeping the TLS connection alive or closing cleanly if laptop closes EOF).

### Phone -> Laptop: `stopped` / `error`
```json
{"type": "stopped", "reason": "requested|user_stopped|backgrounded|camera_error"}
{"type": "error", "code": "unpaired|bad_token|busy|camera_unavailable|mic_unavailable|invalid_request", "message": "Human-readable text"}
```

## 6. Timestamp Contract (Single Monotonic Origin)

- When `start` begins, the phone records `origin_ns = SystemClock.elapsedRealtimeNanos()`.
- **Video (`VIDEO_H264`)**: `pts_us` = `(frame_time_ns - origin_ns) / 1000`, clamped `>= 0` and strictly non-decreasing.
- **Audio (`AUDIO_AAC`)**: `pts_us` = `audio_start_offset_us + (total_pcm_samples * 1_000_000 / 48_000)`.
- Because both streams share `origin_ns` on the phone, recordings avoid the Galaxy M56 cross-clock jump (`>684,000 s`) seen with separate encoder/mic origins.
- Laptop writes elementary H.264 (`.h264`) and AAC-ADTS (`.aac`) to `Recovery-*` (or feeds `ffmpeg` directly) and muxes into `camera.mkv` / final `PhoneCam-*.mp4` using the existing `capture.py` `finish()` verification and atomic `os.link` publication.

## 7. Security & Privacy Rules

- `android:usesCleartextTraffic="false"` — zero plaintext HTTP/TCP sockets.
- Pairing tokens and 6-digit codes are single-use, 60 s TTL, memory-only, never logged or saved.
- `paired.json` and TLS private keys are `0600` inside `0700` dirs on Linux and app-private storage on Android.
- No contacts, storage, location, Bluetooth, or Google Play Services permissions/dependencies.
- Phone shows a persistent foreground notification while streaming and stops camera + mic immediately on socket close, heartbeat timeout (12 s), or user tap on Stop.

## 8. WebRTC Media Extension (v1.1)

Used automatically for live `preview` and `record` sessions when both sides support WebRTC (`hello_ok.capabilities.webrtc == true` and Linux `desktop/native/phonecam-webrtc` helper is available). The existing **mTLS TCP socket (`42100`)** remains the authenticated **signaling & control plane** (zero STUN/TURN servers, 100% offline, fallback to TCP streaming if UDP/ICE fails).

### Capability Advertisement

Phone includes `"webrtc": true` (and `"studio_looks": true`, `"studio_controls": true`) in `hello_ok.capabilities`.

### Signaling Messages (`CTRL_JSON` over pinned mTLS TCP)

1. **Laptop -> Phone: `webrtc_offer`**
   ```json
   {
     "type": "webrtc_offer",
     "v": 1,
     "sdp": "<SDP offer with gathered IPv4 host candidates>",
     "mode": "preview",
     "lens": "back",
     "rotation": 0,
     "quality": "1080",
     "bitrate_mbps": 8,
     "fps": 30,
     "audio": true
   }
   ```
   - Laptop gathers full IPv4 UDP host candidates (no STUN/TURN, `UDP4` only) before sending.
   - `sdp` video codecs offer H.265 first, followed by H.264 (`packetization-mode=1;level-asymmetry-allowed=1`, High + Constrained Baseline/Baseline) with `nack`, `nack pli`, `ccm fir`, `goog-remb`, and `transport-cc` feedback plus `x-google-min-bitrate`, `x-google-start-bitrate`, and `x-google-max-bitrate`.
   - `sdp` audio codec offers Opus (`48000/2`, `minptime=10;useinbandfec=1;stereo=0`).

2. **Phone -> Laptop: `webrtc_answer`**
   ```json
   {
     "type": "webrtc_answer",
     "v": 1,
     "sdp": "<SDP answer with gathered IPv4 host candidates>",
     "width": 1920,
     "height": 1080,
     "fps": 30,
     "audio": true,
     "audio_hz": 48000,
     "audio_channels": 1
   }
   ```
   - Android feeds `MediaStreamer`'s GLSL-shaded EGL output (full-FOV rotation, front mirroring, Studio Looks, shared local viewfinder) straight into `SurfaceTextureHelper` / hardware H.265 or H.264 `VideoEncoderFactory` (zero CPU copy).
   - Android configures `RtpSender` with `maxBitrateBps = bitrate_mbps * 1_000_000`, an adaptive bitrate floor based on sender queue, RTT and loss, `maxFramerate = fps`, and `degradationPreference = MAINTAIN_RESOLUTION`.
   - Audio uses `JavaAudioDeviceModule` with `MediaRecorder.AudioSource.MIC` and AEC/AGC/NS disabled for natural studio voice (when `audio == true`; omitted when `audio == false`).

3. **Security & Firewall**
   - Because SDP (`a=fingerprint:sha-256 ...`) travels strictly inside the SHA-256-pinned mTLS TLS 1.3 socket, DTLS-SRTP media is cryptographically bound to both paired devices.
   - Laptop sends initial STUN/ICE UDP checks toward the phone's IPv4 candidate so stateful firewalls (`ufw`) require zero inbound rules.

4. **Control Plane & Teardown**
   - `stop`, `heartbeat` (12 s stall watchdog), `stats`, `set_zoom`, `set_torch`, `set_exposure`, `set_focus`, `set_lock`, `set_mirror`, `set_rotation`, `set_auto_rotate`, `set_look`, and `request_keyframe` continue operating identically over mTLS TCP.
   - `set_focus` accepts either `{"type": "set_focus", "x": 0.5, "y": 0.5}` (normalized `0..1` display coordinates) or `{"type": "set_focus", "reset": true}` to return to continuous video AF.
   - `set_rotation` accepts `{"type": "set_rotation", "rotation": 0|90|180|270}`. Same-parity rotations (`0↔180`, `90↔270`) update immediately on the GPU with zero stream restart (even while recording). Cross-parity rotations (`0/180↔90/270`) reply with `"restart_required": true`.
   - `set_auto_rotate` accepts `{"type": "set_auto_rotate", "enabled": true|false}`. When enabled during streaming, the phone monitors its orientation sensor (with hysteresis and debounce), flips same-parity angles live on the GPU, and emits `camera_state` with `"requested_rotation"` on cross-parity changes during preview only (never restarting an active recording).
   - `set_look` accepts any subset of `preset` (`natural`, `clean`, `soft_skin`, `warm`, `cinema`, `bw`, `balanced`), `intensity` (`0..1`), `brightness` (`-0.25..0.25`), `warmth` (`-0.30..0.30`), and `vignette` (`0..0.60`).
   - Phone replies with `{"type": "control_ok", "cmd": "<cmd>", "state": {...}}` and pushes `{"type": "camera_state", "source": "caps|phone", ...}` (including `rotation`, `auto_rotate`, and optional `requested_rotation`) when capabilities are known right after `started`/`webrtc_answer` and when controls change locally on the phone.
   - Either `stop`, TCP close, heartbeat timeout, or ICE failure immediately closes the WebRTC `PeerConnection` and releases camera & microphone.
   - If WebRTC negotiation or ICE fails within 5 seconds (e.g., AP blocks UDP), the laptop falls back transparently to the TCP streaming path (`start` command).



5. **Receiver and recording**
   - Each H.265 frame ends at the RTP marker. The receiver supports RFC 7798 and the M56 Android build's generic WebRTC packetization. The latter begins a frame with descriptor 0x02 or 0x03 followed by an Annex B start code. Remove one descriptor byte per packet and concatenate the fragments without extra delimiters.
   - RTX is offered for both codecs. When the reorder window expires with a gap, discard dependent pictures and request a new keyframe. The last complete picture stays on screen until decoding can resume.
   - The helper writes `video.ts` with the original 90 kHz RTP intervals. Sender reports align video and phone audio when available. Short clips fall back to arrival times. The receiver reorders Opus packets and fills bounded losses at the M56's 20 ms packet interval with silence.
   - The worker stream-copies video to MP4, tags HEVC as `hvc1`, converts audio to AAC, and validates resolution, frame count and track timing before publication. A failed save leaves nonempty source media in `Recovery-*`.
