# PhoneCam

Record your Android camera and one microphone to an MP4 on Linux. PhoneCam
uses USB, works offline and does not capture your screen or system sound.
No OBS configuration or virtual webcam driver is required; virtual-webcam
output is not part of this release.

## Preview

PhoneCam adapts to the window: the camera and settings stack in a narrow
window, sit side by side on wider windows, and the workspace centers itself
with a larger preview when the window is expanded to full screen.

1. Connect the unlocked phone by USB and approve USB debugging for your
   own laptop. Click **Check connection** if prompted.
2. Choose where the camera preview appears: **In app** embeds a
   camera-resolution preview frame in PhoneCam (up to 1920×1080), while
   **Separate** opens a scrcpy preview window titled **PhoneCam Preview**.
   The embedded image is for framing only; recordings always use the
   requested camera resolution.
3. Select **Rear** or **Front**, a clockwise angle and the preview microphone
   mode. Changing these settings while previewing restarts the preview.
   The same angle is applied to the video file.
4. **Preview mic** has three modes:
   - **Off** captures no microphone audio while previewing.
   - **Meter** listens to the selected microphone and shows a live peak meter.
   - **Listen** also plays the microphone through your speakers or headphones.
     Use headphones to avoid feedback. The separate preview window plays
     audio through its own SDL output; embedded preview uses SDL audio too.
   - Recording always shows the live meter and never plays audio through the
     speakers, even if preview was listening.

## Record

1. Select **Phone** or **Laptop** as the microphone. **Test mic** captures a
   few seconds, plays the sample once and deletes it. A peak close to 0 dBFS
   can mean clipping. For a fair comparison, speak the same sentence at the
   same distance each time. Check your speaker volume first.
2. Quality controls are marked beta: choose **720p** or **1080p** resolution
   and **4**, **8** or **16** Mbps video bitrate. At 90° or 270° the output is
   portrait (for example 1080×1920 for 1080p).
3. Choose **Record**. Wait for the live image before speaking. The timer
   includes camera startup. Recording locks camera, angle, resolution,
   bitrate, microphone and preview settings until you stop.
4. **Stop & save** finishes the MP4 in `~/Videos/PhoneCam`. Closing the
   camera window or quitting PhoneCam also ends the take. Wait for saving
   to finish before unplugging the phone. **Open folder** shows your takes.
   In **Separate** preview the recording window is titled
   **PhoneCam Recording**.

| Key in PhoneCam | Action |
| --- | --- |
| Space | Record or stop and save |
| P | Open or close preview |
| R | Rotate clockwise by 90° |
| F | Switch front/rear |
| T | Test microphone or stop test |
| M | Cycle preview mic: Off, Meter, Listen |
| V | Switch preview: In app, Separate |
| Escape | Stop current action or quit if idle |
| Q | Finish and quit |

The requested format is H.264 video at 30 fps with AAC audio. At 90° or 270°
the file is portrait. With separate microphone clocks the recorder trims
extra audio captured while the camera starts, using the end of the take as
the sync point. Phone audio is re-encoded as AAC when publishing the MP4.
Before an important session, record a clap and check playback. Longer takes
can drift.

Settings are remembered in
`${XDG_STATE_HOME:-~/.local/state}/phonecam/preferences` in this order:
camera rotation microphone quality bitrate view monitor. For example:
`back 90 phone 1080 8 embedded meter`. **Listen** is never saved as an
automatic preview mode; a later preview starts with the saved **Off** or
**Meter** setting. Unknown or incomplete files fall back to defaults.

Leave several GB free for recording and conversion. If the final MP4 fails
validation, look for `Recovery-*` in the recordings folder. These folders
can contain private audio and video. Keep them until you have recovered
the take, then remove them yourself. A mic test uses temporary files only.

## Use on a fresh Omarchy installation

Extract `PhoneCam-standalone-x86_64.tar.gz` into a permanent location.
Keep the folder together. Run `./add-launcher` inside it once, then open
**PhoneCam** from your application launcher. `./run` starts it in a terminal.
`./run --status` checks authorization without starting a camera. The
launcher replaces the old prototype entry for your account.

The personal archive includes the native Blood executable, wgpu-native,
the scrcpy 5.2 server and Android tools, and PhoneCam's patched preview
client (`native/phonecam-client`). It relies on a compatible x86-64 Linux
desktop with Vulkan, Python 3, FFmpeg with `ffprobe`, `ffplay` and shared
runtime libraries (`libavformat`, `libavcodec`, `libavutil`, `libswscale`,
`libswresample`), SDL3, PulseAudio tools `pactl`, `parec` and `pacat`, and
`xdg-open`. The laptop mic uses the built-in ALSA input exposed through
PipeWire's PulseAudio service. Android 12+ and support for the requested
camera mode are required. Use one USB phone at a time. No authorization
keys are bundled. Disable USB debugging when finished.

## Development

`prototype/` contains the Blood UI and process controller. `capture.py`
is the Python standard-library media worker. It manages camera and audio
processes, tests the mic, verifies tracks and publishes the MP4. Closing its
stdin tells it to stop and finalize. The worker normalizes mismatched M56
camera and audio timestamps without re-encoding video. In embedded mode a
custom scrcpy 5.2 client publishes an RGBA preview frame at the selected
camera resolution and rotation (up to 1920×1080) plus the audio peak into a
private `phonecam-*` directory in `/dev/shm`; the directory is removed when
the worker exits. Recordings stay at the requested camera resolution.

The preview client is built by `native/build-client` from the archived
scrcpy v5.2 source with the frame-sink patch in `native/monitor.h`. It needs
Meson, Ninja, a C compiler, pkg-config, SDL3 and FFmpeg development libraries.
`native/NOTICE` records the upstream version and changes; `native/LICENSE`
is the Apache 2.0 license. The compiled `native/phonecam-client` and
`native/scrcpy.png` are local build products.

`./build` runs the synthetic media and Blood tests and builds with Blood
0.0.24, Clang 23, wgpu-native 29.0.1.1, and Wayland, XCB, xkbcommon,
FreeType, HarfBuzz and Fontconfig headers. The local setup uses a private
Bubblewrap namespace for toolchain files. The synthetic tests need FFmpeg
with libx264. `./bundle` creates the personal archive from the compiled
executables, preview client, licenses and the local scrcpy and wgpu-native
installations. The studio preview, metering and preference paths are
verified with synthetic camera/audio streams; a real-phone smoke check is
still recommended after hardware or Android changes.
