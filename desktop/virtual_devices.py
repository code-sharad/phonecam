"""PhoneCam persistent user-space virtual camera and virtual microphone hub.

Owned by the desktop UI so both virtual devices stay registered across all apps
and browsers (V4L2, PipeWire, WebRTC browsers, OBS, Isocast, Zoom, Discord)
for the entire time PhoneCam is running—even while idle, switching Preview and
Record, rotating, or flipping lenses.

Virtual camera:
  - Keeps /dev/videoN (v4l2loopback, exclusive_caps=1) open in YUYV (yuyv422),
    the most widely accepted format across V4L2 apps (including Isocast and
    Chromium/Firefox).
  - Optionally also publishes a user-space PipeWire Video/Source (YUY2) via
    gst-launch-1.0 pipewiresink when available, because WirePlumber caches
    v4l2loopback's boot-time :video_output: udev state when exclusive_caps=1.

Virtual microphone:
  - Publishes a real non-monitor Audio/Source ("PhoneCam Mic", 48 kHz mono
    s16le) via pw-cat (auto-cleans up on crash/exit, creates no fake speaker
    output), with pactl module-pipe-source fallback for classic PulseAudio.

Control protocol (newline-delimited JSON on stdin; EOF shuts down cleanly):
  {"cmd": "vcam", "enabled": true|false}
  {"cmd": "vmic", "enabled": true|false}
  {"cmd": "session", "dir": "/dev/shm/phonecam-...", "width": W, "height": H,
   "view": "embedded"|"separate", "mic": "phone"|"laptop"}
  {"cmd": "quit"}

Status protocol (single-line updates on stdout):
  vdev <private_dir>
  vcam <dev_path_or_off>
  vmic <source_name_or_off>
  warn <component> <message>
"""
from __future__ import annotations

import errno
import fcntl
import json
import os
from pathlib import Path
import re
import select
import shutil
import signal
import socket
import struct
import subprocess as sp
import sys
import tempfile
import threading
import time

# Linux V4L2 constants verified against <linux/videodev2.h> (x86_64 / standard).
VIDIOC_S_FMT = 0xC0D05605
VIDIOC_G_FMT = 0xC0D05604
V4L2_BUF_TYPE_VIDEO_OUTPUT = 2
V4L2_FIELD_NONE = 1
V4L2_PIX_FMT_YUYV = 0x56595559  # fourcc('Y','U','Y','V')
V4L2_COLORSPACE_SRGB = 8
F_SETPIPE_SZ = 1031

AUDIO_SAMPLE_RATE = 48000
AUDIO_CHANNELS = 1
AUDIO_SAMPLE_BYTES = 2
AUDIO_CHUNK_MS = 20
AUDIO_CHUNK_BYTES = (AUDIO_SAMPLE_RATE * AUDIO_CHANNELS * AUDIO_SAMPLE_BYTES * AUDIO_CHUNK_MS) // 1000
AUDIO_MAX_BUFFER_BYTES = AUDIO_CHUNK_BYTES * 10  # 200 ms cap (fits 64 ms reader chunks)

VIDEO_FPS = 30
VIDEO_FRAME_INTERVAL = 1.0 / VIDEO_FPS
VMIC_NODE_NAME = "phonecam_mic"
VMIC_DESCRIPTION = "PhoneCam Mic"
VCAM_NODE_NAME = "phonecam_video"
VCAM_DESCRIPTION = "PhoneCam"


def _emit(line: str) -> None:
    try:
        print(line, flush=True)
    except BrokenPipeError:
        pass


def valid_v4l2_device(path: str) -> bool:
    return isinstance(path, str) and bool(re.fullmatch(r"/dev/video[0-9]+", path))


def find_v4l2_device(sys_root: str = "/sys/devices/virtual/video4linux", dev_root: str = "/dev") -> str | None:
    """Return a v4l2loopback device path, preferring one labeled PhoneCam."""
    root = Path(sys_root)
    if not root.is_dir():
        return None
    preferred: list[str] = []
    others: list[str] = []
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


def build_v4l2_yuyv_format(width: int, height: int) -> bytes:
    """Pack struct v4l2_format (208 bytes on Linux x86_64) for YUYV output."""
    buf = bytearray(208)
    sizeimage = width * height * 2
    bytesperline = width * 2
    struct.pack_into("<I", buf, 0, V4L2_BUF_TYPE_VIDEO_OUTPUT)
    # fmt.pix sits at byte offset 8 (4-byte type + 4-byte alignment padding).
    struct.pack_into(
        "<IIIIIIII",
        buf,
        8,
        width,
        height,
        V4L2_PIX_FMT_YUYV,
        V4L2_FIELD_NONE,
        bytesperline,
        sizeimage,
        V4L2_COLORSPACE_SRGB,
        0,
    )
    return bytes(buf)


def unpack_v4l2_pix_format(raw: bytes) -> tuple[int, int, int, int]:
    """Return (width, height, pixelformat, sizeimage) from struct v4l2_format."""
    width, height, pixfmt, _field, _bpl, sizeimage = struct.unpack_from("<IIIIII", raw, 8)
    return width, height, pixfmt, sizeimage


def make_solid_yuyv(width: int, height: int, y: int = 17, u: int = 128, v: int = 128) -> bytes:
    """Return a packed YUYV422 frame of a uniform color (defaults to #111110-ish dark)."""
    macro = bytes((y & 0xFF, u & 0xFF, y & 0xFF, v & 0xFF))
    return macro * ((width * height) // 2)


def make_standby_yuyv(width: int, height: int) -> bytes:
    """Generate a clean standby YUYV422 frame once at startup."""
    frame_bytes = width * height * 2
    if shutil.which("ffmpeg"):
        try:
            vf = (
                "drawbox=x=iw/2-22:y=ih/2-70:w=44:h=44:color=0xff551a@0.9:t=fill,"
                "drawtext=text='PHONECAM':fontcolor=0xf2f1ec:fontsize=46:"
                "x=(w-text_w)/2:y=(h-text_h)/2+6,"
                "drawtext=text='Waiting for phone camera':fontcolor=0x9c9b93:fontsize=22:"
                "x=(w-text_w)/2:y=(h-text_h)/2+52"
            )
            res = sp.run(
                [
                    "ffmpeg", "-nostdin", "-loglevel", "error",
                    "-f", "lavfi", "-i", f"color=c=0x111110:s={width}x{height}:d=0.1:r=10",
                    "-frames:v", "1", "-vf", vf,
                    "-f", "rawvideo", "-pix_fmt", "yuyv422", "pipe:1",
                ],
                stdin=sp.DEVNULL, capture_output=True, timeout=5, check=True,
            )
            if len(res.stdout) == frame_bytes:
                return res.stdout
        except (OSError, sp.SubprocessError):
            pass
    # Pure-Python minimal standby frame: dark canvas with a subtle orange tally bar.
    buf = bytearray(make_solid_yuyv(width, height, y=17, u=128, v=128))
    bar_w = min(width // 10, 120)
    bar_w -= bar_w % 2
    bar_h = max(8, height // 90)
    x0 = (width - bar_w) // 2
    x0 -= x0 % 2
    y0 = (height - bar_h) // 2
    orange = bytes((115, 73, 224, 224))  # ~#ff551a in limited-range YUYV
    row_bytes = orange * (bar_w // 2)
    stride = width * 2
    for row in range(y0, y0 + bar_h):
        start = row * stride + x0 * 2
        buf[start:start + len(row_bytes)] = row_bytes
    return bytes(buf)


def has_gst_pipewiresink() -> bool:
    if not shutil.which("gst-launch-1.0") or not shutil.which("gst-inspect-1.0"):
        return False
    try:
        res = sp.run(
            ["gst-inspect-1.0", "pipewiresink"],
            stdin=sp.DEVNULL, stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3,
        )
        return res.returncode == 0
    except (OSError, sp.SubprocessError):
        return False


def _stop_proc(proc: sp.Popen | None, timeout: float = 1.5) -> None:
    if proc is None:
        return
    if proc.poll() is None:
        try:
            proc.terminate()
        except OSError:
            pass
        try:
            proc.wait(timeout=timeout)
        except sp.TimeoutExpired:
            try:
                proc.kill()
            except OSError:
                pass
            try:
                proc.wait(timeout=1.0)
            except (OSError, sp.TimeoutExpired):
                pass


def build_rgba_to_yuyv_cmd(src_w: int, src_h: int, dst_w: int, dst_h: int) -> list[str]:
    vf = (
        f"scale={dst_w}:{dst_h}:force_original_aspect_ratio=decrease:flags=fast_bilinear,"
        f"pad={dst_w}:{dst_h}:(ow-iw)/2:(oh-ih)/2:color=0x111110"
    )
    return [
        "ffmpeg", "-nostdin", "-loglevel", "error",
        "-f", "rawvideo", "-pix_fmt", "rgba", "-s", f"{src_w}x{src_h}", "-i", "pipe:0",
        "-vf", vf,
        "-fps_mode", "passthrough",
        "-flush_packets", "1",
        "-f", "rawvideo", "-pix_fmt", "yuyv422", "pipe:1",
    ]


class _LatestFrameSlot:
    """Single-slot non-blocking frame handoff so slow outputs never stall others."""

    def __init__(self) -> None:
        self._cond = threading.Condition()
        self._frame: bytes | None = None
        self._seq = 0
        self._closed = False

    def put(self, frame: bytes) -> None:
        with self._cond:
            if self._closed:
                return
            self._frame = frame
            self._seq += 1
            self._cond.notify_all()

    def wait_next(self, last_seq: int, timeout: float = 0.25) -> tuple[int, bytes | None]:
        with self._cond:
            if self._seq == last_seq and not self._closed:
                self._cond.wait(timeout=timeout)
            if self._closed:
                return last_seq, None
            if self._seq == last_seq:
                return last_seq, None
            return self._seq, self._frame

    def close(self) -> None:
        with self._cond:
            self._closed = True
            self._cond.notify_all()


class VirtualMic:
    """Publishes PhoneCam Mic as a real non-monitor Audio/Source."""

    def __init__(self, vdev_dir: Path) -> None:
        self._vdev_dir = vdev_dir
        self._sock_path = vdev_dir / "audio.sock"
        self._fifo_path = vdev_dir / "mic.fifo"
        self._lock = threading.Lock()
        self._buf = bytearray()
        self._last_audio_mono = 0.0
        self._stop = threading.Event()
        self._enabled = False
        self._backend = ""
        self._proc: sp.Popen | None = None
        self._out_fd: int | None = None
        self._pa_module: str | None = None
        self._srv: socket.socket | None = None
        self._threads: list[threading.Thread] = []

    @property
    def active_name(self) -> str:
        return VMIC_NODE_NAME if self._enabled else ""

    def start(self) -> bool:
        with self._lock:
            if self._enabled:
                return True
        if not self._open_backend():
            return False
        self._stop.clear()
        self._start_socket()
        pacer = threading.Thread(target=self._pace_loop, daemon=True)
        pacer.start()
        self._threads.append(pacer)
        self._enabled = True
        _emit(f"vmic {VMIC_NODE_NAME}")
        return True

    def stop(self) -> None:
        self._stop.set()
        self._enabled = False
        srv = self._srv
        self._srv = None
        if srv is not None:
            try:
                srv.close()
            except OSError:
                pass
        for t in self._threads:
            t.join(timeout=1.5)
        self._threads.clear()
        self._close_backend()
        try:
            self._sock_path.unlink(missing_ok=True)
        except OSError:
            pass
        with self._lock:
            self._buf.clear()
        _emit("vmic off")

    def clear_buffer(self) -> None:
        with self._lock:
            self._buf.clear()
            self._last_audio_mono = 0.0

    def push_pcm(self, data: bytes) -> None:
        if not data:
            return
        usable = len(data) - (len(data) % AUDIO_SAMPLE_BYTES)
        if usable <= 0:
            return
        with self._lock:
            self._buf.extend(data[:usable])
            if len(self._buf) > AUDIO_MAX_BUFFER_BYTES:
                overflow = len(self._buf) - AUDIO_MAX_BUFFER_BYTES
                overflow += overflow % AUDIO_SAMPLE_BYTES
                del self._buf[:overflow]
            self._last_audio_mono = time.monotonic()

    def _open_backend(self) -> bool:
        if shutil.which("pw-cat"):
            try:
                props = (
                    f'media.class=Audio/Source node.name={VMIC_NODE_NAME} '
                    f'node.description="{VMIC_DESCRIPTION}" '
                    f'device.description="{VMIC_DESCRIPTION}" '
                    f'node.nick="{VMIC_DESCRIPTION}" '
                    f'media.role=Communication node.virtual=true priority.session=500'
                )
                proc = sp.Popen(
                    [
                        "pw-cat", "--playback", "--raw",
                        f"--rate={AUDIO_SAMPLE_RATE}",
                        f"--channels={AUDIO_CHANNELS}",
                        "--format=s16",
                        "--latency=20ms",
                        f"--properties={props}",
                        "-",
                    ],
                    stdin=sp.PIPE, stdout=sp.DEVNULL, stderr=sp.DEVNULL, bufsize=0,
                )
                fd = proc.stdin.fileno()
                try:
                    fcntl.fcntl(fd, F_SETPIPE_SZ, 4096)
                except OSError:
                    pass
                os.set_blocking(fd, False)
                self._proc = proc
                self._out_fd = fd
                self._backend = "pw-cat"
                return True
            except OSError as exc:
                _emit(f"warn vmic Could not start PipeWire virtual mic: {exc}")
        if shutil.which("pactl"):
            try:
                self._fifo_path.unlink(missing_ok=True)
                os.mkfifo(self._fifo_path, 0o600)
                desc_escaped = VMIC_DESCRIPTION.replace(" ", r"\ ")
                res = sp.run(
                    [
                        "pactl", "load-module", "module-pipe-source",
                        f"source_name={VMIC_NODE_NAME}",
                        f"file={self._fifo_path}",
                        "format=s16le",
                        f"rate={AUDIO_SAMPLE_RATE}",
                        f"channels={AUDIO_CHANNELS}",
                        f"source_properties=device.description={desc_escaped}",
                    ],
                    stdin=sp.DEVNULL, capture_output=True, text=True, timeout=4, check=True,
                )
                mod_id = res.stdout.strip()
                if mod_id.isdigit():
                    self._pa_module = mod_id
                    # Open read-write non-blocking so we never block or hit EOF if no consumer reads yet.
                    fd = os.open(str(self._fifo_path), os.O_RDWR | os.O_NONBLOCK)
                    try:
                        fcntl.fcntl(fd, F_SETPIPE_SZ, 4096)
                    except OSError:
                        pass
                    self._out_fd = fd
                    self._backend = "pactl"
                    return True
            except (OSError, sp.SubprocessError) as exc:
                _emit(f"warn vmic Could not create virtual microphone: {exc}")
                try:
                    self._fifo_path.unlink(missing_ok=True)
                except OSError:
                    pass
        _emit("warn vmic Install pipewire (pw-cat) or pulseaudio-utils (pactl) for virtual mic.")
        return False

    def _close_backend(self) -> None:
        if self._proc is not None:
            stdin = self._proc.stdin
            self._out_fd = None
            if stdin is not None:
                try:
                    stdin.close()
                except OSError:
                    pass
            _stop_proc(self._proc, timeout=1.5)
            self._proc = None
        elif self._out_fd is not None:
            try:
                os.close(self._out_fd)
            except OSError:
                pass
            self._out_fd = None
        if self._pa_module is not None:
            try:
                sp.run(
                    ["pactl", "unload-module", self._pa_module],
                    stdin=sp.DEVNULL, stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=3,
                )
            except (OSError, sp.SubprocessError):
                pass
            self._pa_module = None
        try:
            self._fifo_path.unlink(missing_ok=True)
        except OSError:
            pass
        self._backend = ""

    def _start_socket(self) -> None:
        self._sock_path.unlink(missing_ok=True)
        srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        srv.bind(str(self._sock_path))
        os.chmod(self._sock_path, 0o600)
        srv.listen(2)
        srv.settimeout(0.2)
        self._srv = srv
        t = threading.Thread(target=self._accept_loop, daemon=True)
        t.start()
        self._threads.append(t)

    def _accept_loop(self) -> None:
        active_conn: socket.socket | None = None
        active_thread: threading.Thread | None = None
        while not self._stop.is_set() and self._srv is not None:
            try:
                conn, _ = self._srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            if active_conn is not None:
                try:
                    active_conn.close()
                except OSError:
                    pass
            if active_thread is not None:
                active_thread.join(timeout=0.5)
            self.clear_buffer()
            active_conn = conn
            active_thread = threading.Thread(target=self._client_loop, args=(conn,), daemon=True)
            active_thread.start()
        if active_conn is not None:
            try:
                active_conn.close()
            except OSError:
                pass
        if active_thread is not None:
            active_thread.join(timeout=0.5)

    def _client_loop(self, conn: socket.socket) -> None:
        conn.settimeout(0.25)
        try:
            while not self._stop.is_set():
                try:
                    data = conn.recv(AUDIO_CHUNK_BYTES * 2)
                except socket.timeout:
                    continue
                except OSError:
                    break
                if not data:
                    break
                self.push_pcm(data)
        finally:
            try:
                conn.close()
            except OSError:
                pass

    def _pop_chunk(self, silence: bytes) -> bytes:
        with self._lock:
            if len(self._buf) >= AUDIO_CHUNK_BYTES:
                chunk = bytes(self._buf[:AUDIO_CHUNK_BYTES])
                del self._buf[:AUDIO_CHUNK_BYTES]
                return chunk
            if self._buf and (time.monotonic() - self._last_audio_mono) > 0.08:
                tail = bytes(self._buf)
                self._buf.clear()
                return tail + silence[len(tail):]
            return silence

    def _pace_loop(self) -> None:
        silence = b"\x00" * AUDIO_CHUNK_BYTES
        next_tick = time.monotonic()
        restarted = False
        while not self._stop.is_set():
            if self._proc is not None and self._proc.poll() is not None:
                if not restarted:
                    restarted = True
                    _emit("warn vmic Virtual microphone restarted.")
                    self._close_backend()
                    if not self._open_backend():
                        return
                else:
                    _emit("warn vmic Virtual microphone stopped.")
                    return
            chunk = self._pop_chunk(silence)
            fd = self._out_fd
            if fd is not None:
                try:
                    os.write(fd, chunk)
                except BlockingIOError:
                    pass
                except OSError as exc:
                    if exc.errno not in (errno.EAGAIN, errno.EWOULDBLOCK, errno.EPIPE):
                        _emit(f"warn vmic Virtual mic write failed: {exc}")
                        return
            next_tick += AUDIO_CHUNK_MS / 1000.0
            sleep_for = next_tick - time.monotonic()
            if sleep_for > 0:
                self._stop.wait(sleep_for)
            elif sleep_for < -0.2:
                next_tick = time.monotonic()


class VirtualCam:
    """Keeps /dev/videoN (YUYV) and optional PipeWire Video/Source (YUY2) live."""

    def __init__(self, vdev_dir: Path, width: int = 1920, height: int = 1080) -> None:
        self._vdev_dir = vdev_dir
        self._sock_path = vdev_dir / "video.sock"
        self.width = width
        self.height = height
        self.frame_bytes = width * height * 2
        self._standby = make_standby_yuyv(width, height)
        self._lock = threading.Lock()
        self._latest_frame = self._standby
        self._last_live_mono = 0.0
        self._stop = threading.Event()
        self._enabled = False
        self._v4l2_dev = ""
        self._v4l2_fd: int | None = None
        self._pw_proc: sp.Popen | None = None
        self._pw_slot = _LatestFrameSlot()
        self._srv: socket.socket | None = None
        self._session_dir = ""
        self._session_w = 0
        self._session_h = 0
        self._session_view = "embedded"
        self._session_gen = 0
        self._threads: list[threading.Thread] = []

    @property
    def active_dev(self) -> str:
        return self._v4l2_dev if self._enabled else ""

    def set_session(self, session_dir: str, width: int, height: int, view: str = "embedded") -> None:
        with self._lock:
            self._session_dir = session_dir
            self._session_w = width if width > 0 else 0
            self._session_h = height if height > 0 else 0
            self._session_view = view if view in ("embedded", "separate") else "embedded"
            self._session_gen += 1
            if not session_dir:
                self._latest_frame = self._standby
                self._last_live_mono = 0.0

    def push_yuyv(self, frame: bytes, expected_gen: int | None = None) -> None:
        if len(frame) != self.frame_bytes:
            return
        with self._lock:
            if expected_gen is not None and self._session_gen != expected_gen:
                return
            self._latest_frame = frame
            self._last_live_mono = time.monotonic()

    def start(self) -> bool:
        if self._enabled:
            return True
        self._stop.clear()
        self._pw_slot = _LatestFrameSlot()
        opened_any = False

        dev = find_v4l2_device()
        if dev and self._open_v4l2(dev):
            self._v4l2_dev = dev
            opened_any = True
        else:
            self._v4l2_dev = ""
            if not dev:
                _emit(
                    'warn vcam Virtual camera driver not loaded. Run: '
                    'sudo modprobe v4l2loopback video_nr=2 card_label="PhoneCam" exclusive_caps=1'
                )

        if has_gst_pipewiresink() and self._open_pipewire():
            opened_any = True
            pw_t = threading.Thread(target=self._pw_writer_loop, daemon=True)
            pw_t.start()
            self._threads.append(pw_t)

        if not opened_any:
            _emit("vcam off")
            return False

        self._start_socket()
        pacer = threading.Thread(target=self._pace_loop, daemon=True)
        pacer.start()
        self._threads.append(pacer)
        watcher = threading.Thread(target=self._session_watch_loop, daemon=True)
        watcher.start()
        self._threads.append(watcher)
        self._enabled = True
        _emit(f"vcam {self._v4l2_dev or 'pipewire'}")
        return True

    def stop(self) -> None:
        self._stop.set()
        self._enabled = False
        self._pw_slot.close()
        srv = self._srv
        self._srv = None
        if srv is not None:
            try:
                srv.close()
            except OSError:
                pass
        for t in self._threads:
            t.join(timeout=2.0)
        self._threads.clear()
        self._close_v4l2()
        self._close_pipewire()
        try:
            self._sock_path.unlink(missing_ok=True)
        except OSError:
            pass
        with self._lock:
            self._latest_frame = self._standby
            self._last_live_mono = 0.0
        _emit("vcam off")

    def _open_v4l2(self, dev: str) -> bool:
        if not valid_v4l2_device(dev):
            return False
        fd = None
        try:
            fd = os.open(dev, os.O_WRONLY | os.O_CLOEXEC)
            fmt = build_v4l2_yuyv_format(self.width, self.height)
            res = fcntl.ioctl(fd, VIDIOC_S_FMT, fmt)
            w, h, pixfmt, sizeimage = unpack_v4l2_pix_format(res)
            if pixfmt != V4L2_PIX_FMT_YUYV or w != self.width or h != self.height or sizeimage < self.frame_bytes:
                _emit(f"warn vcam {dev} did not accept {self.width}x{self.height} YUYV (got {w}x{h}).")
                os.close(fd)
                return False
            # Push initial standby frame so v4l2loopback flips to Video Capture immediately.
            os.write(fd, self._standby)
            self._v4l2_fd = fd
            return True
        except OSError as exc:
            if fd is not None:
                try:
                    os.close(fd)
                except OSError:
                    pass
            _emit(f"warn vcam Could not open {dev}: {exc}")
            return False

    def _close_v4l2(self) -> None:
        if self._v4l2_fd is not None:
            try:
                os.close(self._v4l2_fd)
            except OSError:
                pass
            self._v4l2_fd = None
        self._v4l2_dev = ""

    def _open_pipewire(self) -> bool:
        try:
            props = (
                f"properties,media.class=Video/Source,media.role=Camera,"
                f"node.name={VCAM_NODE_NAME},node.description={VCAM_DESCRIPTION}"
            )
            proc = sp.Popen(
                [
                    "gst-launch-1.0", "-q",
                    "fdsrc", "fd=0", f"blocksize={self.frame_bytes}", "!",
                    "rawvideoparse", "format=yuy2",
                    f"width={self.width}", f"height={self.height}",
                    f"framerate={VIDEO_FPS}/1", "!",
                    "pipewiresink", "mode=provide",
                    f"stream-properties={props}",
                    f"client-name={VCAM_DESCRIPTION}",
                ],
                stdin=sp.PIPE, stdout=sp.DEVNULL, stderr=sp.DEVNULL, bufsize=0,
            )
            self._pw_proc = proc
            return True
        except OSError as exc:
            _emit(f"warn vcam Could not start PipeWire camera: {exc}")
            return False

    def _close_pipewire(self) -> None:
        if self._pw_proc is not None:
            if self._pw_proc.stdin is not None:
                try:
                    self._pw_proc.stdin.close()
                except OSError:
                    pass
            _stop_proc(self._pw_proc, timeout=1.5)
            self._pw_proc = None

    def _pw_writer_loop(self) -> None:
        seq = 0
        while not self._stop.is_set():
            proc = self._pw_proc
            if proc is None or proc.poll() is not None or proc.stdin is None:
                return
            next_seq, frame = self._pw_slot.wait_next(seq, timeout=0.25)
            if frame is None:
                continue
            seq = next_seq
            try:
                view = memoryview(frame)
                written = 0
                fd = proc.stdin.fileno()
                while written < len(view) and not self._stop.is_set():
                    n = os.write(fd, view[written:])
                    if n <= 0:
                        return
                    written += n
            except OSError:
                return

    def _start_socket(self) -> None:
        self._sock_path.unlink(missing_ok=True)
        srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        srv.bind(str(self._sock_path))
        os.chmod(self._sock_path, 0o600)
        srv.listen(2)
        srv.settimeout(0.2)
        self._srv = srv
        t = threading.Thread(target=self._accept_loop, daemon=True)
        t.start()
        self._threads.append(t)

    def _accept_loop(self) -> None:
        active_conn: socket.socket | None = None
        active_thread: threading.Thread | None = None
        while not self._stop.is_set() and self._srv is not None:
            try:
                conn, _ = self._srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            if active_conn is not None:
                try:
                    active_conn.close()
                except OSError:
                    pass
            if active_thread is not None:
                active_thread.join(timeout=0.5)
            active_conn = conn
            active_thread = threading.Thread(target=self._client_loop, args=(conn,), daemon=True)
            active_thread.start()
        if active_conn is not None:
            try:
                active_conn.close()
            except OSError:
                pass
        if active_thread is not None:
            active_thread.join(timeout=0.5)

    def _client_loop(self, conn: socket.socket) -> None:
        """Read exact raw YUYV frames of size self.frame_bytes from separate-view workers."""
        conn.settimeout(0.5)
        buf = bytearray(self.frame_bytes)
        view = memoryview(buf)
        offset = 0
        try:
            while not self._stop.is_set():
                try:
                    n = conn.recv_into(view[offset:])
                except socket.timeout:
                    continue
                except OSError:
                    break
                if n == 0:
                    break
                offset += n
                if offset == self.frame_bytes:
                    self.push_yuyv(bytes(buf))
                    offset = 0
        finally:
            try:
                conn.close()
            except OSError:
                pass

    def _session_watch_loop(self) -> None:
        """Convert already-decoded embedded session_dir/frame RGBA into YUYV.

        Reuses the single preview decode across USB scrcpy, Wi-Fi ADB scrcpy,
        Companion TCP, and Companion WebRTC—eliminating duplicate video decoding.
        """
        conv_proc: sp.Popen | None = None
        conv_reader: threading.Thread | None = None
        conv_gen = -1
        conv_dims = (0, 0)
        last_seq = ""

        def stop_conv() -> None:
            nonlocal conv_proc, conv_reader
            if conv_proc is not None:
                if conv_proc.stdin is not None:
                    try:
                        conv_proc.stdin.close()
                    except OSError:
                        pass
                _stop_proc(conv_proc, timeout=1.0)
                conv_proc = None
            if conv_reader is not None:
                conv_reader.join(timeout=1.0)
                conv_reader = None

        def start_conv(src_w: int, src_h: int, expected_gen: int) -> None:
            nonlocal conv_proc, conv_reader
            stop_conv()
            if not shutil.which("ffmpeg"):
                return
            try:
                proc = sp.Popen(
                    build_rgba_to_yuyv_cmd(src_w, src_h, self.width, self.height),
                    stdin=sp.PIPE, stdout=sp.PIPE, stderr=sp.DEVNULL, bufsize=0,
                )
            except OSError:
                return
            conv_proc = proc

            def _read_out() -> None:
                buf = bytearray(self.frame_bytes)
                view = memoryview(buf)
                stdout = proc.stdout
                if stdout is None:
                    return
                try:
                    while not self._stop.is_set():
                        got = 0
                        while got < self.frame_bytes:
                            chunk = stdout.read(self.frame_bytes - got)
                            if not chunk:
                                return
                            end = got + len(chunk)
                            view[got:end] = chunk
                            got = end
                        self.push_yuyv(bytes(buf), expected_gen=expected_gen)
                finally:
                    try:
                        stdout.close()
                    except OSError:
                        pass

            conv_reader = threading.Thread(target=_read_out, daemon=True)
            conv_reader.start()

        try:
            while not self._stop.is_set():
                with self._lock:
                    sdir = self._session_dir
                    sw = self._session_w
                    sh = self._session_h
                    sview = self._session_view
                    sgen = self._session_gen

                if not sdir or sview != "embedded" or sw <= 0 or sh <= 0:
                    if conv_proc is not None:
                        stop_conv()
                    conv_gen = sgen
                    conv_dims = (0, 0)
                    last_seq = ""
                    self._stop.wait(0.05)
                    continue

                if sgen != conv_gen or (sw, sh) != conv_dims or (conv_proc is not None and conv_proc.poll() is not None):
                    conv_gen = sgen
                    conv_dims = (sw, sh)
                    last_seq = ""
                    start_conv(sw, sh, sgen)

                if conv_proc is None or conv_proc.stdin is None:
                    self._stop.wait(0.1)
                    continue

                seq_path = Path(sdir) / "frame_seq"
                frame_path = Path(sdir) / "frame"
                try:
                    seq = seq_path.read_text(encoding="ascii").strip()
                except OSError:
                    self._stop.wait(0.01)
                    continue
                if not seq or seq == last_seq:
                    self._stop.wait(0.008)
                    continue
                try:
                    rgba = frame_path.read_bytes()
                except OSError:
                    self._stop.wait(0.005)
                    continue
                expected_bytes = sw * sh * 4
                if len(rgba) != expected_bytes:
                    self._stop.wait(0.005)
                    continue
                last_seq = seq
                try:
                    conv_proc.stdin.write(rgba)
                except OSError:
                    stop_conv()
        finally:
            stop_conv()

    def _pace_loop(self) -> None:
        next_tick = time.monotonic()
        while not self._stop.is_set():
            with self._lock:
                if self._last_live_mono > 0 and (time.monotonic() - self._last_live_mono) < 2.0:
                    frame = self._latest_frame
                else:
                    frame = self._standby
            if self._v4l2_fd is not None:
                try:
                    os.write(self._v4l2_fd, frame)
                except OSError as exc:
                    _emit(f"warn vcam Virtual camera write failed: {exc}")
                    self._close_v4l2()
            if self._pw_proc is not None and self._pw_proc.poll() is None:
                self._pw_slot.put(frame)
            next_tick += VIDEO_FRAME_INTERVAL
            sleep_for = next_tick - time.monotonic()
            if sleep_for > 0:
                self._stop.wait(sleep_for)
            elif sleep_for < -0.2:
                next_tick = time.monotonic()


def _parse_args(argv: list[str]) -> tuple[bool, bool, int, int]:
    enable_vcam = False
    enable_vmic = True
    quality = 1080
    i = 0
    while i < len(argv):
        arg = argv[i]
        if arg == "--vcam":
            enable_vcam = True
        elif arg == "--no-vcam":
            enable_vcam = False
        elif arg == "--vmic":
            enable_vmic = True
        elif arg == "--no-vmic":
            enable_vmic = False
        elif arg == "--quality" and i + 1 < len(argv):
            quality = 720 if argv[i + 1] == "720" else 1080
            i += 1
        elif arg.startswith("--quality="):
            quality = 720 if arg.split("=", 1)[1] == "720" else 1080
        i += 1
    if quality == 720:
        return enable_vcam, enable_vmic, 1280, 720
    return enable_vcam, enable_vmic, 1920, 1080


def main(argv: list[str] | None = None) -> int:
    os.umask(0o077)
    enable_vcam, enable_vmic, width, height = _parse_args(sys.argv[1:] if argv is None else argv)
    stop_flag = threading.Event()

    def _on_sig(_signum: int, _frame: object) -> None:
        stop_flag.set()

    signal.signal(signal.SIGTERM, _on_sig)
    signal.signal(signal.SIGINT, _on_sig)

    base_dir = "/dev/shm" if os.path.isdir("/dev/shm") else None
    with tempfile.TemporaryDirectory(prefix="phonecam-vdev-", dir=base_dir) as tmp:
        vdev_dir = Path(tmp)
        os.chmod(vdev_dir, 0o700)
        # Publish canvas dimensions so separate-view workers match exactly.
        meta = {"width": width, "height": height, "fps": VIDEO_FPS, "pixfmt": "yuyv422"}
        (vdev_dir / "meta.json").write_text(json.dumps(meta, separators=(",", ":")), encoding="utf-8")

        vmic = VirtualMic(vdev_dir)
        vcam = VirtualCam(vdev_dir, width=width, height=height)

        _emit(f"vdev {vdev_dir}")
        if enable_vmic:
            vmic.start()
        if enable_vcam:
            vcam.start()
        else:
            _emit("vcam off")

        try:
            poll = select.poll()
            poll.register(0, select.POLLIN | select.POLLHUP | select.POLLERR)
            pending = bytearray()
            while not stop_flag.is_set():
                events = poll.poll(200)
                if not events:
                    continue
                _fd, flags = events[0]
                if flags & (select.POLLHUP | select.POLLERR | select.POLLNVAL):
                    break
                if flags & select.POLLIN:
                    chunk = os.read(0, 4096)
                    if not chunk:
                        break
                    pending.extend(chunk)
                    while b"\n" in pending:
                        raw_line, _, rest = pending.partition(b"\n")
                        pending = bytearray(rest)
                        text = raw_line.decode("utf-8", errors="replace").strip()
                        if not text:
                            continue
                        try:
                            msg = json.loads(text)
                        except ValueError:
                            continue
                        cmd = msg.get("cmd")
                        if cmd == "quit":
                            stop_flag.set()
                            break
                        if cmd == "vcam":
                            want = bool(msg.get("enabled"))
                            if want:
                                vcam.start()
                            else:
                                vcam.stop()
                        elif cmd == "vmic":
                            want = bool(msg.get("enabled"))
                            if want:
                                vmic.start()
                            else:
                                vmic.stop()
                        elif cmd == "session":
                            sdir = msg.get("dir", "")
                            if not isinstance(sdir, str):
                                sdir = ""
                            if sdir and not sdir.startswith("/dev/shm/phonecam-"):
                                sdir = ""
                            sw = msg.get("width", 0)
                            sh = msg.get("height", 0)
                            sw = sw if isinstance(sw, int) and not isinstance(sw, bool) else 0
                            sh = sh if isinstance(sh, int) and not isinstance(sh, bool) else 0
                            sview = msg.get("view", "embedded")
                            smic = msg.get("mic", "phone")
                            vcam.set_session(sdir, sw, sh, sview)
                            if not sdir or smic != "phone":
                                vmic.clear_buffer()
        finally:
            vcam.stop()
            vmic.stop()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
