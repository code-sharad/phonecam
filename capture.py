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


class CaptureError(Exception):
    pass


def report(message):
    try:
        print(message, flush=True)
    except BrokenPipeError:
        # The recorder still needs to finish the file after the UI exits.
        os.dup2(os.open(os.devnull, os.O_WRONLY), 1)


def checked(args, timeout=15):
    return sp.run(args, check=True, stdin=sp.DEVNULL, capture_output=True,
                  text=True, timeout=timeout).stdout


def require_tools(mode, mic, monitor="off", local=False):
    tools = []
    if mode != "test" or mic == "phone":
        tools += ["scrcpy", "adb"]
    if mode in ("test", "record"):
        tools.append("ffmpeg")
        tools.append("ffplay" if mode == "test" else "ffprobe")
    if mic == "laptop" and mode != "preview" or (monitor != "off" and local):
        tools += ["pactl", "parec", "pacat"]
    for tool in tools:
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


def phone_command(lens, rotation, mic, mode, path, quality="1080", bitrate="8",
                  view="embedded", monitor="off"):
    cmd = ["scrcpy", "--select-usb", "--no-control"]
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
    if mic == "phone" and (mode != "preview" or monitor != "off"):
        cmd += ["--audio-source=mic", "--audio-codec=aac", "--require-audio"]
        if mode != "preview" or monitor != "listen":
            cmd.append("--no-audio-playback")
    else:
        cmd += ["--no-audio"]
    if mode in ("record", "test"):
        cmd += [f"--record={path}"]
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


def listen(args, started, limit, wav=None, monitor="off", local=False, embedded=False):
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
                    raise CaptureError("Camera stopped sending frames. Reconnect USB.")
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


def test_mic(mic):
    with tempfile.TemporaryDirectory(prefix="phonecam-audio-") as tmp:
        clip = Path(tmp) / ("sample.mka" if mic == "phone" else "sample.wav")
        cmd = (laptop_command(clip, True) if mic == "laptop" else
               phone_command("back", "0", mic, "test", clip))
        stopped, code = listen([cmd], "testing", 12, clip if mic == "laptop" else None)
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


def capture(mode, lens, rotation, mic, quality="1080", bitrate="8",
            view="embedded", monitor="off"):
    if mode == "test":
        test_mic(mic)
        return
    if mode == "preview":
        cmd = phone_command(lens, rotation, mic, mode, None, quality, bitrate, view, monitor)
        stopped, code = listen([cmd], mode, 0, monitor=monitor, local=mic == "laptop",
                               embedded=view == "embedded")
        if not stopped and code:
            raise CaptureError("Preview failed. Check USB and camera access.")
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
        commands.append(phone_command(lens, rotation, mic, mode, raw, quality, bitrate, view))
        start = time.monotonic()
        stopped, code = listen(commands, "record", 0, wav, embedded=view == "embedded")
        elapsed = time.monotonic() - start
        report("saving")
        if not raw.exists() or not raw.stat().st_size:
            raise CaptureError("No video. Check USB and camera access.")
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
        mode, lens, rotation, mic, quality, bitrate, view, monitor = sys.argv[1:]
        if (mode not in ("preview", "record", "test") or lens not in ("front", "back")
                or view not in ("embedded", "separate") or monitor not in ("off", "meter", "listen")
                or quality not in SHAPES or bitrate not in ("4", "8", "16")
                or rotation not in ("0", "90", "180", "270") or mic not in ("laptop", "phone")):
            raise CaptureError("Invalid recording options.")
        require_tools(mode, mic, monitor, mic == "laptop")
        with tempfile.TemporaryDirectory(prefix="phonecam-", dir="/dev/shm") as session:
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
            capture(mode, lens, rotation, mic, quality, bitrate, view, monitor)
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
