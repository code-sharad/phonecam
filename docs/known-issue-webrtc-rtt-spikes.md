# Known Issue: WebRTC RTT Spikes (100 ms → 500–1000 ms) & Occasional Frame Drops on Fast Speech / Motion

- **Status:** Diagnosed & partially mitigated (2026-12-27 live A/B verified on Galaxy M56 `SM_M566B`). Recommended default over 5 GHz Hotspot: **Companion TCP** (`PHONECAM_COMPANION_TRANSPORT=tcp`), with WebRTC kept available for testing.
- **Severity:** High (degrades live responsiveness & lip-sync feel on Companion Wi-Fi/WebRTC).
- **Priority camera:** Rear camera (`1920×1080`, 30 fps, HEVC) — user confirmed rear matters most.
- **Workaround right now:**
  - Plug in **USB** (now routes through Companion mTLS TCP via `adb forward` when Companion is listening — full `24 Mbps` HEVC, Studio Looks + Camera2 ISP tuning, zero Wi-Fi RTT spikes, instant scrcpy fallback otherwise).
  - Over 5 GHz Wi-Fi/Hotspot, `PHONECAM_COMPANION_TRANSPORT=tcp ./run` achieved `23.83 Mbps` rear 1080p30 HEVC cleanly in testing, though without UDP's packet-loss recovery at long distance.

---

## 1. User-Reported Symptom

On Galaxy M56 (`SM_M566B`) over 5 GHz Mobile Hotspot using WebRTC:
- Overall picture quality and steadiness are noticeably better after the `24 Mbps` ceiling + `25 ms` TWCC feedback changes.
- **Remaining big problem:** Intermittent frame drops occur, and when the user talks fast / moves their mouth quickly (*"when I try to say something fast"*), **RTT jumps from `~100 ms` up to `500 ms` or `1000 ms`** before settling back down.

---

## 2. Empirical Evidence Collected So Far (2026-12-27)

From real Galaxy M56 5 GHz Hotspot runs (recorded in [CHANGELOG.md](../CHANGELOG.md)):

| Run | Mode / Settings | Observed Result |
|---|---|---|
| `base-front` | WebRTC, 16 Mbps ceiling, old TWCC interval | Tail median `1.01 Mbps`, `0` loss, `0` drops |
| `base-rear` | WebRTC, 16 Mbps ceiling, old TWCC interval | Tail median `1.59 Mbps`, `0` loss, `0` drops |
| `feedback-front` | WebRTC, 16 Mbps ceiling, `25 ms` TWCC | Tail median `4.01 Mbps` (`1.42 → 3.14 Mbps` avg) |
| `feedback-rear` | WebRTC, 16 Mbps ceiling, `25 ms` TWCC | Tail median `6.35 Mbps` (`5.29 Mbps` avg) |
| `final-front` | WebRTC, 24 Mbps ceiling, `25 ms` TWCC, relaxed RTT backoff | `24.7 s`, avg `6.15 Mbps`, tail median `9.11 Mbps`, **`38` lost**, **`14` drops** |
| `final-rear` | WebRTC, 24 Mbps ceiling, `25 ms` TWCC, relaxed RTT backoff | `18.7 s`, avg `6.08 Mbps`, tail median `8.79 Mbps`, `0` lost, `0` drops |
| `rear-steady` | WebRTC, 24 Mbps ceiling, `25 ms` TWCC, 32 s | `30.5 s`, avg `7.05 Mbps`, hit **`558 ms` RTT**, **`179 → 224` lost**, dipped **`27 → 9 → 17 → 6 fps`** before recovering to `~30 fps` / `9.7 Mbps` |
| `tcp-rear` | Companion TCP (`PHONECAM_COMPANION_TRANSPORT=tcp`), 24 Mbps | **`23.83 Mbps`** HEVC 1080p30, clean decode |
| `rear-720` | WebRTC 720p preview, 8 Mbps ceiling | `1.0–2.6 Mbps`, `29–30 fps`, RTT `65–118 ms`, `0` lost |

Key observation:
- **Even `~100 ms` baseline RTT on a single-hop 5 GHz Mobile Hotspot is already abnormally high** (a clean 5 GHz direct phone-to-laptop hop should normally sit around **`2–15 ms`** idle, `15–40 ms` under load). That strongly points to **Wi-Fi queueing / buffering / power-save / pacing or sender-side stall**, *not* radio propagation time!
- Notice in `rear-steady`, RTT jumped **`113 ms → 234 ms → 558 ms`**, accompanied by bursts of `99 → 179 → 224` lost packets while bitrate surged `9.5 → 11.9 Mbps`.

---

## 3. Relevant Code Locations

- **Android bitrate & RTT controller:** [LiveBitrate.kt](../android/app/src/main/java/com/phonecam/companion/LiveBitrate.kt)
  - `low = 1_000_000` (1080p) / `500_000` (720p), `goal = min(ceiling, 12_000_000)` (1080p) / `5_000_000` (720p), initial `floor = 2_000_000` (1080p).
  - `highRttSamples = if (rttMs >= 160) minOf(3, highRttSamples + 1) else 0`
  - `congestion = queueMs >= 75 || loss >= 0.025 || highRttSamples >= 3 || (sentKbps in 0 until floor / 2500 && queueMs >= 40)`
  - `healthy = rttMs in 0..115 && queueMs in 0..30 && loss < 0.01 && sentKbps > 0`
  - **Risk to check:** `LiveBitrate` only adjusts the *minimum floor* every `1 s`, and calls `peerConnection.setBitrate(minBps, null, maxBps)` on changes. Because `goal` climbs up to `12 Mbps` (`floor` = `12 Mbps`!), once the link's burst capacity dips for even 100 ms, a forced floor above link capacity will **fill the Wi-Fi AP/driver queue rapidly → 500–1000 ms RTT spike + packet drop burst** before `highRttSamples >= 3` (3 full seconds!) even triggers!
- **Android WebRTC setup & stats:** [WebRtcStreamer.kt](../android/app/src/main/java/com/phonecam/companion/WebRtcStreamer.kt)
  - `pollStats()` reads `candidate-pair.currentRoundTripTime` (fallback `remote-inbound-rtp.roundTripTime`).
  - `configureVideoSenderParameters()` sets `MAINTAIN_RESOLUTION`, `scaleResolutionDownBy = 1.0`, `bitratePriority = 4.0`, and `peerConnection.setBitrate(minBps, start, maxBps)` (`start = 5_000_000` initially).
  - `SurfaceTextureHelper` feeds `MediaStreamer`'s GLSL EGL frames straight into `DefaultVideoEncoderFactory` (`enableH264HighProfile = true`).
  - **Check `JavaAudioDeviceModule` / Opus / pacing interactions** during speech spikes (mic activity changes Opus DTX/VBR packet rate and bitrate simultaneously with lip/head motion).
- **Linux WebRTC receiver:** [desktop/native/webrtc/main.go](../desktop/native/webrtc/main.go)
  - Line ~154: `webrtc.WithTWCCOptions(twcc.SendInterval(25*time.Millisecond))`
  - Lines ~161–177: `ICEUDPMux` with `4 MiB` recv / `2 MiB` send UDP4 buffer.
  - Line ~145: Opus `minptime=10;useinbandfec=1;stereo=0;sprop-stereo=0;maxaveragebitrate=96000`.
  - Lines ~390–430: `samplebuilder` reorder window (`256` / `120 ms` preview, `512` / `400 ms` record) + PLI throttle (`400 ms`).
  - Note: Check `b=AS:` in [desktop/native/webrtc/h264.go](../desktop/native/webrtc/h264.go) (`b=AS:<maxKbps+128>`) and whether `setBitrate()` resets GCC probing/pacer state when called repeatedly.
- **UI telemetry & stats path:** [companion.py](../companion.py) and [CompanionService.kt](../android/app/src/main/java/com/phonecam/companion/CompanionService.kt) (`maybeSendStats()` polls every `1 s`).
- **Existing Android encoder details:** `c2.exynos.hevc.encoder` (Samsung Exynos hardware HEVC).

---

## 4. Ranked Root-Cause Hypotheses to Test Next

1. **Forced `LiveBitrate` `floor` pushing past real Hotspot burst capacity (VERY HIGH):**
   - Raising `floor` up to `12 Mbps` overrides GCC's natural backoff. On fast motion/speech, the Exynos encoder emits larger P-frames/IDR bursts that fill Samsung's SoftAP/Wi-Fi TX queue → RTT explodes `100 ms → 500–1000 ms`, followed by packet drops & fps plunge (`27 → 9 → 6 fps`).
   - Also check whether calling `peerConnection.setBitrate()` dynamically triggers bursts or disrupts pacer state in `stream-webrtc-android:1.3.10`.
2. **Baseline `~100 ms` RTT = SoftAP / Wi-Fi power-save or client queue bloat (HIGH):**
   - Measure **raw `ping -c 30 <phone-gateway-ip>`** both *idle* and *while streaming* (720p vs 1080p, TCP vs WebRTC, screen on vs dimmed).
   - If `ping` is already `~100 ms` idle, Android Hotspot power-save / Intel Wi-Fi `wlo1` power-save (`iw dev wlo1 get power_save`) is adding latency before WebRTC even starts!
   - If `ping` is `3–10 ms` idle and jumps to `500–1000 ms` *only* during WebRTC video bursts, it is **100% SoftAP/kernel bufferbloat from WebRTC pacing/overshoot**.
3. **Encoder keyframe / motion burst sizing (MEDIUM-HIGH):**
   - Fast speech + head/lip motion increases spatial/temporal delta suddenly. Check `c2.exynos.hevc.encoder` frame size distribution (`ffprobe -show_frames` `pkt_size` spikes) and whether `CBR` vs `VBR` or periodic PLIs from packet loss trigger huge `100–300 KB` IDR frames that clog the Hotspot TX ring.
   - Note: `previewPipe` drop → `sendPLI()` triggers an IDR *right when the link is congested* — creating a positive feedback loop if preview decode stutters!
4. **Opus + Video transport-wide congestion interaction (MEDIUM):**
   - When talking fast, Opus ramps up from DTX/silence (~few kbps) to active speech (`~40–96 kbps`, 10–20 ms packets = 50–100 pps), sharing the same Wi-Fi airtime & TWCC sequence space with video. Check whether disabling DTX / comparing `mic=off` vs `mic=phone` vs `mic=laptop` changes the RTT spikes during fast speech!
5. **`samplebuilder` / preview backpressure / receiver `SO_RCVBUF` (LOW-MEDIUM):**
   - A `4 MiB` UDP recv buffer is great against burst drops, *unless* the Go reader goroutine stalls briefly and accumulates stale packets. Log per-second Go `ReadRTP` processing time + `samplebuilder` latency.
6. **Hardware/OS interference on phone (LOW-MEDIUM):**
   - Samsung Galaxy M56 running Camera2 + GLES2 + `c2.exynos.hevc.encoder` + WebRTC DTLS-SRTP + Mobile Hotspot (`upstream=CELLULAR`, `client size=2` seen in earlier `SemWifiApEbpf` logs!) simultaneously. Thermal throttling (`SDHMS`) or cellular/Hotspot IRQ contention can pause TX bursts for 200–500 ms. Note that another client was connected to the Hotspot earlier (`client size 2`)!

---

## 5. Actionable Next-Session Investigation Plan (in Order)

1. **Measure baseline first (5 min):**
   - Run `iw dev wlo1 get power_save` on laptop (test disabling temporarily if `on`).
   - Run `ping -i 0.2 -c 50 <phone-gateway-ip>` while **idle**, during **WebRTC 1080p silence**, during **WebRTC 1080p fast speech**, and during **WebRTC 1080p video-only (`mic=laptop`)**.
   - Check how many Hotspot clients are connected (phone Settings → Mobile Hotspot) and the exact link band/rate (`iw dev wlo1 link`).
2. **Instrument per-200 ms CSV trace (5 min):**
   - Log timestamp, `candidate-pair RTT`, `remote-inbound RTT`, `totalPacketSendDelay / packetsSent` (`queueMs`), `bytesSent` delta (`kbps`), `framesEncoded`, `keyFramesEncoded`, `qualityLimitationReason`, `fractionLost`, `audio kbps`, and Go receiver `packets_lost` / `nacks` / `plis` / `max frame size`.
   - Look at whether the `500–1000 ms` spike aligns with: (a) a huge IDR frame / PLI, (b) `queueMs` rising *before* RTT, (c) `audio` ramp-up during fast speech, or (d) an external `ping` spike (Wi-Fi/phone power-save/other Hotspot client).
3. **Targeted experiments (one change at a time):**
   - **Test A:** Lower `LiveBitrate` `floor` to let GCC own backoff (`low = 1 Mbps`, `goal = 2–3 Mbps` floor max, never `12 Mbps` floor; only keep `ceiling = 8/12/16/24 Mbps`) so GCC can drop instantaneously on congestion instead of fighting a `12 Mbps` floor for 3 seconds.
   - **Test B:** Verify `mic=laptop` vs `mic=phone` while speaking fast to isolate Opus/audio-packet contention.
   - **Test C:** Check `previewPipe` PLI trigger — do **not** send PLI to the phone when the *laptop preview* drops a frame under healthy RTP sequence (only send PLI on actual unrecovered RTP loss).
   - **Test D:** Test `setBitrate()` interval / hysteresis and log whether `peerConnection.setBitrate()` causes Exynos encoder bitrate overshoot.
   - **Test E:** Test **`tcp` vs `webrtc`** side-by-side during fast speech with measured **camera-to-screen glass-to-glass latency** (filming a millisecond timer on laptop or phone screen).
4. **Consider permanent fallback / architecture options if Hotspot SoftAP stays bursty:**
   - Optional **Pro-Camera Local Recording Mode** (lossless 1080p/4K MP4 on phone + lightweight `540p`/`720p` low-latency preview + auto-transfer over mTLS when stopped).
   - **USB Companion TCP** (already enabled in the latest change — zero Wi-Fi RTT spikes, exact same colors & Studio Looks).

---

## 6. Success Criteria When Fixed

- Rear 1080p30 HEVC over 5 GHz Hotspot:
  - Steady RTT **`< 50 ms` idle / `< 120 ms` peak** (no `500–1000 ms` spikes during fast speech or normal head/hand motion).
  - Clean A/V lip-sync verified with a real clap recording & fast speech test.
  - Zero prolonged fps collapse (brief graceful softening allowed under wall/distance attenuation, immediate recovery without stalls).
  - Measured glass-to-glass preview latency recorded in `CHANGELOG.md`.

---

## 7. Live Verification Results (2026-12-27 Evening)

### Wi-Fi & ICMP Baseline (Ruled Out Idle Wi-Fi Power-Save)
- `wlo1` (`SSID: Galaxy`): 5 GHz Ch 149 (80 MHz, Wi-Fi 6 HE-MCS 11, 2×2), `1134.2 MBit/s` RX/TX, `-35` to `-48 dBm`, `Power save: off`.
- Concurrent ICMP `ping <phone-gateway-ip>`: **`1.3–5.7 ms` avg `2.1–2.7 ms`, `0%` packet loss** *even while WebRTC reported `800–2648 ms` RTT*.
- Phone `/proc/sys/net/core/wmem_default` is already `2,805,760` bytes; `SndbufErrors` stayed flat (`372 → 372`) during streaming.

### Before Fixes (Live Capture on Active WebRTC + `--vcam` Session)
- `packets_lost`: `8,813`, `dropped`: `656`, `nacks`: `183`, `plis`: `62`.
- `LiveBitrate` forced `floor` up to `11.06 Mbps` even when `sent` was `2.4–9.3 Mbps` → queue spiked to `93 ms`, loss hit `2.73%`.
- Back-to-back IDR sync frames (`157 KB`, `220 KB`, `254 KB`) fired every `434 ms` (hitting the old `400 ms` `canSendPLI()` throttle) because local preview overflows called `sendPLI()`.
- Phone `logd` hit **`93.7%` CPU** due to `CCodecBuffers` (`output format changed` on every frame from `libwebrtc` `HardwareVideoEncoder`).
- WebRTC `rtt_ms` spiked `621 → 927 → 2648 ms`; `fps` swung `27 → 39 → 40 → 29 → 30`.

### Fixes Applied
1. **`LiveBitrate.kt`:** Capped `floor` low (`1.0 → 2.0 Mbps` at 1080p, `0.5 → 1.0 Mbps` at 720p) instead of `12 Mbps`; faster backoff on queue/loss/2 high-RTT samples.
2. **`WebRtcStreamer.kt`:** Lowered initial `start` bitrate hint (`5 Mbps → 3 Mbps`), logged `mediaRtt` and `candRtt` separately, preferred `remote-inbound-rtp` RTT.
3. **`CompanionService.kt`:** Sent WebRTC `stats` JSON inside `pollStats` callback instead of sending 1-second-stale `rtt_ms`.
4. **`desktop/native/webrtc/preview.go` & `main.go`:** Stopped local preview/`vcam` overflows from sending RTCP PLI, raised local queues `3 → 8`, raised `canSendPLI()` throttle `400 ms → 1000 ms`, lowered preview `maxDelay` `120 ms → 80 ms`, lowered SDP `startKbps` `5000 → 3000`, removed dead TCP `request_keyframe` forwarding in WebRTC mode.
5. **`MainActivity.kt`:** Added change-checked setters (`setTextIfChanged`, etc.) to reduce redundant UI mutations every 500 ms.

### Controlled Live A/B Benchmark (14 s, 1080p30 Rear HEVC, 24 Mbps, Phone Mic, Same 5 GHz Hotspot)

| Metric | **Fixed WebRTC** | **Companion TCP** |
|---|---|---|
| FPS | `7 → 34 → 29 → 28 → 29 → 24 → 35 → 17 → 47 → 21 → 25` | **`29 → 30 → 30 → 30 → 30 → 30 → 30 → 30 → 30 → 30`** |
| Bitrate | `0.4–1.6 Mbps` (GCC collapse) | **Full `24 Mbps` ceiling** (`23.83 Mbps` verified) |
| RTT (WebRTC) | `91 → 128 → 277 → 324 → 800 → 596 → 480 → 882 ms` | N/A (`ping` avg `2.72 ms`) |
| Sender queue | `17 → 74 → 9 → 95 → 151 → 58 ms` | `0` dropped frames |
| `packets_lost` / `plis` | `0` / `0` | `0` / `0` |
| `CCodecBuffers` logcat spam (14 s) | **`3,293` lines** (~235 lines/s) | **`0` lines** |
| Phone app CPU | `93.1%` (`434%` idle) | **`82.7%`** (`459%` idle) |
| Concurrent ICMP `ping` | `1.37 / 2.18 / 3.92 ms` (`0%` loss) | `1.42 / 2.72 / 7.81 ms` (`0%` loss) |

### Key Conclusion
- PhoneCam WebRTC uses **zero internet/mobile data** (`ICEServers: nil`, direct local `UDP4`), though running Mobile Hotspot + Google Meet + PhoneCam shares the phone's CPU and Wi-Fi airtime.
- Even after removing `LiveBitrate` floor forcing and PLI storms, Samsung's `c2.exynos.hevc.encoder` + `stream-webrtc-android:1.3.10` `HardwareVideoEncoder` spams `3,293` `CCodecBuffers` format-change events in 14 s (without `KEY_LOW_LATENCY=1` / `KEY_PRIORITY=0`), stalls the sender queue to `151 ms` at `< 1 Mbps`, and causes libwebrtc GCC to collapse to `0.4–1.6 Mbps` with `300–880 ms` RTT spikes.
- Meanwhile, **Companion mTLS TCP** runs the *exact same* `c2.exynos.hevc.encoder` with `lowLatency=true`, **`0` `CCodecBuffers` spam**, **locked `30.0 fps`**, **`0` drops**, and **full `24 Mbps` HEVC**.
- Also note: with `--vcam` enabled in WebRTC mode, `desktop/native/webrtc/preview.go` spawns **two** separate 1080p HEVC `ffmpeg` decoders (preview ~50% CPU + v4l2 ~26% CPU of one core) to keep `/dev/video2` isolated.
