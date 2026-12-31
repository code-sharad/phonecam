use crate::doctor::HealthCheck;
use std::path::PathBuf;
use thiserror::Error;

#[derive(Debug, Error)]
pub enum PlatformError {
    #[error("feature unavailable on this OS: {0}")]
    Unsupported(&'static str),
    #[error("virtual device error: {0}")]
    Device(String),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct VideoCanvasConfig {
    pub width: u32,
    pub height: u32,
    pub fps: u32,
}

impl Default for VideoCanvasConfig {
    fn default() -> Self {
        Self {
            width: 1920,
            height: 1080,
            fps: 30,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum VirtualCameraState {
    Stopped,
    Standby { endpoint: String },
    Streaming { endpoint: String },
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum VirtualMicState {
    Stopped,
    Ready { endpoint: String },
    Streaming { endpoint: String },
}

/// OS virtual webcam abstraction.
/// - Linux: v4l2loopback (YUYV, dynamic video_nr) + optional PipeWire Video/Source (YUY2)
/// - Windows 11: IMFCreateVirtualCamera (user-mode Frame Server, YUY2/NV12)
pub trait VirtualCameraBackend: Send {
    fn start(&mut self, cfg: VideoCanvasConfig) -> Result<VirtualCameraState, PlatformError>;
    fn push_yuyv_frame(&mut self, yuyv: &[u8]) -> Result<(), PlatformError>;
    fn stop(&mut self);
    fn state(&self) -> VirtualCameraState;
}

/// OS virtual microphone abstraction.
/// - Linux: PipeWire Audio/Source (48 kHz mono s16le) with PulseAudio pipe-source fallback
/// - Windows 11: Signed WDK/SysVAD virtual audio driver endpoint (48 kHz mono s16le)
pub trait VirtualMicBackend: Send {
    fn start(&mut self) -> Result<VirtualMicState, PlatformError>;
    fn push_pcm_s16le_mono(&mut self, pcm: &[u8]) -> Result<(), PlatformError>;
    fn stop(&mut self);
    fn state(&self) -> VirtualMicState;
}

pub trait PlatformBackend: Send + Sync {
    fn os_name(&self) -> &'static str;
    fn state_dir(&self) -> PathBuf;
    fn recordings_dir(&self) -> PathBuf;
    fn default_gateway_ipv4(&self) -> Option<String>;
    fn doctor_checks(&self) -> Vec<HealthCheck>;
}
