import json
import os
from pathlib import Path
import socket
import ssl
import stat
import subprocess as sp
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

import capture
import companion as cp


def _generate_cert(directory, cn="phonecam-android"):
    directory = Path(directory)
    directory.mkdir(parents=True, exist_ok=True)
    cert = directory / "server.crt"
    key = directory / "server.key"
    sp.run(
        [
            "openssl", "req", "-x509",
            "-newkey", "ec",
            "-pkeyopt", "ec_paramgen_curve:P-256",
            "-nodes",
            "-keyout", str(key),
            "-out", str(cert),
            "-days", "365",
            "-subj", f"/CN={cn}",
        ],
        check=True, stdin=sp.DEVNULL, capture_output=True, text=True, timeout=20,
    )
    os.chmod(key, 0o600)
    os.chmod(cert, 0o600)
    pem = cert.read_text(encoding="ascii")
    fp = cp.cert_sha256_pem(pem)
    return cert, key, pem, fp


def _split_adts_frames(data):
    frames = []
    pos = 0
    total = len(data)
    while pos + 7 <= total:
        if data[pos] != 0xFF or (data[pos + 1] & 0xF0) != 0xF0:
            raise ValueError(f"Invalid ADTS syncword at {pos}")
        frame_len = ((data[pos + 3] & 0x03) << 11) | (data[pos + 4] << 3) | (data[pos + 5] >> 5)
        if frame_len < 7 or pos + frame_len > total:
            raise ValueError(f"Invalid ADTS frame length {frame_len} at {pos}")
        frames.append(data[pos:pos + frame_len])
        pos += frame_len
    return frames


def _split_h264_access_units(data):
    positions = []
    pos = 0
    n = len(data)
    while pos + 3 < n:
        idx = data.find(b"\x00\x00\x01", pos)
        if idx == -1:
            break
        start = idx - 1 if idx > 0 and data[idx - 1] == 0 else idx
        hdr = idx + 3
        positions.append((start, hdr))
        pos = idx + 3
    nals = []
    for i, (start, hdr) in enumerate(positions):
        end = positions[i + 1][0] if i + 1 < len(positions) else n
        nal = data[start:end]
        nal_type = data[hdr] & 0x1F
        nals.append((nal_type, nal))
    units = []
    prefix = bytearray()
    for nal_type, nal in nals:
        if nal_type in (6, 7, 8, 9):
            prefix.extend(nal)
        else:
            prefix.extend(nal)
            units.append(bytes(prefix))
            prefix.clear()
    if prefix:
        if units:
            units[-1] += bytes(prefix)
        else:
            units.append(bytes(prefix))
    return units


class MockPhoneServer:
    """Loopback TLS 1.3 mTLS mock Android companion server."""

    def __init__(self, cert_path, key_path, trusted_client_pems,
                 paired_fps=None, pair_code=None,
                 device_name="MockPixel", video_units=None, audio_frames=None,
                 stats_msgs=None, stall_on_start=False,
                 require_tls_client_auth=True, echo_secret_on_error=False):
        self.cert_path = Path(cert_path)
        self.key_path = Path(key_path)
        self.phone_pem = self.cert_path.read_text(encoding="ascii")
        self.phone_fp = cp.cert_sha256_pem(self.phone_pem)
        self.phone_id = self.phone_fp[:16]
        self.device_name = device_name
        self.paired_fps = set(paired_fps or [])
        self.pair_code = pair_code
        self.video_units = list(video_units or [])
        self.audio_frames = list(audio_frames or [])
        self.stats_msgs = list(stats_msgs or [])
        self.stall_on_start = stall_on_start
        self.echo_secret_on_error = echo_secret_on_error
        self.negotiated_versions = []
        self.seen_client_fps = []
        self.received_heartbeats = 0
        self.received_starts = []
        self.received_stops = 0
        self.handshake_errors = []
        self.stop_event = threading.Event()
        self._lock = threading.Lock()

        self.ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        self.ctx.minimum_version = ssl.TLSVersion.TLSv1_3
        self.ctx.load_cert_chain(str(self.cert_path), str(self.key_path))
        self.ctx.verify_mode = ssl.CERT_REQUIRED if require_tls_client_auth else ssl.CERT_OPTIONAL
        cadata = "\n".join(trusted_client_pems)
        if cadata:
            self.ctx.load_verify_locations(cadata=cadata)

        self.sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind(("127.0.0.1", 0))
        self.port = self.sock.getsockname()[1]
        self.sock.listen(8)
        self.sock.settimeout(0.2)
        self._threads = []
        self._accept_thread = threading.Thread(target=self._accept_loop, daemon=True)

    def start(self):
        self._accept_thread.start()
        return self

    def close(self):
        self.stop_event.set()
        try:
            self.sock.close()
        except OSError:
            pass
        self._accept_thread.join(timeout=2.0)
        for t in self._threads:
            t.join(timeout=2.0)

    def _accept_loop(self):
        while not self.stop_event.is_set():
            try:
                raw, _addr = self.sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            t = threading.Thread(target=self._handle_conn, args=(raw,), daemon=True)
            self._threads.append(t)
            t.start()

    def _handle_conn(self, raw):
        ssock = None
        try:
            raw.settimeout(5.0)
            ssock = self.ctx.wrap_socket(raw, server_side=True)
            with self._lock:
                self.negotiated_versions.append(ssock.version())
            peer_der = ssock.getpeercert(binary_form=True)
            client_fp = cp.cert_sha256_der(peer_der) if peer_der else None
            with self._lock:
                self.seen_client_fps.append(client_fp)

            while not self.stop_event.is_set():
                msg_type, _pts, payload = cp.recv_frame(ssock)
                if msg_type == cp.MSG_HEARTBEAT:
                    with self._lock:
                        self.received_heartbeats += 1
                    continue
                if msg_type != cp.MSG_CTRL:
                    continue
                ctrl = cp.parse_ctrl(payload)
                ctype = ctrl.get("type")

                if ctype == "pair_code":
                    code = ctrl.get("code", "")
                    if self.pair_code and cp.hmac.compare_digest(code, self.pair_code):
                        self.pair_code = None
                        self.paired_fps.add(client_fp)
                        cp.send_ctrl(ssock, {
                            "type": "pair_ok",
                            "v": 1,
                            "device_id": self.phone_id,
                            "name": self.device_name,
                            "phone_fp": self.phone_fp,
                        })
                    else:
                        msg = f"Invalid code {code}" if self.echo_secret_on_error else "Bad code"
                        cp.send_ctrl(ssock, {"type": "error", "code": "bad_code", "message": msg})
                    return

                if ctype == "hello":
                    if client_fp not in self.paired_fps:
                        cp.send_ctrl(ssock, {
                            "type": "error",
                            "code": "unpaired",
                            "message": "Laptop is not paired.",
                        })
                        return
                    cp.send_ctrl(ssock, {
                        "type": "hello_ok",
                        "v": 1,
                        "device_id": self.phone_id,
                        "name": self.device_name,
                        "capabilities": {
                            "video": ["720", "1080"],
                            "fps": 30,
                            "bitrates": [4, 8, 16],
                            "audio_hz": 48000,
                            "rotation_egl": True,
                        },
                    })
                    continue

                if ctype == "start":
                    if client_fp not in self.paired_fps:
                        cp.send_ctrl(ssock, {
                            "type": "error",
                            "code": "unpaired",
                            "message": "Laptop is not paired.",
                        })
                        return
                    with self._lock:
                        self.received_starts.append(ctrl)
                    quality = ctrl.get("quality", "720")
                    rotation = int(ctrl.get("rotation", 0))
                    w, h = cp.SHAPES[quality]
                    if rotation in (90, 270):
                        w, h = h, w
                    want_audio = bool(ctrl.get("audio", False))
                    cp.send_ctrl(ssock, {
                        "type": "started",
                        "width": w,
                        "height": h,
                        "fps": int(ctrl.get("fps", 30)),
                        "audio": want_audio,
                        "audio_hz": 48000,
                        "audio_channels": 1,
                    })
                    if self.stall_on_start:
                        # Hold open silently so client stall timeout triggers.
                        while not self.stop_event.is_set():
                            try:
                                mtype, _, _ = cp.recv_frame(ssock)
                                if mtype == cp.MSG_HEARTBEAT:
                                    with self._lock:
                                        self.received_heartbeats += 1
                            except (EOFError, OSError, ssl.SSLError, cp.CompanionError):
                                break
                        return

                    if ctrl.get("mode") == "record":
                        for idx, au in enumerate(self.video_units):
                            cp.send_frame(ssock, cp.MSG_VIDEO, au, idx * 33333)
                        if want_audio:
                            for idx, frame in enumerate(self.audio_frames):
                                cp.send_frame(ssock, cp.MSG_AUDIO, frame, idx * 21333)
                        cp.send_ctrl(ssock, {"type": "stopped", "reason": "requested"})
                    else:
                        # Preview: send frames until client sends stop.
                        ssock.settimeout(0.1)
                        for s_msg in self.stats_msgs:
                            cp.send_ctrl(ssock, s_msg)
                        idx = 0
                        while not self.stop_event.is_set():
                            if self.video_units:
                                au = self.video_units[idx % len(self.video_units)]
                                cp.send_frame(ssock, cp.MSG_VIDEO, au, idx * 33333)
                                idx += 1
                            try:
                                mtype, _, pld = cp.recv_frame(ssock)
                                if mtype == cp.MSG_HEARTBEAT:
                                    with self._lock:
                                        self.received_heartbeats += 1
                                elif mtype == cp.MSG_CTRL and cp.parse_ctrl(pld).get("type") == "stop":
                                    with self._lock:
                                        self.received_stops += 1
                                    cp.send_ctrl(ssock, {"type": "stopped", "reason": "requested"})
                                    break
                            except TimeoutError:
                                continue
                    return

                if ctype == "stop":
                    with self._lock:
                        self.received_stops += 1
                    cp.send_ctrl(ssock, {"type": "stopped", "reason": "requested"})
                    return
        except (ssl.SSLError, EOFError, OSError, cp.CompanionError) as exc:
            with self._lock:
                self.handshake_errors.append(str(exc))
        finally:
            if ssock is not None:
                try:
                    ssock.close()
                except OSError:
                    pass
            else:
                try:
                    raw.close()
                except OSError:
                    pass


class FakePartialSocket:
    """Simulates a socket returning at most 1 byte per recv_into call."""

    def __init__(self, data, truncate_at=None):
        self.data = data if truncate_at is None else data[:truncate_at]
        self.pos = 0
        self.sent = bytearray()

    def recv_into(self, view, nbytes=0):
        if self.pos >= len(self.data):
            return 0
        chunk = self.data[self.pos:self.pos + 1]
        view[0:1] = chunk
        self.pos += 1
        return 1

    def sendall(self, data):
        self.sent.extend(data)


class CompanionUnitTests(unittest.TestCase):
    def test_identity_generation_and_permissions(self):
        with tempfile.TemporaryDirectory() as tmp:
            tls_dir = Path(tmp) / "phonecam" / "tls"
            with patch.dict(os.environ, {"XDG_STATE_HOME": tmp}):
                self.assertEqual(cp.state_dir(), tls_dir)
            cert_path, key_path, fp1 = cp.ensure_identity(tls_dir)
            self.assertTrue(cp.valid_sha256(fp1))
            self.assertEqual(stat.S_IMODE(tls_dir.stat().st_mode), 0o700)
            self.assertEqual(stat.S_IMODE(cert_path.stat().st_mode), 0o600)
            self.assertEqual(stat.S_IMODE(key_path.stat().st_mode), 0o600)

            info = sp.run(
                ["openssl", "x509", "-in", str(cert_path), "-noout", "-subject", "-text"],
                check=True, capture_output=True, text=True,
            ).stdout
            self.assertIn("phonecam-laptop", info)
            self.assertIn("prime256v1", info)

            # Second call reuses existing identity.
            cert_path2, key_path2, fp2 = cp.ensure_identity(tls_dir)
            self.assertEqual((cert_path, key_path, fp1), (cert_path2, key_path2, fp2))

    def test_paired_store_roundtrip_validation_and_unpair(self):
        with tempfile.TemporaryDirectory() as tmp:
            tls_dir = Path(tmp) / "tls"
            _cert, _key, pem, fp = _generate_cert(Path(tmp) / "mock_phone")
            store = cp.PairedStore(tls_dir)
            self.assertIsNone(store.primary())

            rec = store.upsert(fp[:16], "Pixel 9", pem, fp, ip="100.64.12.34", port=42100)
            self.assertEqual(stat.S_IMODE(tls_dir.stat().st_mode), 0o700)
            self.assertEqual(stat.S_IMODE(store.path.stat().st_mode), 0o600)
            self.assertEqual(rec["last_ips"], ["100.64.12.34"])

            reloaded = cp.PairedStore(tls_dir)
            self.assertEqual(reloaded.get(fp[:16])["sha256"], fp)
            self.assertEqual(reloaded.primary()["name"], "Pixel 9")

            reloaded.record_ip(fp[:16], "192.168.43.1", 42200)
            self.assertEqual(reloaded.get(fp[:16])["last_ips"], ["192.168.43.1", "100.64.12.34"])
            self.assertEqual(reloaded.get(fp[:16])["port"], 42200)

            with self.assertRaises(cp.CompanionError):
                reloaded.upsert(fp[:16], "Bad", pem, "0" * 64, ip="192.168.1.1")
            with self.assertRaises(cp.CompanionError):
                reloaded.upsert(fp[:16], "Bad", pem, "NOT_HEX", ip="192.168.1.1")
            with self.assertRaises(cp.CompanionError):
                reloaded.upsert("../bad", "Bad", pem, fp, ip="192.168.1.1")
            with self.assertRaises(cp.CompanionError):
                reloaded.upsert(fp[:16], "Bad", pem, fp, ip="999.1.1.1")
            with self.assertRaises(cp.CompanionError):
                reloaded.upsert(fp[:16], "Bad", pem, fp, ip="192.168.1.1", port=0)

            self.assertTrue(cp.unpair(reloaded))
            self.assertFalse(cp.unpair(reloaded))
            self.assertIsNone(cp.PairedStore(tls_dir).primary())

    def test_discovery_parsers_and_candidate_ordering(self):
        route_out = (
            "default via 192.0.2.1 dev wlo1 proto dhcp src 192.0.2.10 metric 600\n"
            "default via 192.168.43.1 dev wlan0 metric 700\n"
        )
        self.assertEqual(cp.parse_default_gateway(route_out), "192.0.2.1")
        self.assertIsNone(cp.parse_default_gateway("10.0.0.0/8 dev eth0\n"))
        self.assertIsNone(cp.parse_default_gateway("default via 999.0.0.1 dev eth0\n"))

        avahi_out = "\n".join([
            "+;wlo1;IPv4;Pixel\\0329;_phonecam._tcp;local",
            "=;wlo1;IPv6;Pixel\\0329;_phonecam._tcp;local;pixel.local;fe80::1;42100;\"v=1\"",
            "=;wlo1;IPv4;Pixel\\0329;_phonecam._tcp;local;pixel.local;192.168.1.44;42100;\"v=1\"",
            "=;wlo1;IPv4;Pixel\\0329;_phonecam._tcp;local;pixel.local;192.168.1.44;42100;\"v=1\"",
            "=;wlo1;IPv4;TailPhone;_phonecam._tcp;local;tail.local;100.70.5.9;42105;\"v=1\"",
            "=;wlo1;IPv4;BadPort;_phonecam._tcp;local;bad.local;192.168.1.50;042100;\"v=1\"",
            "=;wlo1;IPv4;OtherSvc;_http._tcp;local;web.local;192.168.1.60;80;\"\"",
        ])
        parsed = cp.parse_avahi_output(avahi_out)
        self.assertEqual(parsed, [
            {"name": "Pixel 9", "host": "pixel.local", "ip": "192.168.1.44", "port": 42100},
            {"name": "TailPhone", "host": "tail.local", "ip": "100.70.5.9", "port": 42105},
        ])

        with tempfile.TemporaryDirectory() as tmp:
            tls_dir = Path(tmp) / "tls"
            _c, _k, pem, fp = _generate_cert(Path(tmp) / "phone")
            store = cp.PairedStore(tls_dir)
            store.upsert(fp[:16], "Phone", pem, fp, ip="100.80.1.2", port=42100)
            store.record_ip(fp[:16], "192.168.1.44", 42100)  # duplicates mdns

            cands = cp.candidate_endpoints(
                store,
                explicit="10.0.0.5:42999",
                gateway="192.0.2.1",
                mdns=parsed,
            )
            self.assertEqual(cands, [
                ("10.0.0.5", 42999, "explicit"),
                ("192.0.2.1", 42100, "gateway"),
                ("192.168.1.44", 42100, "mdns"),
                ("100.70.5.9", 42105, "mdns"),
                ("100.80.1.2", 42100, "cached"),
            ])
            # Explicit endpoint with unset discovery must short-circuit without calling gateway/mDNS.
            with patch.object(cp, "default_gateway", side_effect=AssertionError("must skip gateway")):
                with patch.object(cp, "mdns_discover", side_effect=AssertionError("must skip mdns")):
                    self.assertEqual(
                        cp.candidate_endpoints(store, explicit="10.0.0.5:42999"),
                        [("10.0.0.5", 42999, "explicit")],
                    )
            with self.assertRaises(cp.CompanionError):
                cp.candidate_endpoints(store, explicit="bad:99999", gateway=None, mdns=[])

    def test_ts_muxer_preserves_video_gap_and_recovery_metadata(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            rec = folder / "Recovery-20261229-000000-gap"
            rec.mkdir()
            raw_hevc = rec / "raw.hevc"
            ts_path = rec / "video.ts"
            audio_path = rec / "mic.wav"
            base = ["ffmpeg", "-nostdin", "-loglevel", "error", "-f", "lavfi", "-i"]
            sp.run(base + [
                "testsrc2=size=160x90:rate=30:duration=2", "-c:v", "libx265",
                "-preset", "ultrafast", "-x265-params", "bframes=0:pools=1:log-level=error",
                "-f", "hevc", str(raw_hevc),
            ], check=True)
            sp.run(base + ["sine=duration=3", "-ar", "48000", str(audio_path)], check=True)
            data = raw_hevc.read_bytes()
            sizes = [
                int(line) for line in sp.check_output([
                    "ffprobe", "-v", "error", "-f", "hevc", "-select_streams", "v",
                    "-show_entries", "packet=size", "-of", "csv=p=0", str(raw_hevc),
                ], text=True).splitlines() if line.strip()
            ]
            units = []
            offset = 0
            for sz in sizes:
                units.append(data[offset:offset + sz])
                offset += sz
            self.assertEqual(len(units), 60)
            with ts_path.open("wb") as f:
                mux = cp._TsMuxer(f, codec="hevc")
                for i, au in enumerate(units):
                    # Inject a 1-second gap between frame 29 and frame 30.
                    pts_us = (i * 33333) + (1_000_000 if i >= 30 else 0)
                    mux.write(au, pts_us, is_key=cp.is_hevc_keyframe(au))
                video_duration = mux.pts_90k / 90000.0 + 1.0 / 30.0
                frame_count = mux.frame_count
            cp._write_recovery_metadata(rec, {"codec": "hevc", "video_file": "video.ts", "video_frames": frame_count})
            listed = cp.list_recovery_folders(folder)
            self.assertEqual(len(listed), 1)
            self.assertEqual(listed[0]["meta"]["codec"], "hevc")
            out = cp._finalize_video_mp4(
                folder, ts_path, None, audio_path, 30, 3.5,
                align_audio=True, video_frames=frame_count, video_duration=video_duration, codec="hevc",
            )
            pts_lines = sp.check_output([
                "ffprobe", "-v", "error", "-select_streams", "v", "-show_entries",
                "packet=pts_time", "-of", "csv=p=0", str(out),
            ], text=True).splitlines()
            gap = float(pts_lines[30]) - float(pts_lines[29])
            self.assertAlmostEqual(gap, 1.033, delta=0.02)

    def test_ts_muxer_zero_cumulative_drift_30min_2997fps(self):
        import io
        # 54,000 frames at 29.97 fps (30000/1001) = ~30 minutes of recording.
        sink = io.BytesIO()
        mux = cp._TsMuxer(sink, codec="h264")
        frame_us = 1_000_000.0 * 1001.0 / 30_000.0
        au = b"\x00\x00\x00\x01\x65\x88"  # minimal IDR marker
        # Test start, middle, and end timestamps without writing 54k full payloads in RAM.
        for i in range(0, 54_000, 1):
            if i % 600 == 0 or i == 53_999:
                mux.write(au, int(round(i * frame_us)), is_key=(i == 0))
        expected_end_90k = int(round((53_999 * frame_us) * 90.0 / 1000.0))
        self.assertLessEqual(abs(mux.pts_90k - expected_end_90k), 1)

    def test_audio_gap_writer_preserves_timeline_and_decodes_cleanly(self):
        with tempfile.TemporaryDirectory() as tmp:
            t = Path(tmp)
            src_aac = t / "src.aac"
            gapped_aac = t / "gapped.aac"
            sp.run([
                "ffmpeg", "-nostdin", "-loglevel", "error", "-y",
                "-f", "lavfi", "-i", "sine=frequency=440:duration=1",
                "-ar", "48000", "-ac", "1", "-c:a", "aac", "-b:a", "128k",
                "-f", "adts", str(src_aac),
            ], check=True)
            frames = _split_adts_frames(src_aac.read_bytes())
            self.assertGreater(len(frames), 40)
            frame_us = 1024 * 1_000_000.0 / 48_000.0
            half = len(frames) // 2
            with gapped_aac.open("wb") as f:
                writer = cp._AudioGapWriter(f)
                for idx, fr in enumerate(frames):
                    pts_us = int(round(idx * frame_us)) + (1_000_000 if idx >= half else 0)
                    writer.write(fr, pts_us)
            self.assertGreaterEqual(writer.inserted_silence_frames, 45)
            self.assertAlmostEqual(writer.inserted_silence_ms, 1000, delta=25)
            # Confirm FFmpeg decodes the stitched ADTS stream to the exact sample count
            # (raw ADTS header duration is only a bitrate estimate, so verify decoded PCM).
            pcm = sp.check_output([
                "ffmpeg", "-nostdin", "-loglevel", "error", "-i", str(gapped_aac),
                "-f", "s16le", "-ar", "48000", "-ac", "1", "pipe:1",
            ])
            decoded_samples = len(pcm) // 2
            self.assertEqual(decoded_samples, writer.written_frames * 1024)
            decoded_sec = decoded_samples / 48_000.0
            self.assertAlmostEqual(decoded_sec, 2.0, delta=0.05)

    def test_cli_recover_and_discard_and_keep_on_failure(self):
        script = str(Path(__file__).resolve().parent / "companion.py")
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            rec = folder / "Recovery-20261229-010203-abc"
            rec.mkdir()
            raw_hevc = rec / "raw.hevc"
            ts_path = rec / "video.ts"
            aac_path = rec / "audio.aac"
            base = ["ffmpeg", "-nostdin", "-loglevel", "error", "-f", "lavfi", "-i"]
            sp.run(base + [
                "testsrc2=size=160x90:rate=30:duration=1", "-c:v", "libx265",
                "-preset", "ultrafast", "-x265-params", "bframes=0:pools=1:log-level=error",
                "-f", "hevc", str(raw_hevc),
            ], check=True)
            sp.run(base + [
                "sine=duration=1", "-ar", "48000", "-ac", "1", "-c:a", "aac",
                "-f", "adts", str(aac_path),
            ], check=True)
            data = raw_hevc.read_bytes()
            sizes = [
                int(line) for line in sp.check_output([
                    "ffprobe", "-v", "error", "-f", "hevc", "-select_streams", "v",
                    "-show_entries", "packet=size", "-of", "csv=p=0", str(raw_hevc),
                ], text=True).splitlines() if line.strip()
            ]
            with ts_path.open("wb") as f:
                mux = cp._TsMuxer(f, codec="hevc")
                off = 0
                for i, sz in enumerate(sizes):
                    au = data[off:off + sz]
                    off += sz
                    mux.write(au, i * 33333, is_key=cp.is_hevc_keyframe(au))
                dur = mux.pts_90k / 90000.0 + 1.0 / 30.0
                fc = mux.frame_count
            raw_hevc.unlink()
            cp._write_recovery_metadata(rec, {
                "codec": "hevc", "video_file": "video.ts", "audio_file": "audio.aac",
                "width": 160, "height": 90, "fps": 30, "video_frames": fc,
                "video_duration": dur, "av_offset_ms": 0,
            })

            # Recovery list finds the interrupted take.
            listed = sp.run([sys.executable, "-B", script, "recovery", "--output-dir", str(folder)],
                            check=True, capture_output=True, text=True)
            self.assertEqual(len(json.loads(listed.stdout)["folders"]), 1)

            # Successful recover writes MP4 and removes Recovery-* only after validation.
            ok = sp.run([sys.executable, "-B", script, "recover", str(rec)],
                        check=True, capture_output=True, text=True)
            self.assertTrue(ok.stdout.startswith("partial PhoneCam-"), ok.stdout)
            self.assertFalse(rec.exists())
            mp4s = list(folder.glob("PhoneCam-*.mp4"))
            self.assertEqual(len(mp4s), 1)
            tracks, out_dur = capture.probe(mp4s[0])
            self.assertEqual(set(tracks), {"audio", "video"})
            self.assertAlmostEqual(out_dur, 1.0, delta=0.2)

            # Corrupt recovery folder fails loudly AND retains source files untouched.
            bad = folder / "Recovery-20261229-010204-bad"
            bad.mkdir()
            (bad / "video.ts").write_bytes(b"corrupt")
            (bad / "audio.aac").write_bytes(b"corrupt")
            fail = sp.run([sys.executable, "-B", script, "recover", str(bad)],
                          capture_output=True, text=True)
            self.assertEqual(fail.returncode, 1)
            self.assertTrue((bad / "video.ts").exists())

            # --discard removes the folder cleanly.
            disc = sp.run([sys.executable, "-B", script, "recover", "--discard", str(bad)],
                          check=True, capture_output=True, text=True)
            self.assertTrue(disc.stdout.startswith("discarded "))
            self.assertFalse(bad.exists())

    def test_frame_codec_partial_and_rejections(self):
        sock = FakePartialSocket(b"")
        cp.send_frame(sock, cp.MSG_CTRL, b'{"type":"hello"}', 0)
        cp.send_frame(sock, cp.MSG_VIDEO, b"\x00\x00\x00\x01" + b"x" * 70000, 123456)
        cp.send_frame(sock, cp.MSG_HEARTBEAT, b"", 0)

        reader = FakePartialSocket(bytes(sock.sent))
        self.assertEqual(cp.recv_frame(reader), (cp.MSG_CTRL, 0, b'{"type":"hello"}'))
        mtype, pts, payload = cp.recv_frame(reader)
        self.assertEqual((mtype, pts, len(payload)), (cp.MSG_VIDEO, 123456, 70004))
        self.assertEqual(cp.recv_frame(reader), (cp.MSG_HEARTBEAT, 0, b""))
        with self.assertRaises(EOFError):
            cp.recv_frame(reader)

        # Truncated frame
        truncated = FakePartialSocket(bytes(sock.sent), truncate_at=7)
        with self.assertRaises(EOFError):
            cp.recv_frame(truncated)

        # Max payload rejection without reading/allocating body
        oversized_hdr = cp.FRAME_HEADER.pack(cp.MSG_VIDEO, cp.MAX_PAYLOAD + 1, 0)
        with self.assertRaises(cp.CompanionError):
            cp.recv_frame(FakePartialSocket(oversized_hdr))
        with self.assertRaises(cp.CompanionError):
            cp.send_frame(FakePartialSocket(b""), cp.MSG_VIDEO, b"a" * (cp.MAX_PAYLOAD + 1))

        # Unknown type rejection
        bad_type_hdr = cp.FRAME_HEADER.pack(99, 0, 0)
        with self.assertRaises(cp.CompanionError):
            cp.recv_frame(FakePartialSocket(bad_type_hdr))
        with self.assertRaises(cp.CompanionError):
            cp.send_frame(FakePartialSocket(b""), 99, b"")

        # Non-empty heartbeat rejection
        bad_hb_hdr = cp.FRAME_HEADER.pack(cp.MSG_HEARTBEAT, 2, 0) + b"hi"
        with self.assertRaises(cp.CompanionError):
            cp.recv_frame(FakePartialSocket(bad_hb_hdr))
        with self.assertRaises(cp.CompanionError):
            cp.send_frame(FakePartialSocket(b""), cp.MSG_HEARTBEAT, b"hi")

    def test_is_h264_keyframe(self):
        # 4-byte and 3-byte start codes for IDR (5) and SPS (7)
        self.assertTrue(cp.is_h264_keyframe(b"\x00\x00\x00\x01\x65\x88\x84"))
        self.assertTrue(cp.is_h264_keyframe(b"\x00\x00\x01\x65\x88\x84"))
        self.assertTrue(cp.is_h264_keyframe(b"\x00\x00\x00\x01\x67\x42\xe0\x1f"))
        self.assertTrue(cp.is_h264_keyframe(b"\x00\x00\x01\x67\x42\xe0\x1f"))
        # AUD/SEI preceding IDR or SPS
        self.assertTrue(cp.is_h264_keyframe(
            b"\x00\x00\x00\x01\x09\xf0\x00\x00\x01\x06\x05\x00\x00\x01\x65\x88"
        ))
        self.assertTrue(cp.is_h264_keyframe(memoryview(b"\x00\x00\x01\x65\x00")))

        # Non-keyframes: P-frame (1), SEI (6), PPS-only (8), empty/truncated/garbage
        self.assertFalse(cp.is_h264_keyframe(b"\x00\x00\x00\x01\x41\x9a\x24"))
        self.assertFalse(cp.is_h264_keyframe(b"\x00\x00\x01\x41\x9a\x24"))
        self.assertFalse(cp.is_h264_keyframe(b"\x00\x00\x00\x01\x06\x05\x00"))
        self.assertFalse(cp.is_h264_keyframe(b"\x00\x00\x00\x01\x68\xce\x3c"))
        self.assertFalse(cp.is_h264_keyframe(b""))
        self.assertFalse(cp.is_h264_keyframe(b"\x00\x00\x00\x01"))
        self.assertFalse(cp.is_h264_keyframe(b"\x65\x88\x84"))

    def test_preview_video_feeder_keyframe_aligned_drop(self):
        class BlockedStream:
            def __init__(self):
                self.started = threading.Event()
                self.unblock = threading.Event()
                self.written = []
                self.closed = False

            def write(self, data):
                self.written.append(data)
                if len(self.written) == 1:
                    self.started.set()
                    self.unblock.wait(timeout=3.0)

            def flush(self):
                pass

            def close(self):
                self.closed = True

        idr1 = b"\x00\x00\x00\x01\x65IDR1"
        p1 = b"\x00\x00\x00\x01\x41P1"
        p2 = b"\x00\x00\x00\x01\x41P2"
        p3 = b"\x00\x00\x00\x01\x41P3"
        p4 = b"\x00\x00\x00\x01\x41P4"
        idr2 = b"\x00\x00\x01\x65IDR2"
        p5 = b"\x00\x00\x01\x41P5"

        stream = BlockedStream()
        feeder = cp._PreviewVideoFeeder(stream, maxsize=2)
        try:
            # First frame pops immediately into writer thread and blocks in write()
            self.assertTrue(feeder.put(idr1))
            self.assertTrue(stream.started.wait(timeout=2.0))

            # Fill bounded queue of size 2
            self.assertTrue(feeder.put(p1))
            self.assertTrue(feeder.put(p2))

            # Next P-frame overflows -> enters drop_until_keyframe state
            self.assertFalse(feeder.put(p3))
            self.assertTrue(feeder.waiting_for_keyframe)

            # Unblock writer so queue drains, but subsequent P-frame must STILL drop
            stream.unblock.set()
            deadline = time.monotonic() + 2.0
            while len(stream.written) < 3 and time.monotonic() < deadline:
                time.sleep(0.01)
            self.assertEqual(stream.written, [idr1, p1, p2])

            self.assertFalse(feeder.put(p4))
            self.assertTrue(feeder.waiting_for_keyframe)

            # IDR resumes feeding cleanly and clears waiting_for_keyframe
            self.assertTrue(feeder.put(idr2))
            self.assertFalse(feeder.waiting_for_keyframe)
            self.assertTrue(feeder.put(p5))
        finally:
            feeder.close(timeout=2.0)

        self.assertEqual(stream.written, [idr1, p1, p2, idr2, p5])
        self.assertEqual(feeder.dropped_frames, 2)
        self.assertTrue(stream.closed)

    def test_preview_reader_atomic_frame_and_frame_seq(self):
        import io
        frame_bytes = 16
        frames = [b"A" * frame_bytes, b"B" * frame_bytes, b"C" * frame_bytes]
        with tempfile.TemporaryDirectory() as tmp:
            shm_dir = Path(tmp)
            stop_flag = threading.Event()
            # Test sequential publication without rate-drop (max_fps=None)
            cp._preview_reader(
                io.BytesIO(b"".join(frames)), frame_bytes, shm_dir, stop_flag, max_fps=None,
            )
            self.assertEqual((shm_dir / "frame").read_bytes(), frames[-1])
            self.assertEqual((shm_dir / "frame_seq").read_bytes(), b"3")
            self.assertFalse((shm_dir / "frame.tmp").exists())
            self.assertFalse((shm_dir / "frame_seq.tmp").exists())

            # Test rate-limiting caps burst writes while draining stdout
            shm_dir2 = Path(tmp) / "rate"
            shm_dir2.mkdir()
            cp._preview_reader(
                io.BytesIO(b"".join(frames)), frame_bytes, shm_dir2, stop_flag, max_fps=30.0,
            )
            self.assertEqual((shm_dir2 / "frame").read_bytes(), frames[0])
            self.assertEqual((shm_dir2 / "frame_seq").read_bytes(), b"1")

            # Verify frame_seq is written AFTER frame replacement
            order = []
            orig_publish = cp._publish_atomic
            def spy_publish(sdir, name, data):
                order.append((name, bytes(data)))
                return orig_publish(sdir, name, data)

            shm_dir3 = Path(tmp) / "order"
            shm_dir3.mkdir()
            with patch.object(cp, "_publish_atomic", side_effect=spy_publish):
                cp._preview_reader(
                    io.BytesIO(frames[0] + frames[1]), frame_bytes, shm_dir3, stop_flag, max_fps=None,
                )
            self.assertEqual(
                order,
                [
                    ("frame", frames[0]),
                    ("frame_seq", b"1"),
                    ("frame", frames[1]),
                    ("frame_seq", b"2"),
                ],
            )

    def test_low_latency_media_cmd_builders(self):
        preview_cmd = cp.build_preview_ffmpeg_cmd()
        self.assertEqual(preview_cmd[0], "ffmpeg")
        self.assertIn("-flags", preview_cmd)
        self.assertEqual(preview_cmd[preview_cmd.index("-flags") + 1], "low_delay")
        self.assertEqual(preview_cmd[preview_cmd.index("-probesize") + 1], "32768")
        self.assertEqual(preview_cmd[preview_cmd.index("-analyzeduration") + 1], "0")
        self.assertEqual(preview_cmd[preview_cmd.index("-avioflags") + 1], "direct")
        self.assertEqual(preview_cmd[preview_cmd.index("-fps_mode") + 1], "passthrough")
        self.assertNotIn("-vf", preview_cmd)

        ffplay_cmd = cp.build_separate_ffplay_cmd(title="TestTitle")
        self.assertEqual(ffplay_cmd[0], "ffplay")
        self.assertEqual(ffplay_cmd[ffplay_cmd.index("-probesize") + 1], "131072")
        self.assertEqual(ffplay_cmd[ffplay_cmd.index("-analyzeduration") + 1], "0")
        self.assertEqual(ffplay_cmd[ffplay_cmd.index("-flags") + 1], "low_delay")
        self.assertIn("-framedrop", ffplay_cmd)
        self.assertEqual(ffplay_cmd[ffplay_cmd.index("-sync") + 1], "ext")
        self.assertEqual(ffplay_cmd[ffplay_cmd.index("-window_title") + 1], "TestTitle")

        audio_cmd = cp.build_audio_decode_cmd()
        self.assertEqual(audio_cmd[0], "ffmpeg")
        self.assertEqual(audio_cmd[audio_cmd.index("-flags") + 1], "low_delay")
        self.assertEqual(audio_cmd[audio_cmd.index("-analyzeduration") + 1], "0")
        self.assertEqual(audio_cmd[audio_cmd.index("-f") + 1], "aac")

        pacat_cmd = cp.build_pacat_cmd()
        self.assertEqual(pacat_cmd[0], "pacat")
        self.assertIn("--latency-msec=25", pacat_cmd)

    def test_send_control_cmd_and_stats_parsing(self):
        sock = FakePartialSocket(b"")
        cp.send_control_cmd(sock, "set_zoom", ratio=2.5)
        cp.send_control_cmd(sock, "set_torch", enabled=True)
        cp.send_control_cmd(sock, "set_exposure", ev=-3)
        cp.send_control_cmd(sock, "set_mirror", enabled=False)
        cp.send_control_cmd(sock, "set_lock", locked=True)
        cp.send_control_cmd(sock, "request_keyframe")

        reader = FakePartialSocket(bytes(sock.sent))
        received = []
        for _ in range(6):
            mtype, _pts, pld = cp.recv_frame(reader)
            self.assertEqual(mtype, cp.MSG_CTRL)
            received.append(cp.parse_ctrl(pld))
        self.assertEqual(received, [
            {"type": "set_zoom", "ratio": 2.5},
            {"type": "set_torch", "enabled": True},
            {"type": "set_exposure", "ev": -3},
            {"type": "set_mirror", "enabled": False},
            {"type": "set_lock", "locked": True},
            {"type": "request_keyframe"},
        ])

        invalid_calls = [
            (None, "request_keyframe", {}),
            (sock, "bogus", {}),
            (sock, "set_zoom", {}),
            (sock, "set_zoom", {"ratio": 0.1}),
            (sock, "set_zoom", {"ratio": True}),
            (sock, "set_zoom", {"ratio": float("nan")}),
            (sock, "set_zoom", {"ratio": 2.0, "extra": 1}),
            (sock, "set_torch", {"enabled": 1}),
            (sock, "set_exposure", {"ev": 1.5}),
            (sock, "set_exposure", {"ev": 99}),
            (sock, "set_mirror", {"enabled": "yes"}),
            (sock, "set_lock", {"locked": 0}),
            (sock, "request_keyframe", {"force": True}),
        ]
        for target_sock, cmd_type, kwargs in invalid_calls:
            with self.assertRaises(cp.CompanionError):
                cp.send_control_cmd(target_sock, cmd_type, **kwargs)

        self.assertEqual(
            cp._parse_stats_ctrl({
                "type": "stats",
                "fps": 29.97,
                "dropped": 2,
                "battery": 84,
                "temp_c": 36.4,
                "rtt_ms": 19,
                "ignored": "x",
            }),
            {"fps": 29.97, "dropped": 2, "battery": 84.0, "temp_c": 36.4, "rtt_ms": 19},
        )
        self.assertEqual(
            cp._parse_stats_ctrl({
                "type": "stats",
                "fps": -1,
                "dropped": True,
                "battery": 150,
                "temp_c": float("inf"),
                "rtt_ms": True,
            }),
            {},
        )


class CompanionLoopbackTLSTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls._media_tmp = tempfile.TemporaryDirectory()
        base = Path(cls._media_tmp.name)
        cls.h264_land = base / "land.h264"
        cls.h264_port = base / "port.h264"
        cls.aac_path = base / "tone.aac"

        sp.run(
            [
                "ffmpeg", "-v", "error", "-f", "lavfi",
                "-i", "testsrc2=size=1280x720:rate=30:duration=1",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-g", "15", "-keyint_min", "15", "-bf", "0", "-f", "h264",
                str(cls.h264_land),
            ],
            check=True, stdin=sp.DEVNULL, capture_output=True, text=True, timeout=30,
        )
        sp.run(
            [
                "ffmpeg", "-v", "error", "-f", "lavfi",
                "-i", "testsrc2=size=720x1280:rate=30:duration=1",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-g", "15", "-keyint_min", "15", "-bf", "0", "-f", "h264",
                str(cls.h264_port),
            ],
            check=True, stdin=sp.DEVNULL, capture_output=True, text=True, timeout=30,
        )
        sp.run(
            [
                "ffmpeg", "-v", "error", "-f", "lavfi",
                "-i", "sine=frequency=440:sample_rate=48000:duration=1.0",
                "-ac", "1", "-ar", "48000", "-c:a", "aac", "-b:a", "128k", "-f", "adts",
                str(cls.aac_path),
            ],
            check=True, stdin=sp.DEVNULL, capture_output=True, text=True, timeout=30,
        )
        cls.video_units_land = _split_h264_access_units(cls.h264_land.read_bytes())
        cls.video_units_port = _split_h264_access_units(cls.h264_port.read_bytes())
        cls.audio_frames = _split_adts_frames(cls.aac_path.read_bytes())

    @classmethod
    def tearDownClass(cls):
        cls._media_tmp.cleanup()

    def _make_identities(self, root):
        laptop_tls = Path(root) / "laptop_tls"
        laptop_crt, _laptop_key, laptop_fp = cp.ensure_identity(laptop_tls)
        laptop_pem = laptop_crt.read_text(encoding="ascii")

        other_tls = Path(root) / "other_tls"
        other_crt, _other_key, other_fp = cp.ensure_identity(other_tls)
        other_pem = other_crt.read_text(encoding="ascii")

        phone_crt, phone_key, phone_pem, phone_fp = _generate_cert(Path(root) / "phone")
        impostor_crt, impostor_key, _imp_pem, _imp_fp = _generate_cert(Path(root) / "impostor")
        return {
            "laptop_tls": laptop_tls, "laptop_pem": laptop_pem, "laptop_fp": laptop_fp,
            "other_tls": other_tls, "other_pem": other_pem, "other_fp": other_fp,
            "phone_crt": phone_crt, "phone_key": phone_key, "phone_pem": phone_pem, "phone_fp": phone_fp,
            "impostor_crt": impostor_crt, "impostor_key": impostor_key,
        }

    def test_code_pairing_wrong_code_and_no_leak(self):
        with tempfile.TemporaryDirectory() as tmp:
            ids = self._make_identities(tmp)
            store = cp.PairedStore(ids["laptop_tls"])
            good_code = "482917"
            wrong_code = "111222"

            server = MockPhoneServer(
                ids["phone_crt"], ids["phone_key"],
                trusted_client_pems=[ids["laptop_pem"]],
                pair_code=good_code,
                echo_secret_on_error=True,
            ).start()
            try:
                with self.assertRaises(cp.CompanionError) as ctx:
                    cp.pair_with_phone(ids["laptop_tls"], store, "127.0.0.1", server.port,
                                       code=wrong_code, timeout=5.0)
                self.assertNotIn(wrong_code, str(ctx.exception))
                self.assertIsNone(store.primary())

                rec = cp.pair_with_phone(ids["laptop_tls"], store, "127.0.0.1", server.port,
                                         code=good_code, timeout=5.0)
                self.assertEqual(rec["sha256"], ids["phone_fp"])
                self.assertIn("TLSv1.3", server.negotiated_versions)
            finally:
                server.close()

    def test_connect_paired_ip_change_impostor_and_unpaired_client(self):
        with tempfile.TemporaryDirectory() as tmp:
            ids = self._make_identities(tmp)
            store = cp.PairedStore(ids["laptop_tls"])
            # Pair initially with a different IP and port than the server runs on.
            store.upsert(ids["phone_fp"][:16], "MockPixel", ids["phone_pem"],
                         ids["phone_fp"], ip="10.99.99.99", port=42100)

            real_server = MockPhoneServer(
                ids["phone_crt"], ids["phone_key"],
                trusted_client_pems=[ids["laptop_pem"]],
                paired_fps=[ids["laptop_fp"]],
            ).start()
            impostor = MockPhoneServer(
                ids["impostor_crt"], ids["impostor_key"],
                trusted_client_pems=[ids["laptop_pem"]],
                paired_fps=[ids["laptop_fp"]],
            ).start()
            try:
                # Reconnect on localhost:port (different host/port from saved 10.99.99.99:42100)
                ssock, updated, hello_ok = cp.connect_paired(
                    ids["laptop_tls"], store, "localhost", real_server.port, timeout=5.0,
                )
                try:
                    self.assertEqual(ssock.version(), "TLSv1.3")
                    self.assertEqual(ssock.getsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY), 1)
                    self.assertEqual(hello_ok["type"], "hello_ok")
                    self.assertEqual(updated["last_ips"][0], "localhost")
                    self.assertEqual(updated["port"], real_server.port)
                finally:
                    ssock.close()

                # Client rejects impostor server cert
                with self.assertRaises(cp.CompanionError):
                    cp.connect_paired(ids["laptop_tls"], store, "127.0.0.1", impostor.port,
                                      timeout=5.0)

                # Server rejects unpaired client cert at TLS layer
                other_store = cp.PairedStore(ids["other_tls"])
                other_store.upsert(ids["phone_fp"][:16], "MockPixel", ids["phone_pem"],
                                   ids["phone_fp"], ip="127.0.0.1", port=real_server.port)
                with self.assertRaises(cp.CompanionError):
                    cp.connect_paired(ids["other_tls"], other_store, "127.0.0.1",
                                      real_server.port, timeout=5.0)
            finally:
                real_server.close()
                impostor.close()

            # Server also rejects unpaired client cert at app layer (OpenSSL's
            # X509_STORE cannot hold two self-signed certs with identical CN,
            # so admit only other_pem at TLS layer while omitting its pin).
            app_server = MockPhoneServer(
                ids["phone_crt"], ids["phone_key"],
                trusted_client_pems=[ids["other_pem"]],
                paired_fps=[ids["laptop_fp"]],
            ).start()
            try:
                with self.assertRaisesRegex(cp.CompanionError, "not paired"):
                    cp.connect_paired(ids["other_tls"], other_store, "127.0.0.1",
                                      app_server.port, timeout=5.0)
            finally:
                app_server.close()

    def test_record_session_landscape_and_portrait_mp4(self):
        with tempfile.TemporaryDirectory() as tmp:
            ids = self._make_identities(tmp)
            store = cp.PairedStore(ids["laptop_tls"])
            store.upsert(ids["phone_fp"][:16], "MockPixel", ids["phone_pem"],
                         ids["phone_fp"], ip="127.0.0.1", port=42100)
            out_dir = Path(tmp) / "Videos"
            shm_dir = Path(tmp) / "shm"
            shm_dir.mkdir()

            for rotation, units, expected_wh in (
                ("0", self.video_units_land, (1280, 720)),
                ("90", self.video_units_port, (720, 1280)),
            ):
                events = []
                server = MockPhoneServer(
                    ids["phone_crt"], ids["phone_key"],
                    trusted_client_pems=[ids["laptop_pem"]],
                    paired_fps=[ids["laptop_fp"]],
                    video_units=units,
                    audio_frames=self.audio_frames,
                ).start()
                try:
                    result = cp.run_session(
                        "record", lens="back", rotation=rotation, mic="phone",
                        quality="720", bitrate="4", view="embedded", monitor="meter",
                        endpoint=f"127.0.0.1:{server.port}",
                        session_dir=shm_dir, tls_dir=ids["laptop_tls"], store=store,
                        on_report=events.append, output_dir=out_dir,
                    )
                    final = result["final"]
                    self.assertTrue(final.is_file())
                    tracks, duration = capture.probe(final)
                    self.assertEqual(set(tracks), {"audio", "video"})
                    self.assertEqual((tracks["video"]["width"], tracks["video"]["height"]), expected_wh)
                    self.assertAlmostEqual(duration, 1.0, delta=0.2)
                    self.assertTrue(any(e.startswith("saved PhoneCam-") for e in events), events)
                    self.assertEqual(list(out_dir.glob("Recovery-*")), [])
                    self.assertGreater(result["video_frames"], 0)
                    self.assertGreater(result["audio_frames"], 0)
                finally:
                    server.close()

    def test_webrtc_binary_present_and_opus_mkv_finalizes_mp4(self):
        webrtc_bin = cp.find_webrtc_bin()
        self.assertIsNotNone(webrtc_bin, "native/phonecam-webrtc should be built")
        with tempfile.TemporaryDirectory() as tmp:
            out_dir = Path(tmp) / "Videos"
            rec_dir = out_dir / "Recovery-20261227-160000-rtctest"
            rec_dir.mkdir(parents=True)
            h264_path = rec_dir / "video.h264"
            opus_path = rec_dir / "audio.opus.ogg"
            raw_mkv = rec_dir / "camera.mkv"
            sp.run([
                "ffmpeg", "-nostdin", "-loglevel", "error", "-y",
                "-f", "lavfi", "-i", "testsrc=size=1280x720:rate=30", "-t", "1",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-g", "30", "-f", "h264", str(h264_path),
            ], check=True)
            sp.run([
                "ffmpeg", "-nostdin", "-loglevel", "error", "-y",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000", "-t", "1",
                "-c:a", "libopus", "-b:a", "64k", "-ac", "1",
                "-f", "ogg", str(opus_path),
            ], check=True)
            cp._mux_recording(h264_path, opus_path, raw_mkv, 30.0, av_offset_ms=650, align_audio=True)
            final = cp._finalize_with_capture(out_dir, raw_mkv, None, "0", 1.2, "720")
            self.assertTrue(final.is_file())
            tracks, duration = capture.probe(final)
            self.assertEqual(set(tracks), {"audio", "video"})
            self.assertEqual((tracks["video"]["width"], tracks["video"]["height"]), (1280, 720))
            self.assertAlmostEqual(float(tracks["audio"]["start_time"]), 0.0, delta=0.05)
            self.assertAlmostEqual(float(tracks["audio"]["duration"]), float(tracks["video"]["duration"]), delta=0.05)
            self.assertAlmostEqual(duration, 1.0, delta=0.25)

    def test_hevc_direct_mp4_hvc1_finalize(self):
        with tempfile.TemporaryDirectory() as tmp:
            out_dir = Path(tmp) / "Videos"
            rec_dir = out_dir / "Recovery-20261227-162000-hevctest"
            rec_dir.mkdir(parents=True)
            hevc_path = rec_dir / "video.hevc"
            opus_path = rec_dir / "audio.opus.ogg"
            sp.run([
                "ffmpeg", "-nostdin", "-loglevel", "error", "-y",
                "-f", "lavfi", "-i", "testsrc=size=1280x720:rate=30", "-t", "1",
                "-c:v", "libx265", "-preset", "ultrafast",
                "-x265-params", "log-level=error:keyint=30:repeat-headers=1",
                "-pix_fmt", "yuv420p", "-f", "hevc", str(hevc_path),
            ], check=True)
            sp.run([
                "ffmpeg", "-nostdin", "-loglevel", "error", "-y",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000", "-t", "1",
                "-c:a", "libopus", "-b:a", "64k", "-ac", "1",
                "-f", "ogg", str(opus_path),
            ], check=True)
            final = cp._finalize_video_mp4(
                out_dir, hevc_path, opus_path, None, 30.0, 1.2,
                av_offset_ms=650, align_audio=True, video_frames=30,
            )
            self.assertTrue(final.is_file())
            tracks, duration = capture.probe(final)
            self.assertEqual(set(tracks), {"audio", "video"})
            self.assertEqual(tracks["video"]["codec_name"], "hevc")
            self.assertEqual(tracks["video"]["codec_tag_string"], "hvc1")
            self.assertAlmostEqual(float(tracks["audio"]["start_time"]), 0.0, delta=0.05)
            self.assertAlmostEqual(float(tracks["audio"]["duration"]), float(tracks["video"]["duration"]), delta=0.15)
            self.assertAlmostEqual(duration, 1.0, delta=0.25)

    def test_webrtc_mp4_preserves_timestamp_gap_and_audio_alignment(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            rec = root / "Recovery-loss"
            rec.mkdir()
            video, audio = rec / "video.ts", rec / "audio.opus.ogg"
            sp.run([
                "ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi",
                "-i", "testsrc2=size=320x240:rate=30:duration=2",
                "-vf", "select='lt(n,15)+gte(n,30)'", "-fps_mode", "passthrough",
                "-c:v", "libx265", "-preset", "ultrafast", "-tune", "zerolatency",
                "-x265-params", "log-level=error:pools=2", "-f", "mpegts", str(video),
            ], check=True)
            sp.run([
                "ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi",
                "-i", "sine=frequency=440:sample_rate=48000:duration=2.2",
                "-c:a", "libopus", str(audio),
            ], check=True)
            final = cp._finalize_video_mp4(
                root, video, audio, None, 30, 2.2, av_offset_ms=-200, align_audio=True,
                video_frames=45, video_duration=2, expected=(320, 240),
            )
            tracks, _ = capture.probe(final)
            self.assertEqual(tracks["video"]["codec_tag_string"], "hvc1")
            for track in ("video", "audio"):
                self.assertAlmostEqual(float(tracks[track]["duration"]), 2.0, delta=0.01)
            pts = sp.check_output([
                "ffprobe", "-v", "error", "-select_streams", "v:0",
                "-show_entries", "packet=pts_time", "-of", "csv=p=0", str(final),
            ], text=True).splitlines()
            self.assertEqual(len(pts), 45)
            self.assertAlmostEqual(float(pts[15]), 1.0, delta=0.001)

    def test_webrtc_fallback_to_tcp_when_offer_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            ids = self._make_identities(tmp)
            store = cp.PairedStore(ids["laptop_tls"])
            store.upsert(ids["phone_fp"][:16], "MockPixel", ids["phone_pem"],
                         ids["phone_fp"], ip="127.0.0.1", port=42100)
            out_dir = Path(tmp) / "Videos"
            shm_dir = Path(tmp) / "shm"
            shm_dir.mkdir()
            events = []
            server = MockPhoneServer(
                ids["phone_crt"], ids["phone_key"],
                trusted_client_pems=[ids["laptop_pem"]],
                paired_fps=[ids["laptop_fp"]],
                video_units=self.video_units_land,
                audio_frames=self.audio_frames,
            )

            def _wrapped_handle(raw):
                ssock = None
                try:
                    raw.settimeout(5.0)
                    ssock = server.ctx.wrap_socket(raw, server_side=True)
                    while not server.stop_event.is_set():
                        mtype, _pts, payload = cp.recv_frame(ssock)
                        if mtype == cp.MSG_HEARTBEAT:
                            continue
                        if mtype != cp.MSG_CTRL:
                            continue
                        ctrl = cp.parse_ctrl(payload)
                        ctype = ctrl.get("type")
                        if ctype == "hello":
                            cp.send_ctrl(ssock, {
                                "type": "hello_ok", "v": 1,
                                "device_id": server.phone_id,
                                "name": server.device_name,
                                "capabilities": {
                                    "video": ["720", "1080"], "fps": 30,
                                    "bitrates": [4, 8, 16], "audio_hz": 48000,
                                    "rotation_egl": True, "webrtc": True,
                                },
                            })
                        elif ctype == "webrtc_offer":
                            cp.send_ctrl(ssock, {
                                "type": "error", "code": "invalid_request",
                                "message": "WebRTC unsupported.",
                            })
                        elif ctype == "start":
                            w, h = cp.SHAPES[ctrl.get("quality", "720")]
                            cp.send_ctrl(ssock, {
                                "type": "started", "width": w, "height": h,
                                "fps": 30, "audio": True, "audio_hz": 48000, "audio_channels": 1,
                            })
                            for idx, au in enumerate(server.video_units):
                                cp.send_frame(ssock, cp.MSG_VIDEO, au, idx * 33333)
                            for idx, fr in enumerate(server.audio_frames):
                                cp.send_frame(ssock, cp.MSG_AUDIO, fr, idx * 21333)
                            cp.send_ctrl(ssock, {"type": "stopped", "reason": "requested"})
                            return
                        elif ctype == "stop":
                            cp.send_ctrl(ssock, {"type": "stopped", "reason": "requested"})
                except (EOFError, OSError, ssl.SSLError, cp.CompanionError):
                    pass
                finally:
                    if ssock is not None:
                        try:
                            ssock.close()
                        except OSError:
                            pass

            server._handle_conn = _wrapped_handle
            server.start()
            try:
                result = cp.run_session(
                    "record", lens="back", rotation="0", mic="phone",
                    quality="720", bitrate="4", view="embedded", monitor="meter",
                    endpoint=f"127.0.0.1:{server.port}",
                    session_dir=shm_dir, tls_dir=ids["laptop_tls"], store=store,
                    on_report=events.append, output_dir=out_dir,
                    transport_override="auto",
                )
                self.assertTrue(result["final"].is_file())
            finally:
                server.close()

    def test_default_transport_is_tcp_without_calling_webrtc(self):
        with tempfile.TemporaryDirectory() as tmp:
            ids = self._make_identities(tmp)
            store = cp.PairedStore(ids["laptop_tls"])
            store.upsert(ids["phone_fp"][:16], "MockPixel", ids["phone_pem"],
                         ids["phone_fp"], ip="192.0.2.1", port=42100)
            out_dir = Path(tmp) / "Videos"
            shm_dir = Path(tmp) / "shm"
            shm_dir.mkdir()
            server = MockPhoneServer(
                ids["phone_crt"], ids["phone_key"],
                trusted_client_pems=[ids["laptop_pem"]],
                paired_fps=[ids["laptop_fp"]],
                video_units=self.video_units_land,
                audio_frames=self.audio_frames,
            )
            server.start()
            try:
                with patch.dict(os.environ, {}, clear=False):
                    os.environ.pop("PHONECAM_COMPANION_TRANSPORT", None)
                    with patch.object(cp, "find_webrtc_bin", side_effect=AssertionError("must not call WebRTC")):
                        result = cp.run_session(
                            "record", lens="back", rotation="0", mic="phone",
                            quality="720", bitrate="4", view="embedded", monitor="meter",
                            endpoint=f"127.0.0.1:{server.port}",
                            session_dir=shm_dir, tls_dir=ids["laptop_tls"], store=store,
                            on_report=lambda _m: None, output_dir=out_dir,
                        )
                self.assertTrue(result["final"].is_file())
            finally:
                server.close()

    def test_connect_paired_no_persist_and_preconnected_tcp_override(self):
        with tempfile.TemporaryDirectory() as tmp:
            ids = self._make_identities(tmp)
            store = cp.PairedStore(ids["laptop_tls"])
            store.upsert(ids["phone_fp"][:16], "MockPixel", ids["phone_pem"],
                         ids["phone_fp"], ip="192.0.2.1", port=42100)
            out_dir = Path(tmp) / "Videos"
            shm_dir = Path(tmp) / "shm"
            shm_dir.mkdir()
            server = MockPhoneServer(
                ids["phone_crt"], ids["phone_key"],
                trusted_client_pems=[ids["laptop_pem"]],
                paired_fps=[ids["laptop_fp"]],
                video_units=self.video_units_land,
                audio_frames=self.audio_frames,
            ).start()
            try:
                preconnected = cp.connect_paired(
                    ids["laptop_tls"], store, "127.0.0.1", server.port,
                    timeout=5.0, persist_ip=False,
                )
                saved = store.primary()
                self.assertEqual(saved["last_ips"], ["192.0.2.1"])
                self.assertEqual(saved["port"], 42100)

                with patch.object(cp, "find_webrtc_bin", side_effect=AssertionError("must not call WebRTC")):
                    result = cp.run_session(
                        "record", lens="back", rotation="0", mic="phone",
                        quality="720", bitrate="4", view="embedded", monitor="meter",
                        session_dir=shm_dir, tls_dir=ids["laptop_tls"], store=store,
                        on_report=lambda _m: None, output_dir=out_dir,
                        transport_override="tcp", preconnected=preconnected, persist_ip=False,
                    )
                self.assertTrue(result["final"].is_file())
                self.assertEqual(store.primary()["last_ips"], ["192.0.2.1"])
            finally:
                server.close()

    def test_v4l2_preview_ffmpeg_cmd_validation(self):
        cmd = cp.build_preview_ffmpeg_cmd(codec="hevc", width=1920, height=1080)
        self.assertIn("hevc", cmd)
        self.assertNotIn("v4l2", cmd)
        self.assertEqual(cmd[-1], "pipe:1")
        vcam_cmd = cp.build_v4l2_ffmpeg_cmd(codec="h264", width=1280, height=720, v4l2_device="/dev/video3")
        self.assertIn("v4l2", vcam_cmd)
        self.assertIn("yuyv422", vcam_cmd)
        self.assertEqual(vcam_cmd[-1], "/dev/video3")
        with self.assertRaisesRegex(cp.CompanionError, "Invalid virtual camera"):
            cp.build_v4l2_ffmpeg_cmd(v4l2_device="/etc/passwd")
        self.assertTrue(cp.valid_vdev_dir("/dev/shm/phonecam-vdev-abc123"))
        self.assertFalse(cp.valid_vdev_dir("/tmp/phonecam-vdev-abc123"))
        self.assertFalse(cp.valid_vdev_dir("/dev/shm/phonecam-vdev-../bad"))
        sock_cmd = cp.build_vcam_sock_ffmpeg_cmd(codec="hevc", dst_w=1920, dst_h=1080)
        self.assertIn("yuyv422", sock_cmd)
        self.assertIn("force_original_aspect_ratio=decrease", " ".join(sock_cmd))

    def test_preview_embedded_writes_rgba_frame_and_stops_cleanly(self):
        with tempfile.TemporaryDirectory() as tmp:
            ids = self._make_identities(tmp)
            store = cp.PairedStore(ids["laptop_tls"])
            store.upsert(ids["phone_fp"][:16], "MockPixel", ids["phone_pem"],
                         ids["phone_fp"], ip="127.0.0.1", port=42100)
            shm_dir = Path(tmp) / "shm"
            shm_dir.mkdir()
            stop_ev = threading.Event()
            frame_file = shm_dir / "frame"
            seq_file = shm_dir / "frame_seq"

            server = MockPhoneServer(
                ids["phone_crt"], ids["phone_key"],
                trusted_client_pems=[ids["laptop_pem"]],
                paired_fps=[ids["laptop_fp"]],
                video_units=self.video_units_land,
                audio_frames=self.audio_frames,
                stats_msgs=[{"type": "stats", "fps": 30, "dropped": 1, "battery": 90, "temp_c": 34.5}],
            ).start()

            def stopper():
                deadline = time.monotonic() + 4.0
                while time.monotonic() < deadline:
                    if (frame_file.exists() and frame_file.stat().st_size == 1280 * 720 * 4
                            and seq_file.exists()):
                        stop_ev.set()
                        return
                    time.sleep(0.05)
                stop_ev.set()

            watcher = threading.Thread(target=stopper, daemon=True)
            watcher.start()
            try:
                res = cp.run_session(
                    "preview", lens="front", rotation="0", mic="phone",
                    quality="720", bitrate="4", view="embedded", monitor="off",
                    endpoint=f"127.0.0.1:{server.port}",
                    session_dir=shm_dir, tls_dir=ids["laptop_tls"], store=store,
                    stop_event=stop_ev, on_report=lambda _m: None,
                )
                watcher.join(timeout=2.0)
                self.assertTrue(res["stopped"])
                self.assertTrue(frame_file.exists())
                self.assertEqual(frame_file.stat().st_size, 1280 * 720 * 4)
                self.assertTrue(seq_file.exists())
                self.assertGreaterEqual(int(seq_file.read_text(encoding="ascii")), 1)
                expected_stats = {
                    "capture_fps": 30.0,
                    "codec_video": "h264",
                    "dropped": 1,
                    "battery": 90.0,
                    "temp_c": 34.5,
                    "transport": "tcp",
                }
                disk_stats = json.loads((shm_dir / "stats").read_text(encoding="utf-8"))
                for key, value in expected_stats.items():
                    self.assertEqual(res["stats"][key], value)
                    self.assertEqual(disk_stats[key], value)
            finally:
                server.close()

    def test_stall_timeout_exits_cleanly_with_error(self):
        with tempfile.TemporaryDirectory() as tmp:
            ids = self._make_identities(tmp)
            store = cp.PairedStore(ids["laptop_tls"])
            store.upsert(ids["phone_fp"][:16], "MockPixel", ids["phone_pem"],
                         ids["phone_fp"], ip="127.0.0.1", port=42100)
            out_dir = Path(tmp) / "Videos"
            server = MockPhoneServer(
                ids["phone_crt"], ids["phone_key"],
                trusted_client_pems=[ids["laptop_pem"]],
                paired_fps=[ids["laptop_fp"]],
                stall_on_start=True,
            ).start()
            try:
                began = time.monotonic()
                with self.assertRaisesRegex(cp.CompanionError, "timed out"):
                    cp.run_session(
                        "record", lens="back", rotation="0", mic="phone",
                        quality="720", bitrate="4", view="embedded", monitor="off",
                        endpoint=f"127.0.0.1:{server.port}",
                        tls_dir=ids["laptop_tls"], store=store, output_dir=out_dir,
                        on_report=lambda _m: None,
                        stall_timeout=0.7, heartbeat_interval=0.2,
                    )
                elapsed = time.monotonic() - began
                self.assertLess(elapsed, 4.0)
                self.assertGreaterEqual(server.received_heartbeats, 1)
                self.assertEqual(list(out_dir.glob("Recovery-*")), [])
            finally:
                server.close()

    def test_cli_subcommands_and_no_secret_leak(self):
        with tempfile.TemporaryDirectory() as tmp:
            ids = self._make_identities(tmp)
            tls_arg = ["--tls-dir", str(ids["laptop_tls"])]
            script = str(Path(cp.__file__).resolve())

            ident = sp.run([sys.executable, "-B", script, "identity", *tls_arg],
                           check=True, capture_output=True, text=True)
            self.assertEqual(json.loads(ident.stdout)["sha256"], ids["laptop_fp"])

            status = sp.run([sys.executable, "-B", script, "status", *tls_arg],
                            check=True, capture_output=True, text=True)
            self.assertFalse(json.loads(status.stdout)["paired"])

            bad_code = "654321"
            server = MockPhoneServer(
                ids["phone_crt"], ids["phone_key"],
                trusted_client_pems=[ids["laptop_pem"]],
                pair_code="123456",
                echo_secret_on_error=True,
            ).start()
            try:
                fail = sp.run(
                    [sys.executable, "-B", script, "pair-code",
                     "--ip", f"127.0.0.1:{server.port}", *tls_arg],
                    input=bad_code + "\n", capture_output=True, text=True, timeout=10,
                )
                self.assertEqual(fail.returncode, 1)
                self.assertNotIn(bad_code, fail.stdout + fail.stderr)
                self.assertTrue(fail.stdout.startswith("error "))

                ok = sp.run(
                    [sys.executable, "-B", script, "pair-code",
                     "--ip", f"127.0.0.1:{server.port}", *tls_arg],
                    input="123456\n", capture_output=True, text=True, timeout=10,
                )
                self.assertEqual(ok.returncode, 0, ok.stdout + ok.stderr)
                self.assertIn("paired to MockPixel", ok.stdout)
            finally:
                server.close()

            unp = sp.run([sys.executable, "-B", script, "unpair", *tls_arg],
                         check=True, capture_output=True, text=True)
            self.assertTrue(unp.stdout.startswith("unpaired "))

            removed = sp.run(
                [sys.executable, "-B", script, "pair-qr", *tls_arg],
                capture_output=True, text=True, timeout=10,
            )
            self.assertEqual(removed.returncode, 1)
            self.assertIn("Unknown subcommand", removed.stdout)


class CameraControlsTests(unittest.TestCase):
    def test_send_control_cmd_focus_and_look(self):
        sock = FakePartialSocket(b"")
        cp.send_control_cmd(sock, "set_focus", x=0.25, y=0.75)
        cp.send_control_cmd(sock, "set_focus", reset=True)
        for preset in cp.STUDIO_LOOK_PRESETS:
            cp.send_control_cmd(sock, "set_look", preset=preset)
        cp.send_control_cmd(
            sock, "set_look",
            preset="cinema", intensity=0.85, brightness=-0.1, warmth=0.15, vignette=0.35,
        )

        reader = FakePartialSocket(bytes(sock.sent))
        received = []
        for _ in range(10):
            mtype, _pts, pld = cp.recv_frame(reader)
            self.assertEqual(mtype, cp.MSG_CTRL)
            received.append(cp.parse_ctrl(pld))

        self.assertEqual(received[0], {"type": "set_focus", "x": 0.25, "y": 0.75})
        self.assertEqual(received[1], {"type": "set_focus", "reset": True})
        self.assertEqual(
            [r["preset"] for r in received[2:9]],
            list(cp.STUDIO_LOOK_PRESETS),
        )
        self.assertEqual(
            received[9],
            {
                "type": "set_look",
                "preset": "cinema",
                "intensity": 0.85,
                "brightness": -0.1,
                "warmth": 0.15,
                "vignette": 0.35,
            },
        )

        invalid_calls = [
            ("set_focus", {}),
            ("set_focus", {"reset": False}),
            ("set_focus", {"reset": True, "x": 0.5, "y": 0.5}),
            ("set_focus", {"x": -0.01, "y": 0.5}),
            ("set_focus", {"x": 0.5, "y": 1.01}),
            ("set_focus", {"x": float("nan"), "y": 0.5}),
            ("set_focus", {"x": True, "y": 0.5}),
            ("set_look", {}),
            ("set_look", {"preset": "unknown"}),
            ("set_look", {"preset": 123}),
            ("set_look", {"intensity": 1.5}),
            ("set_look", {"brightness": -0.3}),
            ("set_look", {"warmth": float("inf")}),
            ("set_look", {"vignette": -0.01}),
            ("set_look", {"vignette": True}),
            ("set_look", {"extra": 1}),
        ]
        for cmd_type, kwargs in invalid_calls:
            with self.assertRaises(cp.CompanionError, msg=f"{cmd_type} {kwargs}"):
                cp.send_control_cmd(sock, cmd_type, **kwargs)

    def test_parse_camera_state_clamps_and_validates(self):
        parsed = cp._parse_camera_state({
            "type": "camera_state",
            "source": "caps",
            "min_zoom": 0.5,
            "max_zoom": 10.0,
            "zoom": 15.0,
            "exposure_min": -12,
            "exposure_max": 12,
            "exposure_ev": -50,
            "exposure_step": 0.25,
            "torch_supported": False,
            "torch": True,
            "focus_supported": True,
            "ae_af_locked": True,
            "mirror_front": False,
            "look": {
                "preset": "warm",
                "intensity": 0.75,
                "brightness": -0.1,
                "warmth": 0.2,
                "vignette": 0.3,
                "ignored": "x",
            },
        })
        self.assertEqual(parsed["source"], "caps")
        self.assertEqual(parsed["zoom"], 10.0)
        self.assertEqual(parsed["exposure_ev"], -12)
        self.assertEqual(parsed["exposure_step"], 0.25)
        self.assertFalse(parsed["torch_supported"])
        self.assertFalse(parsed["torch"])
        self.assertTrue(parsed["focus_supported"])
        self.assertTrue(parsed["ae_af_locked"])
        self.assertFalse(parsed["mirror_front"])
        self.assertEqual(
            parsed["look"],
            {"preset": "warm", "intensity": 0.75, "brightness": -0.1, "warmth": 0.2, "vignette": 0.3},
        )

        # Invalid look values and non-dict inputs are dropped safely.
        self.assertEqual(cp._parse_camera_state("bad"), {})
        bad = cp._parse_camera_state({
            "source": "bogus",
            "zoom": float("nan"),
            "exposure_ev": True,
            "exposure_step": 0.0,
            "torch_supported": "yes",
            "look": {"preset": "nope", "intensity": 99.0},
        })
        self.assertEqual(bad, {})

    def test_stdin_command_reader_partial_lines_and_stops(self):
        rfd, wfd = os.pipe()
        try:
            reader = cp._StdinCommandReader(fd=rfd)
            os.write(wfd, b'{"type":"set_zoom","rat')
            stop, cmds = reader.poll()
            self.assertFalse(stop)
            self.assertEqual(cmds, [])

            os.write(wfd, b'io":2.5}\n{"type":"set_torch","enabled":true}\n')
            stop, cmds = reader.poll()
            self.assertFalse(stop)
            self.assertEqual(cmds, [
                {"type": "set_zoom", "ratio": 2.5},
                {"type": "set_torch", "enabled": True},
            ])

            os.write(wfd, b'{"type":"set_lock","locked":true}\n{"type":"stop"}\n')
            stop, cmds = reader.poll()
            self.assertTrue(stop)
            self.assertEqual(cmds, [{"type": "set_lock", "locked": True}])
        finally:
            os.close(rfd)
            os.close(wfd)

        # Legacy non-JSON input still triggers stop.
        rfd2, wfd2 = os.pipe()
        try:
            reader2 = cp._StdinCommandReader(fd=rfd2)
            os.write(wfd2, b"stop\n")
            stop, cmds = reader2.poll()
            self.assertTrue(stop)
            self.assertEqual(cmds, [])
        finally:
            os.close(rfd2)
            os.close(wfd2)

    def test_control_dispatcher_coalesces_merges_and_filters_acks(self):
        sock = FakePartialSocket(b"")
        emitted = []
        with tempfile.TemporaryDirectory() as tmp:
            disp = cp._ControlDispatcher(sock, True, emitted.append, session_dir=tmp, min_interval=0.2)
            # First zoom sends immediately; next two coalesce into one pending update.
            disp.submit({"type": "set_zoom", "ratio": 1.2})
            disp.submit({"type": "set_zoom", "ratio": 1.4})
            disp.submit({"type": "set_zoom", "ratio": 1.8})
            # Partial look merges while throttled.
            disp.submit({"type": "set_look", "preset": "cinema"})
            disp.submit({"type": "set_look", "warmth": 0.1})
            disp.submit({"type": "set_look", "brightness": -0.05})
            # Discrete command sends immediately.
            disp.submit({"type": "set_torch", "enabled": True})

            # Ack for coalesced zoom is suppressed during active drag.
            disp.handle_peer_state({"source": "ack", "zoom": 1.2}, is_ack=True, cmd="set_zoom")
            self.assertEqual(emitted, [])

            # Ack for discrete torch passes through immediately.
            disp.handle_peer_state({"source": "ack", "torch_supported": True, "torch": True}, is_ack=True, cmd="set_torch")
            self.assertEqual(len(emitted), 1)
            self.assertTrue(emitted[0].startswith("cam_state "))

            # Phone-originated update always passes through.
            disp.handle_peer_state({"source": "phone", "zoom": 2.0}, is_ack=False)
            self.assertEqual(len(emitted), 2)

            disp.flush(force=True)
            reader = FakePartialSocket(bytes(sock.sent))
            msgs = []
            for _ in range(5):
                _, _, pld = cp.recv_frame(reader)
                msgs.append(cp.parse_ctrl(pld))
            self.assertEqual(msgs[0], {"type": "set_zoom", "ratio": 1.2})
            self.assertEqual(msgs[1], {"type": "set_look", "preset": "cinema"})
            self.assertEqual(msgs[2], {"type": "set_torch", "enabled": True})
            self.assertEqual(msgs[3], {"type": "set_zoom", "ratio": 1.8})
            self.assertEqual(msgs[4], {"type": "set_look", "warmth": 0.1, "brightness": -0.05})

            # Saved atomic snapshot exists in session_dir.
            self.assertTrue((Path(tmp) / "camera_state").is_file())

    def test_rotation_and_auto_rotate_controls_and_state(self):
        sock = FakePartialSocket(b"")
        for deg in (0, 90, 180, 270):
            cp.send_control_cmd(sock, "set_rotation", rotation=deg)
        cp.send_control_cmd(sock, "set_auto_rotate", enabled=True)
        cp.send_control_cmd(sock, "set_auto_rotate", enabled=False)

        reader = FakePartialSocket(bytes(sock.sent))
        received = [cp.parse_ctrl(cp.recv_frame(reader)[2]) for _ in range(6)]
        self.assertEqual(
            received,
            [
                {"type": "set_rotation", "rotation": 0},
                {"type": "set_rotation", "rotation": 90},
                {"type": "set_rotation", "rotation": 180},
                {"type": "set_rotation", "rotation": 270},
                {"type": "set_auto_rotate", "enabled": True},
                {"type": "set_auto_rotate", "enabled": False},
            ],
        )

        for cmd_type, kwargs in (
            ("set_rotation", {}),
            ("set_rotation", {"rotation": 45}),
            ("set_rotation", {"rotation": -90}),
            ("set_rotation", {"rotation": 360}),
            ("set_rotation", {"rotation": True}),
            ("set_rotation", {"rotation": 90.0}),
            ("set_auto_rotate", {}),
            ("set_auto_rotate", {"enabled": 1}),
            ("set_auto_rotate", {"enabled": "true"}),
        ):
            with self.assertRaises(cp.CompanionError, msg=f"{cmd_type} {kwargs}"):
                cp.send_control_cmd(sock, cmd_type, **kwargs)

        parsed = cp._parse_camera_state({
            "source": "phone",
            "rotation": 180,
            "requested_rotation": 90,
            "auto_rotate": True,
        })
        self.assertEqual(parsed, {
            "source": "phone",
            "rotation": 180,
            "requested_rotation": 90,
            "auto_rotate": True,
        })
        self.assertEqual(
            cp._parse_camera_state({"rotation": 45, "requested_rotation": True, "auto_rotate": "yes"}),
            {},
        )

    def test_end_to_end_live_controls_over_mtls_stdin(self):
        with tempfile.TemporaryDirectory() as tmp:
            tls_dir = Path(tmp) / "tls"
            laptop_crt, _laptop_key, _laptop_fp = cp.ensure_identity(tls_dir)
            laptop_pem = laptop_crt.read_text(encoding="ascii")
            phone_crt, phone_key, phone_pem, phone_fp = _generate_cert(Path(tmp) / "phone")
            ids = {
                "laptop_pem": laptop_pem,
                "phone_crt": phone_crt,
                "phone_key": phone_key,
                "phone_pem": phone_pem,
                "phone_fp": phone_fp,
            }

            store = cp.PairedStore(tls_dir)
            received_cmds = []
            cmds_event = threading.Event()

            device_id = ids["phone_fp"][:16]

            class ControlMockPhone(MockPhoneServer):
                def _handle_conn(self, raw):
                    conn = None
                    try:
                        raw.settimeout(5.0)
                        conn = self.ctx.wrap_socket(raw, server_side=True)
                        mtype, _, pld = cp.recv_frame(conn)
                        msg = cp.parse_ctrl(pld)
                        if msg.get("type") != "hello":
                            return
                        cp.send_ctrl(conn, {
                            "type": "hello_ok",
                            "v": 1,
                            "device_id": device_id,
                            "name": "MockM56",
                            "capabilities": {
                                "video": ["720", "1080"],
                                "fps": 30,
                                "bitrates": [4, 8, 12, 16, 24],
                                "audio_hz": 48000,
                                "rotation_egl": True,
                                "studio_controls": True,
                                "studio_looks": True,
                            },
                        })
                        mtype, _, pld = cp.recv_frame(conn)
                        start_msg = cp.parse_ctrl(pld)
                        if start_msg.get("type") != "start":
                            return
                        cp.send_ctrl(conn, {
                            "type": "started",
                            "width": 1280,
                            "height": 720,
                            "fps": 30,
                            "audio": False,
                        })
                        cp.send_ctrl(conn, {
                            "type": "camera_state",
                            "source": "caps",
                            "min_zoom": 0.5,
                            "max_zoom": 10.0,
                            "zoom": 1.0,
                            "exposure_min": -12,
                            "exposure_max": 12,
                            "exposure_ev": 0,
                            "exposure_step": 0.3333,
                            "torch_supported": True,
                            "torch": False,
                            "focus_supported": True,
                            "ae_af_locked": False,
                            "mirror_front": True,
                            "look": {
                                "preset": "natural",
                                "intensity": 0.75,
                                "brightness": 0.0,
                                "warmth": 0.0,
                                "vignette": 0.0,
                            },
                        })
                        while not self.stop_event.is_set():
                            mtype, _, pld = cp.recv_frame(conn)
                            if mtype == cp.MSG_HEARTBEAT:
                                continue
                            ctrl = cp.parse_ctrl(pld)
                            ctype = ctrl.get("type")
                            if ctype == "stop":
                                cp.send_ctrl(conn, {"type": "stopped", "reason": "requested"})
                                return
                            received_cmds.append(ctrl)
                            cp.send_ctrl(conn, {
                                "type": "control_ok",
                                "cmd": ctype,
                                "state": {"source": "ack", "zoom": 2.0, "torch_supported": True, "torch": True},
                            })
                            if len(received_cmds) == 7:
                                cp.send_ctrl(conn, {
                                    "type": "camera_state",
                                    "source": "phone",
                                    "zoom": 3.0,
                                })
                                cmds_event.set()
                    except (EOFError, OSError, ssl.SSLError):
                        return
                    finally:
                        if conn is not None:
                            try:
                                conn.close()
                            except OSError:
                                pass
                        try:
                            raw.close()
                        except OSError:
                            pass

            server = ControlMockPhone(
                ids["phone_crt"], ids["phone_key"],
                trusted_client_pems=[ids["laptop_pem"]],
            ).start()
            try:
                store.upsert(
                    device_id, "MockM56", ids["phone_pem"], ids["phone_fp"],
                    ip="127.0.0.1", port=server.port,
                )
                script = str(Path(cp.__file__).resolve())
                proc = sp.Popen(
                    [sys.executable, "-B", script, "session",
                     "--tls-dir", str(tls_dir),
                     "preview", "back", "0", "phone", "720", "8", "embedded", "off",
                     f"127.0.0.1:{server.port}"],
                    stdin=sp.PIPE, stdout=sp.PIPE, stderr=sp.PIPE, text=True, bufsize=1,
                )
                try:
                    lines = []
                    got_caps = False
                    deadline = time.monotonic() + 5.0
                    while not got_caps and time.monotonic() < deadline:
                        line = proc.stdout.readline()
                        if not line:
                            break
                        lines.append(line.strip())
                        if line.startswith("cam_state ") and '"source":"caps"' in line:
                            got_caps = True
                    self.assertTrue(got_caps, f"Never received caps cam_state; got: {lines}")

                    for cmd in (
                        {"type": "set_zoom", "ratio": 2.0},
                        {"type": "set_exposure", "ev": -2},
                        {"type": "set_focus", "x": 0.4, "y": 0.6},
                        {"type": "set_focus", "reset": True},
                        {"type": "set_torch", "enabled": True},
                        {"type": "set_lock", "locked": True},
                        {"type": "set_look", "preset": "cinema", "intensity": 0.9},
                    ):
                        proc.stdin.write(json.dumps(cmd) + "\n")
                    proc.stdin.flush()

                    self.assertTrue(cmds_event.wait(timeout=5.0), f"Only got: {received_cmds}")
                    proc.stdin.write('{"type":"stop"}\n')
                    proc.stdin.flush()
                    out, err = proc.communicate(timeout=5.0)
                    self.assertEqual(proc.returncode, 0, out + err)
                    all_out = "\n".join(lines) + "\n" + out
                    self.assertIn('"source":"phone"', all_out)
                    self.assertIn('"zoom":3.0', all_out)
                    self.assertEqual(
                        received_cmds,
                        [
                            {"type": "set_zoom", "ratio": 2.0},
                            {"type": "set_exposure", "ev": -2},
                            {"type": "set_focus", "x": 0.4, "y": 0.6},
                            {"type": "set_focus", "reset": True},
                            {"type": "set_torch", "enabled": True},
                            {"type": "set_lock", "locked": True},
                            {"type": "set_look", "preset": "cinema", "intensity": 0.9},
                        ],
                    )
                finally:
                    if proc.poll() is None:
                        proc.kill()
                        proc.wait()
            finally:
                server.close()


if __name__ == "__main__":
    unittest.main()
