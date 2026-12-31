# PhoneCam v2 developer preview

PhoneCam v2 connects to the Android Companion over Wi-Fi using paired mTLS TCP.
It supports live preview and MP4 recording. Linux can publish the phone's
camera and microphone through V4L2 and PipeWire. The Windows 11 preview
provides in-app video and recording while system-wide camera and microphone
support is under development.

## Install and run

Extract the Linux tarball or Windows ZIP. Install FFmpeg and FFprobe separately
and make both commands available on PATH. The archives do not redistribute
FFmpeg. Linux uses Wayland for the UI. System-wide devices on Linux also use a
configured `v4l2loopback` device named `PhoneCam`, PipeWire's `pw-cat`, and
optionally GStreamer's PipeWire plugin for apps that enumerate PipeWire video.

Open a terminal in the extracted directory. On Linux run:

```sh
./phonecam-v2 doctor
./phonecam-v2 pair-code --code 123456 --addr 192.168.1.10:42100
./phonecam-v2 probe
./phonecam-ui
```

On Windows 11 PowerShell, use `.\phonecam-v2.exe` and `.\phonecam-ui.exe`.
Replace the example code and address with the values displayed by the phone.
Both devices must be on the same reachable network. The Android Companion
accepts the connection on TCP port 42100. Windows initiates an outbound
connection, so opening an inbound Windows port is unnecessary for this mode.
If a phone is reset or its identity changes, close active desktop streams, run
`phonecam-v2 paired` to find the old device ID, then run
`phonecam-v2 forget DEVICE_ID`. Enroll the new identity with the Companion's
pairing code. Remove the desktop from the phone's paired devices before
retiring a desktop identity.

Close any older PhoneCam instance before launching v2 to avoid competing for
the Linux virtual devices. Use the regular standalone Linux bundle for the
existing desktop app and USB workflows.

## Build from source

Install stable Rust, a native C compiler (Visual Studio Build Tools with the
Windows SDK on Windows), and FFmpeg/FFprobe for media tests. Run from this
directory:

```sh
cargo test --workspace --locked
cargo clippy --workspace --locked --all-targets -- -D warnings
cargo run --locked --bin phonecam-ui
```

From the repository root, run
`python3 v2/package.py x86_64-unknown-linux-gnu` on Linux or
`python v2/package.py x86_64-pc-windows-msvc` on Windows. The Linux release
archive is built on Ubuntu 24.04 for x86-64. The archives include a CycloneDX
inventory of Rust build and runtime dependencies and available license notices.
Verify downloads against `SHA256SUMS.txt` on the release page.
GitHub CLI users can also run
`gh attestation verify ARCHIVE -R code-sharad/phonecam`.

See [remaining work](REMAINING_WORK.md) for installers, system integration and
device verification.
