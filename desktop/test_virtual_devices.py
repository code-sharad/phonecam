import tempfile
import unittest
from pathlib import Path

import virtual_devices as vd


class VirtualDevicesUnit(unittest.TestCase):
    def test_v4l2_yuyv_format_round_trip(self):
        raw = vd.build_v4l2_yuyv_format(1920, 1080)
        self.assertEqual(len(raw), 208)
        w, h, pixfmt, sizeimage = vd.unpack_v4l2_pix_format(raw)
        self.assertEqual((w, h), (1920, 1080))
        self.assertEqual(pixfmt, vd.V4L2_PIX_FMT_YUYV)
        self.assertEqual(sizeimage, 1920 * 1080 * 2)

    def test_find_v4l2_device_prefers_phonecam(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            sys_root = root / "sys"
            dev_root = root / "dev"
            dev_root.mkdir(parents=True)
            (sys_root / "video5").mkdir(parents=True)
            (sys_root / "video5" / "name").write_text("Dummy", encoding="utf-8")
            (dev_root / "video5").touch()
            self.assertEqual(vd.find_v4l2_device(str(sys_root), str(dev_root)), str(dev_root / "video5"))
            (sys_root / "video2").mkdir(parents=True)
            (sys_root / "video2" / "name").write_text("PhoneCam", encoding="utf-8")
            (dev_root / "video2").touch()
            self.assertEqual(vd.find_v4l2_device(str(sys_root), str(dev_root)), str(dev_root / "video2"))

    def test_standby_frame_exact_size(self):
        frame = vd.make_standby_yuyv(320, 180)
        self.assertEqual(len(frame), 320 * 180 * 2)

    def test_virtual_mic_buffer_caps_latency_and_aligns_samples(self):
        with tempfile.TemporaryDirectory() as tmp:
            vmic = vd.VirtualMic(Path(tmp))
            # Odd length gets sample-aligned; huge burst gets capped to AUDIO_MAX_BUFFER_BYTES.
            burst = b"\x01\x02" * (vd.AUDIO_MAX_BUFFER_BYTES) + b"\x99"
            vmic.push_pcm(burst)
            chunk = vmic._pop_chunk(b"\x00" * vd.AUDIO_CHUNK_BYTES)
            self.assertEqual(len(chunk), vd.AUDIO_CHUNK_BYTES)
            self.assertEqual(len(vmic._buf), vd.AUDIO_MAX_BUFFER_BYTES - vd.AUDIO_CHUNK_BYTES)
            vmic.clear_buffer()
            self.assertEqual(vmic._pop_chunk(b"\x00" * vd.AUDIO_CHUNK_BYTES), b"\x00" * vd.AUDIO_CHUNK_BYTES)

    def test_rgba_to_yuyv_cmd_preserves_aspect_ratio(self):
        cmd = vd.build_rgba_to_yuyv_cmd(1080, 1920, 1920, 1080)
        self.assertIn("rgba", cmd)
        self.assertIn("yuyv422", cmd)
        self.assertIn("force_original_aspect_ratio=decrease", " ".join(cmd))


if __name__ == "__main__":
    unittest.main()
