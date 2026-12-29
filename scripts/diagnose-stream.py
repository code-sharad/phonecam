"""Offline PhoneCam audit probes. Uses synthetic media and local sockets only."""
import socket
import subprocess
import sys
import tempfile
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "desktop"))
import companion as cp


class Channel(socket.socket):
    def pending(self):
        # No TLS buffering in this post-handshake fixture.
        return 0


def replay(case, folder):
    client, peer = socket.socketpair()
    channel = Channel(fileno=client.detach())
    stop = threading.Event()

    def phone():
        with peer:
            peer.settimeout(3)
            cp.recv_frame(peer)
            if case == "early":
                cp.send_frame(peer, cp.MSG_VIDEO, b"fixture", 1)
            cp.send_ctrl(peer, dict(type="started", width=1920, height=1080, audio=False, fps=30))
            if case == "heartbeat":
                for _ in range(12):
                    time.sleep(0.05)
                    cp.send_frame(peer, cp.MSG_HEARTBEAT)
            if case == "stop_error":
                stop.set()
                while cp.recv_frame(peer)[0] != cp.MSG_CTRL:
                    pass
            cp.send_ctrl(peer, dict(type="stopped", reason="camera_error"))
            time.sleep(0.2)

    with ThreadPoolExecutor(max_workers=1) as pool:
        task = pool.submit(phone)
        try:
            result = cp.run_session(
                "preview", tls_dir=folder, preconnected=(channel, {}, {}),
                stop_event=stop, stall_timeout=0.25, heartbeat_interval=0.1,
                on_report=lambda line: None, transport_override="tcp",
            )
            print(case, "clean stop =", result["stopped"], "frames =", result["video_frames"],
                  "seconds =", round(result["elapsed"], 3))
        except cp.CompanionError as exc:
            print(case, str(exc))
        finally:
            channel.close()
        try:
            task.result()
        except (BrokenPipeError, ConnectionResetError, EOFError):
            pass


def gap(folder):
    recovery = folder / "Recovery-gap"
    recovery.mkdir()
    raw_hevc, ts_video, audio = recovery / "raw.hevc", recovery / "video.ts", recovery / "mic.wav"
    base = ["ffmpeg", "-nostdin", "-loglevel", "error", "-f", "lavfi", "-i"]
    subprocess.run(base + [
        "testsrc2=size=160x90:rate=30:duration=2", "-c:v", "libx265", "-preset", "ultrafast",
        "-x265-params", "bframes=0:pools=1:log-level=error", "-f", "hevc", str(raw_hevc),
    ], check=True)
    subprocess.run(base + ["sine=duration=3", "-ar", "48000", str(audio)], check=True)
    data = raw_hevc.read_bytes()
    sizes = [
        int(line) for line in subprocess.check_output([
            "ffprobe", "-v", "error", "-f", "hevc", "-select_streams", "v",
            "-show_entries", "packet=size", "-of", "csv=p=0", str(raw_hevc),
        ], text=True).splitlines() if line.strip()
    ]
    units = []
    offset = 0
    for sz in sizes:
        units.append(data[offset:offset + sz])
        offset += sz
    with ts_video.open("wb") as f:
        mux = cp._TsMuxer(f, codec="hevc")
        for i, au in enumerate(units):
            pts_us = (i * 33333) + (1_000_000 if i >= 30 else 0)
            mux.write(au, pts_us, is_key=cp.is_hevc_keyframe(au))
        video_duration = mux.pts_90k / 90000.0 + 1.0 / 30.0
        frame_count = mux.frame_count
    output = cp._finalize_video_mp4(folder, ts_video, None, audio, 30,
                                    3.5, align_audio=True, video_frames=frame_count,
                                    video_duration=video_duration, codec="hevc")
    times = subprocess.check_output([
        "ffprobe", "-v", "error", "-select_streams", "v", "-show_entries",
        "packet=pts_time", "-of", "csv=p=0", str(output),
    ], text=True).splitlines()
    print("gap between frames 30 and 31, expected 1.033 s, exported",
          round(float(times[30]) - float(times[29]), 3), "s")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as tmp:
        for name in ("early", "heartbeat", "stop_error"):
            replay(name, Path(tmp))
        gap(Path(tmp))
