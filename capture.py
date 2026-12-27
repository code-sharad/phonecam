"""PhoneCam media worker. Only the camera, never a display, is a video source.

The UI owns the stdin pipe. Closing it stops capture and lets both writers
flush before the final MP4 appears. Stdout carries single-line UI updates.
"""
import json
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


def require_tools(mode, mic):
    tools = []
    if mode != "test" or mic == "phone":
        tools += ["scrcpy", "adb"]
    if mode != "preview":
        tools.append("ffmpeg")
        tools.append("ffplay" if mode == "test" else "ffprobe")
        if mic == "laptop":
            tools.append("pactl")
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
            "-ac", "1", "-ar", "48000", "-c:a", "pcm_s16le", str(path)]


def phone_command(lens, rotation, mic, mode, path):
    cmd = ["scrcpy", "--select-usb", "--no-control"]
    if mode == "test":
        cmd += ["--no-video", "--no-window", "--time-limit=4"]
    else:
        cmd += ["--video-source=camera", f"--camera-facing={lens}",
                "--camera-size=1920x1080", "--camera-fps=30",
                f"--capture-orientation={rotation}", "--video-codec=h264",
                "--window-title=PhoneCam " + ("Recording" if mode == "record" else "Preview")]
    if mic == "phone" and mode != "preview":
        cmd += ["--audio-source=mic", "--audio-codec=aac", "--require-audio",
                "--no-audio-playback"]
    else:
        cmd += ["--no-audio"]
    if mode != "preview":
        cmd += [f"--record={path}"]
    return cmd


def probe(path):
    data = json.loads(checked(["ffprobe", "-v", "error", "-show_streams",
                               "-show_format", "-of", "json", str(path)]))
    return {s["codec_type"]: s for s in data["streams"]}, float(data["format"]["duration"])


def finish(folder, raw, wav, rotation, elapsed):
    streams, duration = probe(raw)
    video = streams.get("video", {})
    expected = (1080, 1920) if rotation in ("90", "270") else (1920, 1080)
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
        args += ["-map", "0:v:0", "-map", "0:a:0", "-c:a", "copy"]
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


def listen(args, started, limit):
    """Wait for all processes or UI stop, reporting startup and elapsed time."""
    procs = []
    poll = select.poll()
    poll.register(0, select.POLLIN | select.POLLHUP | select.POLLERR)
    began = time.monotonic()
    last = -1
    stopped = False
    try:
        for cmd in args:
            procs.append(sp.Popen(cmd, stdin=sp.DEVNULL, stdout=sp.DEVNULL))
        while all(p.poll() is None for p in procs):
            elapsed = int(time.monotonic() - began)
            if limit and elapsed >= limit:
                raise CaptureError("Microphone test timed out.")
            if elapsed != last:
                report(f"{started} {elapsed}")
                last = elapsed
            if poll.poll(100):
                stopped = True
                break
        local_failed = len(procs) > 1 and procs[0].poll() is not None
    finally:
        stop_all(procs)
    if local_failed:
        raise CaptureError("Laptop mic unavailable. Check Sound settings.")
    return stopped, procs[-1].returncode


def test_mic(mic):
    with tempfile.TemporaryDirectory(prefix="phonecam-audio-") as tmp:
        clip = Path(tmp) / ("sample.mka" if mic == "phone" else "sample.wav")
        cmd = (laptop_command(clip, True) if mic == "laptop" else
               phone_command("back", "0", mic, "test", clip))
        stopped, code = listen([cmd], "testing", 12)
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


def capture(mode, lens, rotation, mic):
    if mode == "test":
        test_mic(mic)
        return
    if mode == "preview":
        cmd = phone_command(lens, rotation, mic, mode, None)
        stopped, code = listen([cmd], "preview", 0)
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
        commands.append(phone_command(lens, rotation, mic, mode, raw))
        start = time.monotonic()
        stopped, code = listen(commands, "record", 0)
        elapsed = time.monotonic() - start
        report("saving")
        if not raw.exists() or not raw.stat().st_size:
            raise CaptureError("No video. Check USB and camera access.")
        final = finish(folder, raw, wav, rotation, elapsed)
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
        mode, lens, rotation, mic = sys.argv[1:]
        if (mode not in ("preview", "record", "test") or lens not in ("front", "back")
                or rotation not in ("0", "90", "180", "270") or mic not in ("laptop", "phone")):
            raise CaptureError("Invalid recording options.")
        require_tools(mode, mic)
        capture(mode, lens, rotation, mic)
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
