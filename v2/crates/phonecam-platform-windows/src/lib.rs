//! Windows 11 platform backend for PhoneCam v2.
//!
//! - Virtual camera: Windows 11 (`build >= 22000`) user-mode **`IMFCreateVirtualCamera`**
//!   (Media Foundation Frame Server, `YUY2` / `NV12`, zero kernel driver required).
//! - Virtual microphone: signed WDK/SysVAD virtual audio driver (`PhoneCamVirtualAudioDriver`,
//!   MIT fork of `VirtualDrivers/Virtual-Audio-Driver`, Attestation/WHQL signed).
//!
//! Shared pure logic and contracts compile and test on both Linux and Windows CI;
//! Win32 API calls are gated behind `#[cfg(target_os = "windows")]`.

pub mod vcam;
pub mod vmic;

pub use vcam::WindowsVirtualCam;
pub use vmic::WindowsVirtualMic;

use phonecam_core::{HealthCheck, PlatformBackend};
use std::path::PathBuf;

pub const WINDOWS_11_MIN_BUILD: u32 = 22_000;
pub const VIRTUAL_CAM_FRIENDLY_NAME: &str = "PhoneCam";
pub const VIRTUAL_MIC_FRIENDLY_NAME: &str = "PhoneCam Mic";
pub const VIRTUAL_MIC_DRIVER_ID: &str = "PhoneCamVirtualAudioDriver";

#[derive(Debug, Default)]
pub struct WindowsPlatform;

impl WindowsPlatform {
    pub fn supports_user_mode_virtual_camera(build_number: u32) -> bool {
        build_number >= WINDOWS_11_MIN_BUILD
    }

    pub fn format_checks(
        build_number: Option<u32>,
        audio_driver_installed: bool,
    ) -> Vec<HealthCheck> {
        let mut checks = Vec::new();
        match build_number {
            Some(b) if Self::supports_user_mode_virtual_camera(b) => {
                checks.push(HealthCheck::ok(
                    "virtual_camera_win11",
                    format!("Windows build {b} supports IMFCreateVirtualCamera (user-mode YUY2)"),
                ));
            }
            Some(b) => {
                checks.push(HealthCheck::fail(
                    "virtual_camera_win11",
                    format!("Windows build {b} is below Windows 11 ({WINDOWS_11_MIN_BUILD})"),
                    "Upgrade to Windows 11 (22000+) for the driverless virtual camera",
                ));
            }
            None => {
                checks.push(HealthCheck::warn(
                    "virtual_camera_win11",
                    "Windows build check runs only on Windows hosts",
                    "Run phonecam-v2 doctor on Windows 11",
                ));
            }
        }
        if audio_driver_installed {
            checks.push(HealthCheck::ok(
                "virtual_mic_driver",
                format!("{VIRTUAL_MIC_DRIVER_ID} installed ({VIRTUAL_MIC_FRIENDLY_NAME})"),
            ));
        } else {
            checks.push(HealthCheck::warn(
                "virtual_mic_driver",
                "Signed PhoneCam virtual audio driver not detected",
                "Install PhoneCamVirtualAudioDriver MSI (see v2/drivers/windows-audio/README.md)",
            ));
        }
        checks
    }

    #[cfg(target_os = "windows")]
    pub fn current_os_build() -> Option<u32> {
        use std::ptr;
        use windows_sys::Win32::Foundation::ERROR_SUCCESS;
        use windows_sys::Win32::System::Registry::{
            HKEY_LOCAL_MACHINE, RRF_RT_REG_SZ, RegGetValueW,
        };

        let subkey: Vec<u16> = r"SOFTWARE\Microsoft\Windows NT\CurrentVersion"
            .encode_utf16()
            .chain([0])
            .collect();
        let value: Vec<u16> = "CurrentBuildNumber".encode_utf16().chain([0]).collect();
        let mut buffer = [0u16; 16];
        let mut size = std::mem::size_of_val(&buffer) as u32;
        // Both inputs are null-terminated and size describes the stack buffer in bytes.
        #[allow(unsafe_code)]
        let status = unsafe {
            RegGetValueW(
                HKEY_LOCAL_MACHINE,
                subkey.as_ptr(),
                value.as_ptr(),
                RRF_RT_REG_SZ,
                ptr::null_mut(),
                buffer.as_mut_ptr().cast(),
                &mut size,
            )
        };
        if status != ERROR_SUCCESS {
            return None;
        }
        let end = buffer.iter().position(|unit| *unit == 0)?;
        String::from_utf16(&buffer[..end]).ok()?.parse().ok()
    }

    #[cfg(not(target_os = "windows"))]
    pub fn current_os_build() -> Option<u32> {
        None
    }

    #[cfg(target_os = "windows")]
    pub fn audio_driver_installed() -> bool {
        let out = std::process::Command::new("pnputil")
            .args(["/enum-drivers"])
            .output();
        match out {
            Ok(res) => String::from_utf8_lossy(&res.stdout)
                .to_ascii_lowercase()
                .contains(&VIRTUAL_MIC_DRIVER_ID.to_ascii_lowercase()),
            Err(_) => false,
        }
    }

    #[cfg(not(target_os = "windows"))]
    pub fn audio_driver_installed() -> bool {
        false
    }

    #[cfg(target_os = "windows")]
    fn win32_default_gateway() -> Option<String> {
        use windows_sys::Win32::NetworkManagement::IpHelper::{GetBestRoute, MIB_IPFORWARDROW};
        // SAFETY: zeroed `MIB_IPFORWARDROW` is valid POD; `GetBestRoute` fills it for destination 0.0.0.0.
        #[allow(unsafe_code)]
        unsafe {
            let mut row: MIB_IPFORWARDROW = std::mem::zeroed();
            if GetBestRoute(0, 0, &mut row) == 0 {
                let bytes = row.dwForwardNextHop.to_ne_bytes();
                if bytes != [0, 0, 0, 0] {
                    return Some(format!(
                        "{}.{}.{}.{}",
                        bytes[0], bytes[1], bytes[2], bytes[3]
                    ));
                }
            }
        }
        None
    }
}

impl PlatformBackend for WindowsPlatform {
    fn os_name(&self) -> &'static str {
        "windows"
    }

    fn state_dir(&self) -> PathBuf {
        let base = std::env::var_os("LOCALAPPDATA")
            .or_else(|| std::env::var_os("APPDATA"))
            .unwrap_or_else(|| ".".into());
        PathBuf::from(base).join("PhoneCam")
    }

    fn recordings_dir(&self) -> PathBuf {
        let base = std::env::var_os("USERPROFILE").unwrap_or_else(|| ".".into());
        PathBuf::from(base).join("Videos").join("PhoneCam")
    }

    fn default_gateway_ipv4(&self) -> Option<String> {
        #[cfg(target_os = "windows")]
        {
            Self::win32_default_gateway()
        }
        #[cfg(not(target_os = "windows"))]
        {
            None
        }
    }

    fn doctor_checks(&self) -> Vec<HealthCheck> {
        Self::format_checks(Self::current_os_build(), Self::audio_driver_installed())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn win11_virtual_camera_gate() {
        assert!(!WindowsPlatform::supports_user_mode_virtual_camera(19_045));
        assert!(WindowsPlatform::supports_user_mode_virtual_camera(22_000));
        assert!(WindowsPlatform::supports_user_mode_virtual_camera(26_100));
        let ok_checks = WindowsPlatform::format_checks(Some(26_100), true);
        assert_eq!(ok_checks[0].status, phonecam_core::CheckStatus::Ok);
        assert_eq!(ok_checks[1].status, phonecam_core::CheckStatus::Ok);
        let win10_checks = WindowsPlatform::format_checks(Some(19_045), false);
        assert_eq!(win10_checks[0].status, phonecam_core::CheckStatus::Fail);
        assert_eq!(win10_checks[1].status, phonecam_core::CheckStatus::Warn);
    }
}
