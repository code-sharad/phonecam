use crate::audio::MediaError;
use phonecam_proto::VideoCodec;
use serde::{Deserialize, Serialize};
use std::fs::{self, File};
use std::io::{BufWriter, Write};
use std::path::{Path, PathBuf};
use std::process::Command;
use time::OffsetDateTime;
use time::macros::format_description;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RecordingMeta {
    pub codec: String,
    pub width: u32,
    pub height: u32,
    pub fps: u32,
    pub has_audio: bool,
    pub video_frames: u64,
    pub audio_frames: u64,
    pub created_at: String,
}

#[derive(Debug, Clone)]
pub struct RecordingResult {
    pub final_path: PathBuf,
    pub duration_secs: f64,
    pub video_frames: u64,
    pub audio_frames: u64,
}

/// Crash-safe recorder staging raw elementary streams inside `Recovery-<stamp>-<pid>/`
/// before remuxing, validating with `ffprobe`, and publishing atomically via hard link.
#[derive(Debug)]
pub struct Mp4Recorder {
    output_dir: PathBuf,
    stage_dir: PathBuf,
    video_path: PathBuf,
    audio_path: PathBuf,
    video_writer: Option<BufWriter<File>>,
    audio_writer: Option<BufWriter<File>>,
    codec: VideoCodec,
    width: u32,
    height: u32,
    fps: u32,
    video_frames: u64,
    audio_frames: u64,
    stem: String,
}

impl Mp4Recorder {
    pub fn start(
        output_dir: impl AsRef<Path>,
        codec: VideoCodec,
        width: u32,
        height: u32,
        fps: u32,
    ) -> Result<Self, MediaError> {
        let output_dir = output_dir.as_ref().to_path_buf();
        fs::create_dir_all(&output_dir)?;
        let now = OffsetDateTime::now_utc();
        let fmt = format_description!("[year][month][day]-[hour][minute][second]");
        let stamp = now
            .format(&fmt)
            .unwrap_or_else(|_| "unknown".to_string());
        let suffix = format!("{:x}", (std::process::id() as u64) ^ (now.unix_timestamp_nanos() as u64 & 0xffff));
        let stem = format!("{stamp}-{suffix}");
        let stage_dir = output_dir.join(format!("Recovery-{stem}"));
        fs::create_dir_all(&stage_dir)?;
        let ext = match codec {
            VideoCodec::Hevc => "hevc",
            VideoCodec::H264 => "h264",
        };
        let video_path = stage_dir.join(format!("video.{ext}"));
        let audio_path = stage_dir.join("audio.aac");
        let video_writer = BufWriter::new(File::create(&video_path)?);
        let audio_writer = BufWriter::new(File::create(&audio_path)?);

        Ok(Self {
            output_dir,
            stage_dir,
            video_path,
            audio_path,
            video_writer: Some(video_writer),
            audio_writer: Some(audio_writer),
            codec,
            width,
            height,
            fps,
            video_frames: 0,
            audio_frames: 0,
            stem,
        })
    }

    pub fn write_video(&mut self, access_unit: &[u8]) -> Result<(), MediaError> {
        if let Some(w) = &mut self.video_writer {
            w.write_all(access_unit)?;
            self.video_frames += 1;
        }
        Ok(())
    }

    pub fn write_audio(&mut self, aac_adts: &[u8]) -> Result<(), MediaError> {
        if let Some(w) = &mut self.audio_writer {
            w.write_all(aac_adts)?;
            self.audio_frames += 1;
        }
        Ok(())
    }

    pub fn stage_dir(&self) -> &Path {
        &self.stage_dir
    }

    /// Flush, remux, validate with `ffprobe`, and atomically publish without overwriting.
    /// On failure, preserves `Recovery-*` intact for inspection/recovery.
    pub fn finish(mut self) -> Result<RecordingResult, MediaError> {
        if let Some(mut w) = self.video_writer.take() {
            w.flush()?;
        }
        if let Some(mut w) = self.audio_writer.take() {
            w.flush()?;
        }
        if self.video_frames == 0 {
            let _ = fs::remove_dir_all(&self.stage_dir);
            return Err(MediaError::Validation("no video frames captured".into()));
        }
        let has_audio = self.audio_frames > 0
            && fs::metadata(&self.audio_path)
                .map(|m| m.len() > 0)
                .unwrap_or(false);
        let meta = RecordingMeta {
            codec: match self.codec {
                VideoCodec::Hevc => "hevc".into(),
                VideoCodec::H264 => "h264".into(),
            },
            width: self.width,
            height: self.height,
            fps: self.fps,
            has_audio,
            video_frames: self.video_frames,
            audio_frames: self.audio_frames,
            created_at: OffsetDateTime::now_utc().to_string(),
        };
        fs::write(
            self.stage_dir.join("metadata.json"),
            serde_json::to_vec_pretty(&meta).unwrap_or_default(),
        )?;

        let pending = self.stage_dir.join("output.mp4");
        let vfmt = match self.codec {
            VideoCodec::Hevc => "hevc",
            VideoCodec::H264 => "h264",
        };
        let mut cmd = Command::new("ffmpeg");
        cmd.args([
            "-nostdin",
            "-loglevel",
            "error",
            "-y",
            "-r",
            &self.fps.to_string(),
            "-f",
            vfmt,
            "-i",
        ])
        .arg(&self.video_path);

        if has_audio {
            cmd.args(["-f", "aac", "-i"]).arg(&self.audio_path);
            cmd.args(["-map", "0:v:0", "-map", "1:a:0", "-c:a", "aac", "-b:a", "160k"]);
        } else {
            cmd.args(["-map", "0:v:0"]);
        }
        cmd.args(["-c:v", "copy"]);
        if self.codec == VideoCodec::Hevc {
            cmd.args(["-tag:v", "hvc1"]);
        }
        cmd.args(["-movflags", "+faststart"]).arg(&pending);

        let out = cmd.output()?;
        if !out.status.success() {
            return Err(MediaError::Ffmpeg(format!(
                "remux failed (recovery kept at {}): {}",
                self.stage_dir.display(),
                String::from_utf8_lossy(&out.stderr).trim()
            )));
        }

        let probe = Command::new("ffprobe")
            .args(["-v", "error", "-show_streams", "-show_format", "-of", "json"])
            .arg(&pending)
            .output()?;
        if !probe.status.success() {
            return Err(MediaError::Validation("ffprobe failed on output MP4".into()));
        }
        let parsed: serde_json::Value = serde_json::from_slice(&probe.stdout)
            .map_err(|e| MediaError::Validation(format!("invalid ffprobe JSON: {e}")))?;
        let duration_secs = parsed
            .get("format")
            .and_then(|f| f.get("duration"))
            .and_then(|d| d.as_str())
            .and_then(|s| s.parse::<f64>().ok())
            .unwrap_or(0.0);
        if duration_secs <= 0.0 {
            return Err(MediaError::Validation("output MP4 duration is zero".into()));
        }
        let streams = parsed
            .get("streams")
            .and_then(|s| s.as_array())
            .ok_or_else(|| MediaError::Validation("output MP4 has no streams".into()))?;
        let has_video_stream = streams
            .iter()
            .any(|s| s.get("codec_type").and_then(|t| t.as_str()) == Some("video"));
        let has_audio_stream = streams
            .iter()
            .any(|s| s.get("codec_type").and_then(|t| t.as_str()) == Some("audio"));
        if !has_video_stream || (has_audio && !has_audio_stream) {
            return Err(MediaError::Validation(
                "output MP4 missing expected audio or video track".into(),
            ));
        }

        let final_path = self.output_dir.join(format!("PhoneCam-{}.mp4", self.stem));
        fs::hard_link(&pending, &final_path)?;
        let _ = fs::remove_dir_all(&self.stage_dir);

        Ok(RecordingResult {
            final_path,
            duration_secs,
            video_frames: self.video_frames,
            audio_frames: self.audio_frames,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mp4_recorder_stages_remuxes_validates_and_publishes()
    -> Result<(), Box<dyn std::error::Error>> {
        let out_dir =
            std::env::temp_dir().join(format!("phonecam-rec-test-{}", std::process::id()));
        let _ = fs::remove_dir_all(&out_dir);

        let vid = Command::new("ffmpeg")
            .args([
                "-nostdin",
                "-loglevel",
                "error",
                "-f",
                "lavfi",
                "-i",
                "color=c=0x224488:s=320x180:d=0.5:r=30",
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
        let aud = Command::new("ffmpeg")
            .args([
                "-nostdin",
                "-loglevel",
                "error",
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=440:duration=0.5:sample_rate=48000",
                "-ac",
                "1",
                "-c:a",
                "aac",
                "-b:a",
                "128k",
                "-f",
                "adts",
                "pipe:1",
            ])
            .output()?;

        let mut rec = Mp4Recorder::start(&out_dir, VideoCodec::H264, 320, 180, 30)?;
        rec.write_video(&vid.stdout)?;
        rec.write_audio(&aud.stdout)?;
        let stage = rec.stage_dir().to_path_buf();
        let res = rec.finish()?;
        assert!(res.final_path.exists());
        assert!(!stage.exists(), "stage dir should be removed after publish");
        assert!(res.duration_secs > 0.2);

        let _ = fs::remove_dir_all(&out_dir);
        Ok(())
    }
}
