# PhoneCam — Blood feasibility prototype

This Linux x86-64 prototype opens a **separate**, silent scrcpy camera
preview. It does not record, install a webcam driver or change OBS.

## Run

From the extracted `PhoneCam` directory, launch `./run`. Use `./run --status`
to check USB authorization without opening the camera (exit 0 when ready).
Run `./add-launcher` once to add **PhoneCam (Prototype)** to your app menu.
Repeat after moving the directory. Remove `phonecam-prototype.desktop`
from `~/.local/share/applications` to remove the default shortcut.
Use a local Wayland session with Vulkan support and a single USB-connected
Android 12+ phone. The prototype requests 1920 × 1080 at 30 fps.
`./run --test-rear` and `./run --test-front` each open a silent seven-second
camera preview and print frame statistics. Neither command saves video.

1. Unlock the phone. Enable USB debugging and authorize only your own laptop.
2. Click **Check connection**. Click the camera name to switch between the
   main rear and front cameras before starting.
3. Click **Start preview**. Stop from PhoneCam or close the preview window.
   Camera errors appear in the starting terminal.

| Key | Action |
| --- | --- |
| Space | Check connection, start or stop |
| F | Switch cameras while stopped |
| Q or Escape | Quit and stop any managed preview |

If the phone is unauthorized, reconnect the cable while unlocked. Check for
the **Allow USB debugging?** prompt. Permission to access files is separate.
If needed, turn USB debugging off and back on. Samsung Auto Blocker can
restrict USB commands. Do not use untrusted computers for debugging.
Disable debugging again when finished.

## Scope and build

`./build` in the source checkout runs `blood check`, `blood test` and
`blood build`. It targets Blood 0.0.24, Clang 23, wgpu-native 29.0.1.1,
and the Wayland, XCB, xkbcommon, FreeType, HarfBuzz and Fontconfig
development files. The local build stages user-installed toolchain files
under `/usr/local` inside a temporary Bubblewrap namespace. On a system
with Clang and wgpu-native installed in the standard system locations
those local tools are unnecessary.

`./bundle` creates a personal test archive from this laptop's build and
local copies of wgpu-native and scrcpy 5.2 (including ADB). The archive
requires a compatible Linux desktop and graphics drivers, but no Blood
compiler. Keep the extracted directory together. It contains no ADB keys,
OBS profiles or saved credentials. A fresh OS needs its own authorization.
This is a local test build, not a redistribution package.
