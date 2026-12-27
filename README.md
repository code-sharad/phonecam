# PhoneCam

Record your Android camera and one microphone to an MP4 on Linux. PhoneCam
uses USB, works offline and does not capture your screen or system sound.
No OBS configuration or virtual webcam driver is required.

## Record

1. Connect the unlocked phone by USB and approve USB debugging for your
   own laptop. Click **Check connection** if prompted.
2. Select **Rear** or **Front** and a clockwise angle. **Preview** opens
   a silent camera window. Changing the lens or angle restarts preview.
   The same rotation is applied to the video file.
3. Select **Phone** or **Laptop**. **Test mic** captures a few seconds,
   plays the sample once, and deletes it. A peak close to 0 dBFS can mean
   clipping. For a fair comparison, speak the same sentence at the same
   distance each time. Check your speaker volume first.
4. Choose **Record**. Wait for the live image before speaking. There is no
   live audio monitoring. The timer includes camera startup. Recording
   locks the camera, angle and mic until you stop.
5. **Stop & save** finishes the MP4 in `~/Videos/PhoneCam`. Closing the
   camera window or quitting PhoneCam also ends the take. Wait for saving
   to finish before unplugging the phone. **Open folder** shows your takes.

| Key in PhoneCam | Action |
| --- | --- |
| Space | Record or stop and save |
| P | Open or close preview |
| R | Rotate clockwise by 90° |
| F | Switch front/rear |
| T | Test microphone or stop test |
| Escape | Stop current action or quit if idle |
| Q | Finish and quit |

The requested format is 1080p at 30 fps with H.264 video and AAC audio.
At 90° or 270° the file is portrait. With separate microphone clocks the
recorder trims extra audio captured while the camera starts, using the end
of the take as the sync point. Before an important session, record a clap
and check playback. Longer takes can drift.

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
scrcpy 5.2 and ADB. It relies on a compatible x86-64 Linux desktop with
Vulkan, Python 3, FFmpeg with `ffprobe`, `ffplay` and Pulse input,
`pactl`, and `xdg-open`. The laptop mic uses the built-in ALSA input
exposed through PipeWire's PulseAudio service. Android 12+ and support for
the requested camera mode are required. Use one USB phone at a time.
No authorization keys are bundled. Disable USB debugging when finished.

## Development

`prototype/` contains the Blood UI and process controller. `capture.py`
is the Python standard-library media worker. It manages camera and audio
processes, tests the mic, verifies tracks and publishes the MP4. Closing its
stdin tells it to stop and finalize. The worker normalizes mismatched M56
camera and audio timestamps without re-encoding video.

`./build` runs the synthetic media and Blood tests and builds with Blood
0.0.24, Clang 23, wgpu-native 29.0.1.1, and Wayland, XCB, xkbcommon,
FreeType, HarfBuzz and Fontconfig headers. The local setup uses a private
Bubblewrap namespace for toolchain files. The synthetic tests need
FFmpeg with libx264. `./bundle` creates the personal archive from the
compiled executable and the local scrcpy and wgpu-native installations.
