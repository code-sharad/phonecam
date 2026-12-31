//! Windows 11 user-mode virtual camera contract (`IMFCreateVirtualCamera`).
//!
//! Windows 11 (build >= 22000) registers software cameras in user mode through
//! the Media Foundation Frame Server without requiring a kernel driver or test-signing.
//! The companion COM `IMFMediaSource` DLL registers under `MFVirtualCameraType_SoftwareCameraSource`
//! with `MFVirtualCameraAccess_CurrentUser` and accepts packed `YUY2` frames matching
//! `VideoCanvasConfig`.

use crate::VIRTUAL_CAM_FRIENDLY_NAME;
#[cfg(target_os = "windows")]
use crate::WindowsPlatform;
use phonecam_core::platform::PlatformError;
use phonecam_core::{VideoCanvasConfig, VirtualCameraBackend, VirtualCameraState};

pub const SHARED_FRAME_SECTION_NAME: &str = "Local\\PhoneCamVirtualCamFrameV1";

#[derive(Debug, Default)]
pub struct WindowsVirtualCam {
    cfg: Option<VideoCanvasConfig>,
    frame_bytes: usize,
    active: bool,
    streaming: bool,
}

impl WindowsVirtualCam {
    pub fn canvas(&self) -> Option<VideoCanvasConfig> {
        self.cfg
    }

    pub fn expected_frame_bytes(cfg: VideoCanvasConfig) -> usize {
        (cfg.width as usize)
            .saturating_mul(cfg.height as usize)
            .saturating_mul(2) // YUY2 packed 4:2:2
    }

    pub fn validate_config(cfg: VideoCanvasConfig) -> Result<(), PlatformError> {
        if cfg.width == 0 || cfg.height == 0 || !cfg.width.is_multiple_of(2) || cfg.fps == 0 {
            return Err(PlatformError::Device(format!(
                "invalid Windows YUY2 canvas {}x{} @ {} fps",
                cfg.width, cfg.height, cfg.fps
            )));
        }
        Ok(())
    }
}

impl VirtualCameraBackend for WindowsVirtualCam {
    fn start(&mut self, cfg: VideoCanvasConfig) -> Result<VirtualCameraState, PlatformError> {
        Self::validate_config(cfg)?;
        #[cfg(not(target_os = "windows"))]
        {
            Err(PlatformError::Unsupported(
                "WindowsVirtualCam requires Windows 11 (IMFCreateVirtualCamera)",
            ))
        }
        #[cfg(target_os = "windows")]
        {
            let build = WindowsPlatform::current_os_build().unwrap_or(0);
            if !WindowsPlatform::supports_user_mode_virtual_camera(build) {
                return Err(PlatformError::Unsupported(
                    "IMFCreateVirtualCamera requires Windows 11 build 22000+",
                ));
            }
            // COM activation against the packaged `PhoneCamMfSource.dll` CLSID will
            // write YUY2 frames into `SHARED_FRAME_SECTION_NAME` once built with MSVC/WinSDK.
            self.cfg = Some(cfg);
            self.frame_bytes = Self::expected_frame_bytes(cfg);
            self.active = false;
            Err(PlatformError::Unsupported(
                "PhoneCamMfSource.dll COM server not yet built (see v2/drivers/windows-audio/README.md)",
            ))
        }
    }

    fn push_yuyv_frame(&mut self, yuyv: &[u8]) -> Result<(), PlatformError> {
        if !self.active {
            return Err(PlatformError::Device(format!(
                "{VIRTUAL_CAM_FRIENDLY_NAME} virtual camera is not active"
            )));
        }
        if yuyv.len() != self.frame_bytes {
            return Err(PlatformError::Device(format!(
                "expected {} YUY2 bytes, got {}",
                self.frame_bytes,
                yuyv.len()
            )));
        }
        self.streaming = true;
        Ok(())
    }

    fn stop(&mut self) {
        self.active = false;
        self.streaming = false;
    }

    fn state(&self) -> VirtualCameraState {
        if !self.active {
            VirtualCameraState::Stopped
        } else if self.streaming {
            VirtualCameraState::Streaming {
                endpoint: VIRTUAL_CAM_FRIENDLY_NAME.to_string(),
            }
        } else {
            VirtualCameraState::Standby {
                endpoint: VIRTUAL_CAM_FRIENDLY_NAME.to_string(),
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn windows_vcam_validates_even_yuy2_dimensions() {
        assert!(WindowsVirtualCam::validate_config(VideoCanvasConfig::default()).is_ok());
        assert!(
            WindowsVirtualCam::validate_config(VideoCanvasConfig {
                width: 1281,
                height: 720,
                fps: 30,
            })
            .is_err()
        );
        assert_eq!(
            WindowsVirtualCam::expected_frame_bytes(VideoCanvasConfig::default()),
            1920 * 1080 * 2
        );
    }
}
