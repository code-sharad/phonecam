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
