//! Cross-platform media engine for PhoneCam v2.
//!
//! Single-decode pipeline (no duplicate HEVC decoding):
//! - `VideoDecoder`: Annex-B H.264/HEVC -> aspect-preserving padded YUYV422 canvas
//!   suitable for both V4L2/Media Foundation virtual cameras and preview conversion.
//! - `AudioDecoder`: AAC-ADTS 48 kHz mono -> s16le PCM + peak dBFS metering.
//! - `Mp4Recorder`: crash-safe `Recovery-*` staging, FFmpeg remux (`hvc1` tag for HEVC),
//!   `ffprobe` validation, and atomic no-overwrite publication.
//! - `make_standby_yuyv` / `yuyv_to_rgba`: pure-Rust frame helpers (zero subprocess).

pub mod audio;
pub mod pixel;
pub mod recorder;
pub mod video;

pub use audio::{AudioDecoder, MediaError, peak_dbfs_s16le};
pub use pixel::{make_solid_yuyv, make_standby_yuyv, yuyv_to_rgba, yuyv_to_rgba_scaled};
pub use recorder::{Mp4Recorder, RecordingMeta, RecordingResult};
pub use video::VideoDecoder;
