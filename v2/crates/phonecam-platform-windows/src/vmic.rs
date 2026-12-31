//! Windows 11 virtual microphone contract (signed WDK/SysVAD audio driver).
//!
//! Windows provides no user-mode API equivalent to `IMFCreateVirtualCamera` or PipeWire
//! `pw-cat` for creating a system microphone endpoint. Production PhoneCam ships a
//! signed MIT-licensed WDK/SysVAD driver (`PhoneCamVirtualAudioDriver`) exposing a
//! 48 kHz mono `s16le` capture endpoint named `PhoneCam Mic`.

use crate::VIRTUAL_MIC_FRIENDLY_NAME;
#[cfg(target_os = "windows")]
use crate::{VIRTUAL_MIC_DRIVER_ID, WindowsPlatform};
use phonecam_core::platform::PlatformError;
use phonecam_core::{VirtualMicBackend, VirtualMicState};

pub const SHARED_AUDIO_RING_NAME: &str = "Local\\PhoneCamVirtualMicRingV1";
pub const SAMPLE_RATE_HZ: u32 = 48_000;
pub const CHANNELS: u16 = 1;
pub const BITS_PER_SAMPLE: u16 = 16;

#[derive(Debug, Default)]
pub struct WindowsVirtualMic {
    active: bool,
    streaming: bool,
}

impl WindowsVirtualMic {
    pub fn validate_pcm(pcm: &[u8]) -> Result<(), PlatformError> {
        if !pcm.len().is_multiple_of((BITS_PER_SAMPLE / 8) as usize) {
            return Err(PlatformError::Device(
                "PCM s16le buffer must be 2-byte sample-aligned".into(),
            ));
        }
        Ok(())
    }
}

impl VirtualMicBackend for WindowsVirtualMic {
    fn start(&mut self) -> Result<VirtualMicState, PlatformError> {
        #[cfg(not(target_os = "windows"))]
        {
            Err(PlatformError::Unsupported(
                "WindowsVirtualMic requires Windows 11 + signed WDK audio driver",
            ))
        }
        #[cfg(target_os = "windows")]
        {
            if !WindowsPlatform::audio_driver_installed() {
                return Err(PlatformError::Device(format!(
                    "{VIRTUAL_MIC_DRIVER_ID} is not installed (see v2/drivers/windows-audio/README.md)"
                )));
            }
            self.active = false;
            Err(PlatformError::Unsupported(
                "Driver IOCTL/shared-memory bridge not yet linked (Phase 3b on Windows WDK host)",
            ))
        }
    }

    fn push_pcm_s16le_mono(&mut self, pcm: &[u8]) -> Result<(), PlatformError> {
        Self::validate_pcm(pcm)?;
        if !self.active {
            return Err(PlatformError::Device(format!(
                "{VIRTUAL_MIC_FRIENDLY_NAME} virtual mic is not active"
            )));
        }
        self.streaming = true;
        Ok(())
    }

    fn stop(&mut self) {
        self.active = false;
        self.streaming = false;
    }

    fn state(&self) -> VirtualMicState {
        if !self.active {
            VirtualMicState::Stopped
        } else if self.streaming {
            VirtualMicState::Streaming {
                endpoint: VIRTUAL_MIC_FRIENDLY_NAME.to_string(),
            }
        } else {
            VirtualMicState::Ready {
                endpoint: VIRTUAL_MIC_FRIENDLY_NAME.to_string(),
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn windows_vmic_validates_sample_alignment() {
        assert!(WindowsVirtualMic::validate_pcm(&[0, 0, 1, 2]).is_ok());
        assert!(WindowsVirtualMic::validate_pcm(&[0, 1, 2]).is_err());
    }
}
