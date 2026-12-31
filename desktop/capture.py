"""PhoneCam media worker. Only the camera, never a display, is a video source.

The UI owns the stdin pipe. Closing it stops capture and lets both writers
flush before the final MP4 appears. Stdout carries single-line UI updates.
"""
import json
import math
import os
from pathlib import Path
import re
import select
import shutil
import signal
import subprocess as sp
import sys
import tempfile
import time

ROOT = Path(__file__).resolve().parent
CLIENT = ROOT / "native" / "phonecam-client"
SHAPES = {"720": (1280, 720), "1080": (1920, 1080)}
VCAM_SETUP_HINT = (
    'Virtual camera not loaded. Run: '
    'sudo modprobe v4l2loopback video_nr=2 card_label="PhoneCam" exclusive_caps=1'
)
_HOST_LABEL = r"[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
_ENDPOINT_RE = re.compile(rf"({_HOST_LABEL}(?:\.{_HOST_LABEL})*):([0-9]{{1,5}})")


class CaptureError(Exception):
    pass


def valid_endpoint(endpoint):
    if not isinstance(endpoint, str) or not endpoint or len(endpoint) > 300:
        return False
    match = _ENDPOINT_RE.fullmatch(endpoint)
    if not match:
        return False
    host, port = match.groups()
    if len(host) > 253:
        return False
    if len(port) > 1 and port.startswith("0"):
        return False
    if not 1 <= int(port) <= 65535:
        return False
    if host and all(ch.isdigit() or ch == "." for ch in host):
        parts = host.split(".")
        if len(parts) != 4 or any((len(p) > 1 and p.startswith("0")) or int(p) > 255
                                  for p in parts):
            return False
    return True


def conn_hint(transport):
    if transport == "wifi":
        return "Wi-Fi"
    if transport == "companion":
        return "the phone"
    return "USB"


def report(message):
    try:
        print(message, flush=True)
    except BrokenPipeError:
        # The recorder still needs to finish the file after the UI exits.
        os.dup2(os.open(os.devnull, os.O_WRONLY), 1)


def checked(args, timeout=15):
    return sp.run(args, check=True, stdin=sp.DEVNULL, capture_output=True,
                  text=True, timeout=timeout).stdout


def require_tools(mode, mic, monitor="off", local=False, transport="usb"):
    tools = []
    if mode != "test" or mic == "phone":
        if transport == "companion":
            tools.append("openssl")
        else:
            tools += ["scrcpy", "adb"]
    if mode in ("test", "record") or (transport == "companion" and mode != "preview"):
        tools.append("ffmpeg")
        tools.append("ffplay" if mode == "test" else "ffprobe")
    elif transport == "companion" and mode == "preview":
        tools.append("ffmpeg")
    if mic == "laptop" and mode != "preview" or (monitor != "off" and local):
        tools += ["pactl", "parec", "pacat"]
    elif transport == "companion" and mode == "preview" and monitor == "listen" and mic == "phone":
        tools.append("pacat")
    for tool in dict.fromkeys(tools):
        if not shutil.which(tool):
            raise CaptureError(f"Install {tool} before capture.")


def laptop_source():
    sources = json.loads(checked(["pactl", "-f", "json", "list", "sources"], 4))
    for source in sources:
        name = source["name"]
        if (source.get("monitor_source") or name.endswith(".monitor")
                or not name.startswith(("alsa_input.pci-", "alsa_input.platform-"))):
            continue
        info = (source.get("description", "") + " " + str(source.get("active_port"))).lower()
        if "headset" in info or "line-in" in info:
            continue
        if source.get("mute"):
            raise CaptureError("Unmute the laptop mic in Sound settings.")
        return name
    raise CaptureError("No built-in microphone found. Try Phone.")


def laptop_command(path, testing):
    return ["ffmpeg", "-nostdin", "-loglevel", "error", "-f", "pulse",
            "-name", "PhoneCam", "-fragment_size", "1920", "-channels", "1",
            "-i", laptop_source(), *(["-t", "4"] if testing else []),
            "-ac", "1", "-ar", "48000", "-c:a", "pcm_s16le", "-flush_packets", "1", str(path)]


def valid_v4l2_device(path):
    return isinstance(path, str) and bool(re.fullmatch(r"/dev/video[0-9]+", path))


def find_v4l2_device(sys_root="/sys/devices/virtual/video4linux", dev_root="/dev"):
    """Return a virtual v4l2loopback device path, preferring one named PhoneCam."""
    root = Path(sys_root)
    if not root.is_dir():
        return None
    preferred = []
    others = []
    for entry in sorted(root.iterdir()):
        if not entry.is_dir() or not re.fullmatch(r"video[0-9]+", entry.name):
            continue
        dev_path = Path(dev_root) / entry.name
        if not dev_path.exists():
            continue
        name = ""
        try:
            name = (entry / "name").read_text(encoding="utf-8", errors="replace").strip()
        except OSError:
            pass
        if "phonecam" in name.lower():
            preferred.append(str(dev_path))
        else:
            others.append(str(dev_path))
    if preferred:
        return preferred[0]
    return others[0] if others else None


def resolve_v4l2_device(requested):
    if not requested:
        return ""
    if requested == "auto":
        found = find_v4l2_device()
        if not found:
            raise CaptureError(VCAM_SETUP_HINT)
        return found
    if not valid_v4l2_device(requested):
        raise CaptureError("Invalid virtual camera device.")
    if not Path(requested).exists():
        raise CaptureError(VCAM_SETUP_HINT)
    return requested


def valid_vdev_dir(path):
    return isinstance(path, str) and bool(re.fullmatch(r"/dev/shm/phonecam-vdev-[A-Za-z0-9_-]+", path))


def phone_command(lens, rotation, mic, mode, path, quality="1080", bitrate="8",
                  view="embedded", monitor="off", transport="usb", endpoint="",
                  v4l2_device="", vdev_dir=""):
    if transport == "wifi":
        if not valid_endpoint(endpoint):
            raise CaptureError("Invalid Wi-Fi address.")
        selector = ["--serial", endpoint]
    elif transport == "usb":
        selector = ["--select-usb"]
    else:
        raise CaptureError("Invalid connection options.")
    cmd = ["scrcpy", *selector, "--no-control"]
    if os.getenv("PHONECAM_SESSION"):
        cmd[0] = str(CLIENT)
        if view == "embedded":
            cmd.append("--no-window")
    if mode == "test":
        cmd += ["--no-video", "--time-limit=4"]
        if "--no-window" not in cmd:
            cmd.append("--no-window")
    else:
        width, height = SHAPES[quality]
        cmd += ["--video-source=camera", f"--camera-facing={lens}",
                f"--camera-size={width}x{height}", "--camera-fps=30", f"--video-bit-rate={bitrate}M",
                f"--capture-orientation={rotation}", "--video-codec=h264",
                "--window-title=" + ("PhoneCam Recording" if mode == "record" else "PhoneCam Preview")]
    if mic == "phone" and (mode != "preview" or monitor != "off" or bool(vdev_dir)):
        cmd += ["--audio-source=mic", "--audio-codec=aac", "--require-audio"]
        if mode != "preview" or monitor != "listen":
            cmd.append("--no-audio-playback")
    else:
        cmd += ["--no-audio"]
    if mode in ("record", "test"):
        cmd += [f"--record={path}"]
    if mode != "test" and v4l2_device and not vdev_dir:
        if not valid_v4l2_device(v4l2_device):
            raise CaptureError("Invalid virtual camera device.")
        cmd += [f"--v4l2-sink={v4l2_device}"]
    return cmd


def probe(path):
    data = json.loads(checked(["ffprobe", "-v", "error", "-show_streams",
                               "-show_format", "-of", "json", str(path)]))
    return {s["codec_type"]: s for s in data["streams"]}, float(data["format"]["duration"])


def finish(folder, raw, wav, rotation, elapsed, quality="1080"):
    streams, duration = probe(raw)
    video = streams.get("video", {})
    expected = SHAPES[quality]
    if rotation in ("90", "270"):
        expected = expected[::-1]
    if (video.get("width"), video.get("height")) != expected or duration <= 0:
        raise CaptureError("Unexpected video format. Check the recovery folder.")
    base = ["ffmpeg", "-nostdin", "-loglevel", "error"]
    if not wav and duration > elapsed + 2:
        # Some Samsung encoders use boot time for camera frames and a
        # different clock for mic samples. Normalize each stream separately
        # before interleaving, preserving the actual intervals between frames.
        video_path = raw.parent / "video.mp4"
        wav = raw.parent / "phone.wav"
        reset = "setts=pts=PTS-STARTPTS:dts=DTS-STARTDTS"
        # A combined demux can discard early AAC packets while finding
        # the first video frame. Decode only the mic into a PCM sample clock.
        checked(base + ["-vn", "-i", str(raw), "-map", "0:a:0",
                        "-af", "asetpts=N/SR/TB", "-c:a", "pcm_s16le", str(wav)], 600)
        checked(base + ["-an", "-i", str(raw), "-map", "0:v:0", "-c:v", "copy",
                        "-bsf:v", reset, str(video_path)], 600)
        _, duration = probe(video_path)
        raw = video_path
    args = base + ["-i", str(raw)]
    if wav:
        # Both captures stop together. Trim the extra mic samples collected
        # during camera startup, before the first video frame.
        _, audio_length = probe(wav)
        if audio_length < duration - 0.5:
            raise CaptureError("Audio ended early. Source files retained.")
        args += ["-ss", f"{max(0, audio_length - duration):.6f}", "-i", str(wav),
                 "-map", "0:v:0", "-map", "1:a:0", "-c:a", "aac", "-b:a", "160k"]
    else:
        if "audio" not in streams:
            raise CaptureError("No phone audio. Check microphone access.")
        # Re-encode the phone track: AAC stream-copy from Matroska can
        # yield an empty audio track in MP4.
        args += ["-map", "0:v:0", "-map", "0:a:0", "-c:a", "aac", "-b:a", "160k"]
    pending = raw.parent / "output.mp4"
    checked(args + ["-c:v", "copy", "-movflags", "+faststart", str(pending)], 600)
    tracks, length = probe(pending)
    if not {"audio", "video"} <= tracks.keys() or not duration - 0.5 <= length <= elapsed + 2:
        raise CaptureError("Incomplete MP4. Source files retained.")
    if any(abs(float(tracks[k]["start_time"])) > 0.55 for k in ("audio", "video")):
        raise CaptureError("Track start mismatch. Source files retained.")
    if abs(float(tracks["audio"]["duration"]) - float(tracks["video"]["duration"])) > 0.55:
        raise CaptureError("Audio timing mismatch. Source files retained.")
    # Atomic publication on the same filesystem, without replacing an old take.
    final = folder / (raw.parent.name.replace("Recovery-", "PhoneCam-", 1) + ".mp4")
    os.link(pending, final)
    return final


def stop_all(children):
    for proc in children:
        if proc.poll() is None:
            proc.send_signal(signal.SIGINT)
    for proc in children:
        try:
            proc.wait(timeout=6)
        except sp.TimeoutExpired:
            proc.kill()
            proc.wait()


def level(peak):
    return max(-60, min(0, round(20 * math.log10(max(1, peak) / 32768))))


def mic_level(wav):
    """Return the peak in dBFS, clamped to the meter's visible range."""
    try:
        if wav:
            # PCM16 mono, last 80 ms. Avoid opening the source a second time.
            with wav.open("rb") as f:
                f.seek(-7680, os.SEEK_END)
                peak = max(map(abs, memoryview(f.read(7680)).cast("h")))
        else:
            peak = int((Path(os.environ["PHONECAM_SESSION"]) / "peak").read_text())
        return level(peak)
    except (OSError, ValueError, KeyError, TypeError):
        return -60


def listen(args, started, limit, wav=None, monitor="off", local=False, embedded=False,
           transport="usb"):
    """Wait for all processes or UI stop, reporting startup and elapsed time."""
    procs = []
    poll = select.poll()
    poll.register(0, select.POLLIN | select.POLLHUP | select.POLLERR)
    began = time.monotonic()
    last = -1
    stopped = False
    metering = started in ("testing", "record") or monitor != "off"
    session = os.getenv("PHONECAM_SESSION")
    last_frame = 0
    last_update = began
    source = player = None
    peak = 0
    last_level = 0
    try:
        if monitor != "off" and local:
            fmt = ["--raw", "--rate=48000", "--channels=1", "--format=s16le",
                   "--latency-msec=40", "--client-name=PhoneCam"]
            source = sp.Popen(["parec", "-d", laptop_source(), *fmt], stdin=sp.DEVNULL,
                              stdout=sp.PIPE)
            procs.append(source)
            poll.register(source.stdout, select.POLLIN)
            if monitor == "listen":
                player = sp.Popen(["pacat", *fmt], stdin=sp.PIPE, bufsize=0)
                procs.append(player)
        for cmd in args:
            procs.append(sp.Popen(cmd, stdin=sp.DEVNULL, stdout=sp.DEVNULL))
        while all(p.poll() is None for p in procs):
            elapsed = int(time.monotonic() - began)
            if limit and elapsed >= limit:
                raise CaptureError("Microphone test timed out.")
            if elapsed != last:
                report(f"{started} {elapsed}")
                last = elapsed
            if metering and time.monotonic() - last_level >= 0.065:
                db = level(peak) if source else mic_level(wav)
                report(f"level {60 + db}")
                last_level = time.monotonic()
                peak = 0
            if session and embedded and started in ("preview", "record"):
                try:
                    stamp = (Path(session) / "frame").stat().st_mtime_ns
                except FileNotFoundError:
                    stamp = 0
                if stamp != last_frame:
                    last_update = time.monotonic()
                    last_frame = stamp
                if time.monotonic() - last_update > 12:
                    raise CaptureError(
                        f"Camera stopped sending frames. Reconnect {conn_hint(transport)}.")
            for fd, flags in poll.poll(65 if metering else 100):
                if fd == 0:
                    stopped = True
                    break
                data = os.read(fd, 8192)
                if data:
                    peak = max(peak, max(map(abs, memoryview(data).cast("h"))))
                    if player:
                        try:
                            player.stdin.write(data)
                        except BrokenPipeError:
                            player.poll()  # exits or reports the playback failure
                elif source and fd == source.stdout.fileno():
                    raise CaptureError("Laptop mic stopped. Check its connection.")
            if stopped:
                break
        local_failed = any(p.poll() is not None for p in procs[:-1])
    finally:
        stop_all(procs)
        if source:
            source.stdout.close()
        if player:
            player.stdin.close()
    if local_failed:
        raise CaptureError("Laptop mic unavailable. Check Sound settings.")
    return stopped, procs[-1].returncode


def test_mic(mic, transport="usb", endpoint=""):
    with tempfile.TemporaryDirectory(prefix="phonecam-audio-") as tmp:
        clip = Path(tmp) / ("sample.mka" if mic == "phone" else "sample.wav")
        cmd = (laptop_command(clip, True) if mic == "laptop" else
               phone_command("back", "0", mic, "test", clip,
                             transport=transport, endpoint=endpoint))
        stopped, code = listen([cmd], "testing", 12, clip if mic == "laptop" else None,
                               transport=transport)
        if stopped:
            return
        if code or not clip.exists():
            raise CaptureError("Mic test failed. Check microphone access.")
        stats = sp.run(["ffmpeg", "-nostdin", "-i", str(clip), "-af", "volumedetect",
                        "-f", "null", "-"], capture_output=True, text=True, timeout=8, check=True)
        peak = re.search(r"max_volume:\s+([-\d.]+) dB", stats.stderr)
        if not peak or float(peak[1]) < -65:
            raise CaptureError("Almost silent. Check the mic and try again.")
        stopped, code = listen([["ffplay", "-nodisp", "-autoexit", "-loglevel", "error",
                                str(clip)]], "playing", 10)
        if not stopped:
            if code:
                raise CaptureError("Playback failed. Check sound output.")
            report(f"tested Peak: {peak[1]} dBFS")


def _try_open_usb_companion(mode, mic, view, monitor, remote_port=42100, timeout=1.5, device_id=None):
    """Open an adb-forwarded mTLS Companion TCP socket on the USB phone if ready.

    Returns (local_port, (ssock, record, hello)) or None so USB falls back cleanly
    to scrcpy when the Companion app is not installed, paired, or listening.
    """
    if os.environ.get("PHONECAM_USB_BACKEND", "auto").strip().lower() == "scrcpy":
        return None
    if mode == "test" and mic == "laptop":
        return None
    if not shutil.which("adb") or not shutil.which("openssl"):
        return None
    if (mode != "preview" or view == "embedded" or monitor != "off") and not shutil.which("ffmpeg"):
        return None
    if mode == "record" and not shutil.which("ffprobe"):
        return None
    if mode == "preview" and view == "separate" and not shutil.which("ffplay"):
        return None
    if mode == "preview" and monitor == "listen" and mic == "phone" and not shutil.which("pacat"):
        return None

    import companion
    try:
        store = companion.PairedStore()
        target = store.get(device_id) if device_id is not None else store.primary()
        if target is None:
            return None
    except companion.CompanionError:
        return None

    try:
        proc = sp.run(
            ["adb", "-d", "forward", "tcp:0", f"tcp:{int(remote_port)}"],
            check=True, stdin=sp.DEVNULL, capture_output=True, text=True, timeout=3,
        )
    except (OSError, sp.SubprocessError):
        return None

    raw_port = proc.stdout.strip().splitlines()[-1].strip() if proc.stdout.strip() else ""
    if not raw_port.isdigit():
        return None
    local_port = int(raw_port)
    if not companion.valid_port(local_port):
        return None

    try:
        preconnected = companion.connect_paired(
            None, store, "127.0.0.1", local_port,
            device_id=target["device_id"], timeout=timeout, persist_ip=False,
        )
    except companion.CompanionError:
        _remove_usb_forward(local_port)
        return None
    return local_port, preconnected


def _remove_usb_forward(local_port):
    try:
        sp.run(
            ["adb", "-d", "forward", "--remove", f"tcp:{int(local_port)}"],
            check=False, stdin=sp.DEVNULL, capture_output=True, text=True, timeout=3,
        )
    except (OSError, sp.SubprocessError):
        pass


def capture(mode, lens, rotation, mic, quality="1080", bitrate="8",
            view="embedded", monitor="off", transport="usb", endpoint="",
            v4l2_device="", vdev_dir=""):
    if mode == "test":
        test_mic(mic, transport, endpoint)
        return
    if mode == "preview":
        cmd = phone_command(lens, rotation, mic, mode, None, quality, bitrate, view, monitor,
                            transport, endpoint, v4l2_device=v4l2_device, vdev_dir=vdev_dir)
        stopped, code = listen([cmd], mode, 0, monitor=monitor, local=mic == "laptop",
                               embedded=view == "embedded", transport=transport)
        if not stopped and code:
            raise CaptureError(f"Preview failed. Check {conn_hint(transport)} and camera access.")
        return
    folder = Path.home() / "Videos" / "PhoneCam"
    folder.mkdir(parents=True, exist_ok=True)
    if shutil.disk_usage(folder).free < 128 * 1024**2:
        raise CaptureError("Low disk space. Free space before recording.")
    tmp = Path(tempfile.mkdtemp(prefix=time.strftime("Recovery-%Y%m%d-%H%M%S-"), dir=folder))
    raw = tmp / "camera.mkv"
    wav = tmp / "mic.wav" if mic == "laptop" else None
    try:
        commands = [laptop_command(wav, False)] if wav else []
        commands.append(phone_command(lens, rotation, mic, mode, raw, quality, bitrate, view,
                                      transport=transport, endpoint=endpoint,
                                      v4l2_device=v4l2_device, vdev_dir=vdev_dir))
        start = time.monotonic()
        stopped, code = listen(commands, "record", 0, wav, embedded=view == "embedded",
                               transport=transport)
        elapsed = time.monotonic() - start
        report("saving")
        if not raw.exists() or not raw.stat().st_size:
            raise CaptureError(f"No video. Check {conn_hint(transport)} and camera access.")
        final = finish(folder, raw, wav, rotation, elapsed, quality)
    except Exception as exc:
        if not raw.exists() or not raw.stat().st_size:
            # Never retain incidental laptop audio if the camera did not start.
            shutil.rmtree(tmp, ignore_errors=True)
        elif isinstance(exc, (ValueError, KeyError, sp.SubprocessError, OSError)):
            print(getattr(exc, "stderr", None) or exc, file=sys.stderr)
            raise CaptureError("Save failed. Check Recovery files in the folder.") from exc
        raise
    shutil.rmtree(tmp, ignore_errors=True)
    report(("saved " if stopped or code == 0 else "partial ") + final.name)


if __name__ == "__main__":
    os.umask(0o077)
    try:
        if sys.argv[1:] == ["folder"]:
            folder = Path.home() / "Videos" / "PhoneCam"
            folder.mkdir(parents=True, exist_ok=True)
            os.execlp("xdg-open", "xdg-open", str(folder))
        if sys.argv[1:] == ["vcam"]:
            found = find_v4l2_device()
            if found:
                print(found, flush=True)
                sys.exit(0)
            sys.exit(1)
        args = sys.argv[1:]
        vcam_req = ""
        vdev_dir = ""
        device_id = None
        auto_rotate = False
        cleaned_args = []
        i = 0
        while i < len(args):
            arg = args[i]
            if arg == "--vcam":
                vcam_req = "auto"
            elif arg.startswith("--vcam="):
                vcam_req = arg[len("--vcam="):]
            elif arg == "--vdev-dir":
                if i + 1 >= len(args):
                    raise CaptureError("Missing value for --vdev-dir.")
                vdev_dir = args[i + 1]
                i += 1
            elif arg.startswith("--vdev-dir="):
                vdev_dir = arg[len("--vdev-dir="):]
            elif arg == "--device-id":
                if i + 1 >= len(args):
                    raise CaptureError("Missing value for --device-id.")
                device_id = args[i + 1]
                i += 1
            elif arg.startswith("--device-id="):
                device_id = arg[len("--device-id="):]
            elif arg == "--auto-rotate":
                auto_rotate = True
            else:
                cleaned_args.append(arg)
            i += 1
        args = cleaned_args
        if vdev_dir and not valid_vdev_dir(vdev_dir):
            raise CaptureError("Invalid virtual device directory.")
        transport, endpoint = "usb", ""
        if len(args) == 8:
            mode, lens, rotation, mic, quality, bitrate, view, monitor = args
        elif len(args) == 10:
            mode, lens, rotation, mic, quality, bitrate, view, monitor, transport, endpoint = args
        else:
            raise CaptureError("Invalid recording options.")
        if (mode not in ("preview", "record", "test") or lens not in ("front", "back")
                or view not in ("embedded", "separate") or monitor not in ("off", "meter", "listen")
                or quality not in SHAPES or bitrate not in ("4", "8", "12", "16", "24")
                or rotation not in ("0", "90", "180", "270") or mic not in ("laptop", "phone")
                or transport not in ("usb", "wifi", "companion")
                or (transport == "usb" and endpoint != "")
                or (transport == "wifi" and not valid_endpoint(endpoint)
                    and not (mode == "test" and mic == "laptop"))):
            raise CaptureError("Invalid recording options.")
        if transport == "companion" and endpoint:
            import companion
            if not companion.valid_endpoint(endpoint) and not companion.valid_host(endpoint):
                raise CaptureError("Invalid phone address.")
        require_tools(mode, mic, monitor, mic == "laptop", transport)
        v4l2_device = resolve_v4l2_device(vcam_req) if (mode != "test" and not vdev_dir) else ""
        if v4l2_device and not shutil.which("ffmpeg"):
            raise CaptureError("Install ffmpeg before using virtual camera.")
        if vdev_dir:
            os.environ["PHONECAM_VDEV_DIR"] = vdev_dir
        else:
            os.environ.pop("PHONECAM_VDEV_DIR", None)
        with tempfile.TemporaryDirectory(prefix="phonecam-", dir="/dev/shm") as session:
            usb_comp = None
            if transport == "usb":
                usb_comp = _try_open_usb_companion(mode, mic, view, monitor, device_id=device_id)
            if usb_comp is not None:
                import companion
                local_port, preconnected = usb_comp
                os.environ["PHONECAM_SESSION"] = session
                report("source " + session)
                try:
                    res = companion.run_session(
                        mode, lens, rotation, mic, quality, bitrate, view, monitor,
                        session_dir=session,
                        device_id=device_id,
                        on_report=report,
                        watch_stdin=True,
                        transport_override="tcp",
                        preconnected=preconnected,
                        persist_ip=False,
                        v4l2_device=v4l2_device,
                        vdev_dir=vdev_dir,
                        auto_rotate=auto_rotate,
                    )
                    if mode == "preview" and not res.get("stopped", True):
                        reason = res.get("stop_reason") or "stream_error"
                        raise CaptureError(f"Preview ended unexpectedly ({reason}).")
                except companion.CompanionError as exc:
                    raise CaptureError(str(exc)) from exc
                finally:
                    try:
                        preconnected[0].close()
                    except OSError:
                        pass
                    _remove_usb_forward(local_port)
            elif transport == "companion" and not (mode == "test" and mic == "laptop"):
                import companion
                os.environ["PHONECAM_SESSION"] = session
                report("source " + session)
                try:
                    res = companion.run_session(
                        mode, lens, rotation, mic, quality, bitrate, view, monitor,
                        endpoint=endpoint, session_dir=session,
                        device_id=device_id,
                        on_report=report, watch_stdin=True,
                        v4l2_device=v4l2_device,
                        vdev_dir=vdev_dir,
                        auto_rotate=auto_rotate,
                    )
                    if mode == "preview" and not res.get("stopped", True):
                        reason = res.get("stop_reason") or "stream_error"
                        raise CaptureError(f"Preview ended unexpectedly ({reason}).")
                except companion.CompanionError as exc:
                    raise CaptureError(str(exc)) from exc
            else:
                server = ROOT / "tools" / "scrcpy-server"
                if not server.is_file():
                    server = Path.home() / ".local/opt/scrcpy-linux-x86_64-v5.2/scrcpy-server"
                if CLIENT.is_file() and server.is_file() and not (mode == "test" and mic == "laptop"):
                    os.environ["SCRCPY_SERVER_PATH"] = str(server)
                    os.environ["PHONECAM_SESSION"] = session
                    report("source " + session)
                else:
                    os.environ.pop("PHONECAM_SESSION", None)
                    if mode != "test" or mic == "phone":
                        raise CaptureError("Preview client missing. Reinstall PhoneCam.")
                capture(mode, lens, rotation, mic, quality, bitrate, view, monitor,
                        transport, endpoint, v4l2_device=v4l2_device, vdev_dir=vdev_dir)
    except CaptureError as exc:
        report("error " + str(exc))
        sys.exit(1)
    except FileNotFoundError as exc:
        report("error Missing: " + Path(exc.filename).name)
        sys.exit(1)
    except (OSError, ValueError, sp.SubprocessError, KeyError) as exc:
        print(exc, file=sys.stderr)
        report("error Could not finish. Check audio and disk space.")
        sys.exit(1)
