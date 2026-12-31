use crate::audio::MediaError;
use phonecam_proto::VideoCodec;
use std::io::{Read, Write};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::mpsc::{self, SyncSender, TrySendError};
use std::thread::{self, JoinHandle};

/// Single-decode Annex-B H.264/HEVC -> aspect-preserving padded YUYV422 canvas.
///
/// Decodes the incoming stream once and hands every whole canvas frame to `on_frame`.
/// Backpressure drops frames locally until the next keyframe rather than stalling TCP.
#[derive(Debug)]
pub struct VideoDecoder {
    in_tx: Option<SyncSender<Vec<u8>>>,
    writer: Option<JoinHandle<()>>,
    reader: Option<JoinHandle<()>>,
    child: Option<Child>,
    codec: VideoCodec,
    waiting_keyframe: bool,
}

impl VideoDecoder {
    pub fn spawn<F>(
        codec: VideoCodec,
        canvas_w: u32,
        canvas_h: u32,
        mut on_frame: F,
    ) -> Result<Self, MediaError>
    where
        F: FnMut(Vec<u8>) + Send + 'static,
    {
        let fmt = match codec {
            VideoCodec::Hevc => "hevc",
            VideoCodec::H264 => "h264",
        };
        let vf = format!(
            "scale={canvas_w}:{canvas_h}:force_original_aspect_ratio=decrease:flags=fast_bilinear,\
             pad={canvas_w}:{canvas_h}:(ow-iw)/2:(oh-ih)/2:color=0x111110"
        );
        // Verified on ffmpeg n9.1: omit -fflags nobuffer (causes raw pipe probe drops).
        let mut child = Command::new("ffmpeg")
            .args([
                "-nostdin",
                "-loglevel",
                "error",
                "-filter_threads",
                "1",
                "-flags",
                "low_delay",
                "-probesize",
                "32768",
                "-analyzeduration",
                "0",
                "-threads",
                "2",
                "-f",
                fmt,
                "-i",
                "pipe:0",
                "-vf",
                &vf,
                "-fps_mode",
                "passthrough",
                "-flush_packets",
                "1",
                "-f",
                "rawvideo",
                "-pix_fmt",
                "yuyv422",
                "-threads:v",
                "1",
                "pipe:1",
            ])
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::inherit())
            .spawn()?;

        let stdin = child
            .stdin
            .take()
            .ok_or_else(|| MediaError::Ffmpeg("missing video decoder stdin".into()))?;
        let stdout = child
            .stdout
            .take()
            .ok_or_else(|| MediaError::Ffmpeg("missing video decoder stdout".into()))?;

        let (in_tx, in_rx) = mpsc::sync_channel::<Vec<u8>>(16);
        let writer = thread::spawn(move || {
            let mut stdin: ChildStdin = stdin;
            while let Ok(pkt) = in_rx.recv() {
                if stdin.write_all(&pkt).is_err() {
                    break;
                }
            }
            drop(stdin);
        });

        let frame_bytes = (canvas_w as usize)
            .saturating_mul(canvas_h as usize)
            .saturating_mul(2);
        let reader = thread::spawn(move || {
            let mut stdout = stdout;
            loop {
                let mut frame = vec![0u8; frame_bytes];
                let mut got = 0usize;
                let mut eof = false;
                while got < frame_bytes {
                    match stdout.read(&mut frame[got..]) {
                        Ok(0) | Err(_) => {
                            eof = true;
                            break;
                        }
                        Ok(n) => got += n,
                    }
                }
                if eof {
                    break;
                }
                on_frame(frame);
            }
        });

        Ok(Self {
            in_tx: Some(in_tx),
            writer: Some(writer),
            reader: Some(reader),
            child: Some(child),
            codec,
            waiting_keyframe: false,
        })
    }

    pub fn push(&mut self, access_unit: &[u8]) -> bool {
        if access_unit.is_empty() {
            return false;
        }
        let is_key = is_keyframe(access_unit, self.codec);
        if self.waiting_keyframe && !is_key {
            return false;
        }
        if let Some(tx) = &self.in_tx {
            match tx.try_send(access_unit.to_vec()) {
                Ok(()) => {
                    self.waiting_keyframe = false;
                    return true;
                }
                Err(TrySendError::Full(_)) => {
                    self.waiting_keyframe = true;
                    return false;
                }
                Err(TrySendError::Disconnected(_)) => return false,
            }
        }
        false
    }

    pub fn shutdown(&mut self) {
        self.in_tx.take();
        if let Some(w) = self.writer.take() {
            let _ = w.join();
        }
        if let Some(mut child) = self.child.take() {
            let _ = child.kill();
            let _ = child.wait();
        }
        if let Some(r) = self.reader.take() {
            let _ = r.join();
        }
    }
}

impl Drop for VideoDecoder {
    fn drop(&mut self) {
        self.shutdown();
    }
}

pub fn is_keyframe(payload: &[u8], codec: VideoCodec) -> bool {
    let mut i = 0usize;
    while i + 4 < payload.len() {
        let start = if payload[i] == 0 && payload[i + 1] == 0 && payload[i + 2] == 1 {
            i + 3
        } else if i + 5 <= payload.len()
            && payload[i] == 0
            && payload[i + 1] == 0
            && payload[i + 2] == 0
            && payload[i + 3] == 1
        {
            i + 4
        } else {
            i += 1;
            continue;
        };
        if start >= payload.len() {
            break;
        }
        let b = payload[start];
        match codec {
            VideoCodec::H264 => {
                let nal = b & 0x1f;
                if matches!(nal, 5 | 7) {
                    return true;
                }
            }
            VideoCodec::Hevc => {
                let nal = (b >> 1) & 0x3f;
                if matches!(nal, 19..=21 | 32) {
                    return true;
                }
            }
        }
        i = start + 1;
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::pixel::yuyv_to_rgba;
    use std::sync::{Arc, Mutex};
    use std::time::{Duration, Instant};

    #[test]
    fn keyframe_detection_h264_and_hevc() {
        assert!(is_keyframe(&[0, 0, 0, 1, 0x67, 0x42], VideoCodec::H264)); // SPS
        assert!(is_keyframe(&[0, 0, 1, 0x65, 0x88], VideoCodec::H264)); // IDR
        assert!(!is_keyframe(&[0, 0, 0, 1, 0x41, 0x9a], VideoCodec::H264)); // non-IDR
        assert!(is_keyframe(&[0, 0, 0, 1, 0x40, 0x01], VideoCodec::Hevc)); // VPS (32)
        assert!(is_keyframe(&[0, 0, 0, 1, 0x26, 0x01], VideoCodec::Hevc)); // IDR_W_RADL (19)
        assert!(!is_keyframe(&[0, 0, 0, 1, 0x02, 0x01], VideoCodec::Hevc)); // TRAIL_R (1)
    }

    #[test]
    fn single_decode_portrait_green_pillarboxes_to_yuyv_canvas()
    -> Result<(), Box<dyn std::error::Error>> {
        let encoded = Command::new("ffmpeg")
            .args([
                "-nostdin",
                "-loglevel",
                "error",
                "-f",
                "lavfi",
                "-i",
                "color=c=0x00ff00:s=180x320:d=0.4:r=30",
                "-c:v",
                "libx264",
                "-preset",
                "ultrafast",
                "-pix_fmt",
                "yuv420p",
                "-f",
                "h264",
                "pipe:1",
            ])
            .output()?;
        assert!(encoded.status.success() && !encoded.stdout.is_empty());

        let latest = Arc::new(Mutex::new(None::<Vec<u8>>));
        let latest_cb = Arc::clone(&latest);
        let mut dec = VideoDecoder::spawn(VideoCodec::H264, 320, 180, move |frame| {
            if let Ok(mut slot) = latest_cb.lock() {
                *slot = Some(frame);
            }
        })?;
        // Push whole Annex-B stream as access units (matching the framed wire protocol).
        assert!(dec.push(&encoded.stdout));
        drop(dec.in_tx.take());
        let deadline = Instant::now() + Duration::from_secs(4);
        while Instant::now() < deadline {
            if latest.lock().map(|g| g.is_some()).unwrap_or(false) {
                break;
            }
            thread::sleep(Duration::from_millis(25));
        }
        dec.shutdown();
        let frame = latest
            .lock()
            .ok()
            .and_then(|mut g| g.take())
            .ok_or("expected decoded YUYV frame")?;
        assert_eq!(frame.len(), 320 * 180 * 2);

        let mut rgba = Vec::new();
        yuyv_to_rgba(&frame, 320, 180, &mut rgba);
        let stride = 320 * 4;
        let center = &rgba[90 * stride + 160 * 4..90 * stride + 160 * 4 + 3];
        let left_bar = &rgba[90 * stride + 4 * 4..90 * stride + 4 * 4 + 3];
        assert!(center[1] > 200, "expected green center, got {center:?}");
        assert!(
            left_bar[0] < 40 && left_bar[1] < 40,
            "expected dark left bar, got {left_bar:?}"
        );
        Ok(())
    }
}
