import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import capture as c


class Media(unittest.TestCase):
    def test_laptop_mic_trim_and_no_overwrite(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            stage = folder / "Recovery-laptop"
            stage.mkdir()
            raw, wav = stage / "camera.mkv", stage / "mic.wav"
            c.checked(["ffmpeg", "-v", "error", "-f", "lavfi", "-i",
                       "color=s=1920x1080:d=1:r=30", "-c:v", "libx264", "-preset",
                       "ultrafast", str(raw)])
            c.checked(["ffmpeg", "-v", "error", "-f", "lavfi", "-i",
                       "sine=d=2.2:r=48000", str(wav)])
            final = c.finish(folder, raw, wav, "180", 3)
            tracks, duration = c.probe(final)
            self.assertEqual(set(tracks), {"audio", "video"})
            self.assertAlmostEqual(duration, 1, delta=0.1)
            (stage / "output.mp4").unlink()
            with self.assertRaises(FileExistsError):
                c.finish(folder, raw, wav, "180", 3)
            self.assertTrue(final.exists())

    def test_m56_clock_gap(self):
        # Reproduce the independent clock origins reported by the M56.
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            stage = folder / "Recovery-clip"
            stage.mkdir()
            raw = stage / "camera.mkv"
            c.checked(["ffmpeg", "-v", "error", "-f", "lavfi", "-i",
                       "color=s=1080x1920:d=2:r=30", "-f", "lavfi", "-i",
                       "sine=d=2.35:r=48000", "-map", "1:a", "-map", "0:v",
                       "-c:v", "libx264", "-preset", "ultrafast",
                       "-bsf:v", "setts=ts=TS+684886/TB", "-c:a", "aac", str(raw)])
            self.assertGreater(c.probe(raw)[1], 684000)
            output = c.finish(folder, raw, None, "90", 3)
            tracks, length = c.probe(output)
            self.assertAlmostEqual(length, 2.0, delta=0.1)
            for track in ("audio", "video"):
                self.assertAlmostEqual(float(tracks[track]["start_time"]), 0, delta=0.05)

    def test_phone_audio_is_reencoded_into_mp4(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            stage = folder / "Recovery-phone"
            stage.mkdir()
            raw = stage / "camera.mkv"
            c.checked(["ffmpeg", "-v", "error", "-f", "lavfi", "-i",
                       "color=s=1920x1080:d=1:r=30", "-f", "lavfi", "-i",
                       "sine=d=1.2:r=48000", "-map", "0:v", "-map", "1:a",
                       "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "aac",
                       "-shortest", str(raw)])
            final = c.finish(folder, raw, None, "0", 3)
            tracks, length = c.probe(final)
            self.assertEqual(set(tracks), {"audio", "video"})
            self.assertAlmostEqual(length, 1.0, delta=0.15)

    def test_sources(self):
        for rotation in ("0", "90", "180", "270"):
            for lens in ("back", "front"):
                for mic in ("phone", "laptop"):
                    cmd = c.phone_command(lens, rotation, mic, "record", "tmp.mkv")
                    self.assertIn("--video-source=camera", cmd)
                    self.assertIn("--camera-facing=" + lens, cmd)
                    self.assertIn("--capture-orientation=" + rotation, cmd)
                    self.assertIn("--audio-source=mic" if mic == "phone" else "--no-audio", cmd)
        with patch.object(c, "checked", return_value='[{"name":"alsa_input.pci-1.monitor"}]'):
            with self.assertRaises(c.CaptureError):
                c.laptop_source()
        with patch.object(c, "checked", return_value='[{"name":"alsa_input.pci-1","mute":true}]'):
            with self.assertRaisesRegex(c.CaptureError, "Unmute"):
                c.laptop_source()

    def test_preview_and_mic_test_are_separate(self):
        preview = c.phone_command("front", "90", "phone", "preview", None)
        self.assertIn("--no-audio", preview)
        self.assertFalse(any(a.startswith("--record=") for a in preview))
        check = c.phone_command("back", "0", "phone", "test", "check.mka")
        self.assertIn("--no-video", check)
        self.assertIn("--audio-source=mic", check)
        self.assertIn("--no-audio-playback", check)

    def test_custom_client_quality_view_and_monitor(self):
        env = {"PHONECAM_SESSION": "/dev/shm/phonecam-test"}
        with patch.dict(c.os.environ, env):
            record = c.phone_command("back", "90", "phone", "record", "out.mkv",
                                     "720", "4", "embedded", "off")
            self.assertEqual(record[0], str(c.CLIENT))
            self.assertIn("--no-window", record)
            self.assertIn("--camera-size=1280x720", record)
            self.assertIn("--video-bit-rate=4M", record)
            self.assertIn("--capture-orientation=90", record)
            self.assertIn("--window-title=PhoneCam Recording", record)
            self.assertIn("--record=out.mkv", record)
            self.assertIn("--audio-source=mic", record)
            self.assertIn("--no-audio-playback", record)

            separate = c.phone_command("front", "270", "phone", "record", "out.mkv",
                                       "1080", "16", "separate", "off")
            self.assertNotIn("--no-window", separate)
            self.assertIn("--camera-size=1920x1080", separate)
            self.assertIn("--video-bit-rate=16M", separate)
            self.assertIn("--camera-facing=front", separate)

            listen = c.phone_command("back", "0", "phone", "preview", None,
                                     "1080", "8", "embedded", "listen")
            self.assertIn("--no-window", listen)
            self.assertIn("--window-title=PhoneCam Preview", listen)
            self.assertIn("--audio-source=mic", listen)
            self.assertNotIn("--no-audio-playback", listen)
            self.assertFalse(any(a.startswith("--record=") for a in listen))

            separate_listen = c.phone_command("back", "0", "phone", "preview", None,
                                              "1080", "8", "separate", "listen")
            self.assertNotIn("--no-window", separate_listen)
            self.assertNotIn("--no-audio-playback", separate_listen)

            meter = c.phone_command("back", "0", "phone", "preview", None,
                                    "1080", "8", "embedded", "meter")
            self.assertIn("--no-audio-playback", meter)
            self.assertIn("--audio-source=mic", meter)

            off = c.phone_command("back", "0", "phone", "preview", None,
                                  "1080", "8", "embedded", "off")
            self.assertIn("--no-audio", off)
            self.assertNotIn("--audio-source=mic", off)

            laptop = c.phone_command("back", "0", "laptop", "preview", None,
                                     "720", "8", "separate", "meter")
            self.assertIn("--no-audio", laptop)
            self.assertNotIn("--no-window", laptop)

            test = c.phone_command("back", "0", "phone", "test", "check.mka",
                                   "720", "4", "separate", "off")
            self.assertIn("--no-video", test)
            self.assertIn("--no-window", test)
            self.assertIn("--time-limit=4", test)
            self.assertIn("--no-audio-playback", test)
            self.assertIn("--record=check.mka", test)
        with patch.dict(c.os.environ, {}, clear=True):
            legacy = c.phone_command("back", "0", "phone", "preview", None)
            self.assertEqual(legacy[0], "scrcpy")

    def test_wifi_commands_and_endpoint_validation(self):
        endpoint = "192.168.1.5:37001"
        record = c.phone_command("back", "90", "phone", "record", "out.mkv",
                                 transport="wifi", endpoint=endpoint)
        self.assertIn("--serial", record)
        self.assertEqual(record[record.index("--serial") + 1], endpoint)
        self.assertNotIn("--select-usb", record)
        self.assertIn("--video-source=camera", record)

        preview = c.phone_command("front", "0", "phone", "preview", None,
                                  transport="wifi", endpoint=endpoint)
        self.assertEqual(preview[preview.index("--serial") + 1], endpoint)
        check = c.phone_command("back", "0", "phone", "test", "check.mka",
                                transport="wifi", endpoint=endpoint)
        self.assertEqual(check[check.index("--serial") + 1], endpoint)
        self.assertIn("--no-video", check)

        env = {"PHONECAM_SESSION": "/dev/shm/phonecam-test"}
        with patch.dict(c.os.environ, env):
            embedded = c.phone_command("back", "0", "phone", "preview", None,
                                       "1080", "8", "embedded", "listen",
                                       "wifi", endpoint)
            self.assertEqual(embedded[0], str(c.CLIENT))
            self.assertEqual(embedded[embedded.index("--serial") + 1], endpoint)
            self.assertIn("--no-window", embedded)
            self.assertIn("--audio-source=mic", embedded)
            self.assertNotIn("--no-audio-playback", embedded)

        usb = c.phone_command("back", "0", "phone", "preview", None)
        self.assertIn("--select-usb", usb)
        self.assertNotIn("--serial", usb)

        for good in ("192.168.1.5:37001", "phone.local:5555", "10.0.0.2:1",
                     "10.0.0.2:65535", "my-phone:5555", "a" * 63 + ".local:5555",
                     ".".join(["a" * 63] * 3 + ["b" * 61]) + ":5555"):
            self.assertTrue(c.valid_endpoint(good), good)
        for bad in ("", "192.168.1.5", "192.168.1.5:", ":5555", "192.168.1.5:0",
                    "192.168.1.5:65536", "192.168.1.5:99999", "192.168.1.5:55a5",
                    "192.168.1.5:05555", "192.168.01.5:5555",
                    "192.168.1.999:5555", "300.1.1.1:5555", "192.168.1:5555",
                    "http://192.168.1.5:5555", "192.168.1.5:5555 or x",
                    "-phone.local:5555", "phone..local:5555", "bad_host:5555",
                    "192.168.1.5:5555:1", "a" * 64 + ".local:5555",
                    ".".join(["a" * 63] * 3 + ["b" * 62]) + ":5555"):
            self.assertFalse(c.valid_endpoint(bad), bad)
            with self.assertRaises(c.CaptureError):
                c.phone_command("back", "0", "phone", "preview", None,
                                transport="wifi", endpoint=bad)
        with self.assertRaises(c.CaptureError):
            c.phone_command("back", "0", "phone", "preview", None,
                            transport="carrier-pigeon", endpoint=endpoint)
        self.assertEqual(c.conn_hint("wifi"), "Wi-Fi")
        self.assertEqual(c.conn_hint("usb"), "USB")

    def test_required_tools_follow_mode_and_monitor(self):
        def required(mode, mic, monitor="off", local=False, transport="usb"):
            seen = []

            def which(tool):
                seen.append(tool)
                return "/bin/" + tool

            with patch.object(c.shutil, "which", side_effect=which):
                c.require_tools(mode, mic, monitor, local, transport)
            return set(seen)

        self.assertEqual(required("record", "phone", transport="companion"),
                         {"openssl", "ffmpeg", "ffprobe"})
        self.assertEqual(required("preview", "phone", "listen", transport="companion"),
                         {"openssl", "ffmpeg", "pacat"})
        self.assertEqual(c.conn_hint("companion"), "the phone")

        self.assertEqual(required("record", "phone"),
                         {"scrcpy", "adb", "ffmpeg", "ffprobe"})
        self.assertEqual(required("record", "laptop"),
                         {"scrcpy", "adb", "ffmpeg", "ffprobe",
                          "pactl", "parec", "pacat"})
        self.assertEqual(required("test", "laptop"),
                         {"ffmpeg", "ffplay", "pactl", "parec", "pacat"})
        self.assertEqual(required("test", "phone"),
                         {"scrcpy", "adb", "ffmpeg", "ffplay"})
        self.assertEqual(required("preview", "laptop", "off", True),
                         {"scrcpy", "adb"})
        self.assertEqual(required("preview", "laptop", "meter", True),
                         {"scrcpy", "adb", "pactl", "parec", "pacat"})
        self.assertEqual(required("preview", "laptop", "listen", True),
                         {"scrcpy", "adb", "pactl", "parec", "pacat"})
        self.assertEqual(required("preview", "phone", "meter"),
                         {"scrcpy", "adb"})
        with patch.object(c.shutil, "which", side_effect=lambda tool:
                          None if tool == "ffplay" else "/bin/" + tool):
            with self.assertRaisesRegex(c.CaptureError, "Install ffplay"):
                c.require_tools("test", "laptop")

    def test_meter_levels(self):
        self.assertEqual(c.level(0), -60)
        self.assertEqual(c.level(32768), 0)
        self.assertEqual(c.level(3277), -20)
        with tempfile.TemporaryDirectory() as tmp:
            peak = Path(tmp) / "peak"
            peak.write_text("3277")
            with patch.dict(c.os.environ, {"PHONECAM_SESSION": tmp}):
                self.assertEqual(c.mic_level(None), c.level(3277))
            peak.write_text("not a number")
            with patch.dict(c.os.environ, {"PHONECAM_SESSION": tmp}):
                self.assertEqual(c.mic_level(None), -60)
            wav = Path(tmp) / "mic.wav"
            wav.write_bytes((3277).to_bytes(2, "little", signed=True) * 3840)
            self.assertEqual(c.mic_level(wav), c.level(3277))

    def test_usb_companion_forward_respects_override_and_cleans_up(self):
        import companion as cp
        with patch.dict(c.os.environ, {"PHONECAM_USB_BACKEND": "scrcpy"}):
            self.assertIsNone(c._try_open_usb_companion("preview", "phone", "embedded", "off"))

        calls = []

        def fake_run(cmd, **_kwargs):
            calls.append(cmd)
            res = type("Proc", (), {"stdout": "43210\n", "returncode": 0})()
            return res

        fake_store = type("Store", (), {"primary": lambda self: {"device_id": "abc"}})()
        with patch.dict(c.os.environ, {"PHONECAM_USB_BACKEND": "auto"}), \
             patch.object(c.shutil, "which", return_value="/usr/bin/fake"), \
             patch.object(cp, "PairedStore", return_value=fake_store), \
             patch.object(c.sp, "run", side_effect=fake_run), \
             patch.object(cp, "connect_paired", side_effect=cp.CompanionError("not listening")):
            self.assertIsNone(c._try_open_usb_companion("record", "phone", "embedded", "meter"))
        self.assertEqual(calls, [
            ["adb", "-d", "forward", "tcp:0", "tcp:42100"],
            ["adb", "-d", "forward", "--remove", "tcp:43210"],
        ])

    def test_v4l2_discovery_and_scrcpy_sink_flag(self):
        with tempfile.TemporaryDirectory() as tmp:
            sys_root = Path(tmp) / "sys"
            dev_root = Path(tmp) / "dev"
            (sys_root / "video2").mkdir(parents=True)
            (sys_root / "video5").mkdir(parents=True)
            dev_root.mkdir()
            (sys_root / "video2" / "name").write_text("Dummy loopback\n")
            (sys_root / "video5" / "name").write_text("PhoneCam\n")
            (dev_root / "video2").touch()
            (dev_root / "video5").touch()
            self.assertEqual(c.find_v4l2_device(sys_root, dev_root), str(dev_root / "video5"))
            (dev_root / "video5").unlink()
            self.assertEqual(c.find_v4l2_device(sys_root, dev_root), str(dev_root / "video2"))
        cmd = c.phone_command("back", "0", "phone", "preview", None, v4l2_device="/dev/video2")
        self.assertIn("--v4l2-sink=/dev/video2", cmd)
        test_cmd = c.phone_command("back", "0", "phone", "test", Path("/tmp/a.mka"), v4l2_device="/dev/video2")
        self.assertNotIn("--v4l2-sink=/dev/video2", test_cmd)
        hub_cmd = c.phone_command("back", "0", "phone", "preview", None,
                                  monitor="off", v4l2_device="/dev/video2",
                                  vdev_dir="/dev/shm/phonecam-vdev-test1")
        self.assertNotIn("--v4l2-sink=/dev/video2", hub_cmd)
        self.assertIn("--audio-source=mic", hub_cmd)
        self.assertIn("--no-audio-playback", hub_cmd)
        self.assertTrue(c.valid_vdev_dir("/dev/shm/phonecam-vdev-test1"))
        self.assertFalse(c.valid_vdev_dir("/tmp/phonecam-vdev-test1"))
        with self.assertRaisesRegex(c.CaptureError, "Invalid virtual camera"):
            c.phone_command("back", "0", "phone", "preview", None, v4l2_device="/tmp/bad")
