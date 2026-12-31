//! Linux platform backend for PhoneCam v2 (distro-agnostic: Arch, Debian/Ubuntu, Fedora).
//!
//! - `LinuxPlatform`: dynamic `v4l2loopback` discovery (never hardcoded to `/dev/video2`),
//!   `YUYV` format header builder, `/proc/net/route` gateway lookup, XDG paths, `doctor`.
//! - `LinuxVirtualCam`: keeps `/dev/videoN` open in `YUYV` continuously (standby frame when idle,
//!   live frame when streaming) + optional user-space PipeWire `Video/Source` (`YUY2`).
//! - `LinuxVirtualMic`: real non-monitor PipeWire `Audio/Source` (`PhoneCam Mic`, 48 kHz mono
//!   `s16le`) via `pw-cat` (`F_SETPIPE_SZ=4096`), no fake speaker sink, auto-cleanup on exit.

#![cfg(target_os = "linux")]

pub mod vcam;
pub mod vmic;

pub use vcam::LinuxVirtualCam;
pub use vmic::LinuxVirtualMic;

use phonecam_core::{HealthCheck, PlatformBackend};
use std::fs;
use std::path::{Path, PathBuf};

#[cfg(target_os = "linux")]
fn stop_child_with_parent(command: &mut std::process::Command) {
    use std::os::unix::process::CommandExt;

    let parent = std::process::id() as libc::pid_t;
    // This callback runs between fork and exec. Use only direct system calls and
    // OS errors, since other threads may have held locks when fork ran.
    #[allow(unsafe_code)]
    unsafe {
        command.pre_exec(move || {
            if libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGKILL) < 0 {
                return Err(std::io::Error::last_os_error());
            }
            if libc::getppid() != parent {
                return Err(std::io::Error::from_raw_os_error(libc::ESRCH));
            }
            Ok(())
        });
    }
}

pub const V4L2_BUF_TYPE_VIDEO_OUTPUT: u32 = 2;
pub const V4L2_FIELD_NONE: u32 = 1;
pub const V4L2_PIX_FMT_YUYV: u32 = 0x5659_5559;
pub const V4L2_COLORSPACE_SRGB: u32 = 8;
pub const VIDIOC_S_FMT: u64 = 0xC0D0_5605;

#[derive(Debug, Default)]
pub struct LinuxPlatform;

impl LinuxPlatform {
    pub fn find_v4l2_device_in(sys_root: &Path, dev_root: &Path) -> Option<PathBuf> {
        let mut preferred = Vec::new();
        let mut others = Vec::new();
        let entries = fs::read_dir(sys_root).ok()?;
        let mut paths: Vec<_> = entries.filter_map(Result::ok).map(|e| e.path()).collect();
        paths.sort();
        for entry in paths {
            let Some(name_os) = entry.file_name() else {
                continue;
            };
            let Some(dev_name) = name_os.to_str() else {
                continue;
            };
            if !dev_name.starts_with("video")
                || dev_name.len() <= 5
                || !dev_name[5..].bytes().all(|b| b.is_ascii_digit())
            {
                continue;
            }
            let dev_path = dev_root.join(dev_name);
            if !dev_path.exists() {
                continue;
            }
            let card = fs::read_to_string(entry.join("name"))
                .unwrap_or_default()
                .trim()
                .to_ascii_lowercase();
            if card.contains("phonecam") {
                preferred.push(dev_path);
            } else {
                others.push(dev_path);
            }
        }
        preferred.into_iter().next().or_else(|| others.into_iter().next())
    }

    /// Pack Linux `struct v4l2_format` (208 bytes on x86-64) for `YUYV` output.
    pub fn build_v4l2_yuyv_format(width: u32, height: u32) -> [u8; 208] {
        let mut buf = [0u8; 208];
        let bpl = width.saturating_mul(2);
        let sizeimage = bpl.saturating_mul(height);
        buf[0..4].copy_from_slice(&V4L2_BUF_TYPE_VIDEO_OUTPUT.to_le_bytes());
        buf[8..12].copy_from_slice(&width.to_le_bytes());
        buf[12..16].copy_from_slice(&height.to_le_bytes());
        buf[16..20].copy_from_slice(&V4L2_PIX_FMT_YUYV.to_le_bytes());
        buf[20..24].copy_from_slice(&V4L2_FIELD_NONE.to_le_bytes());
        buf[24..28].copy_from_slice(&bpl.to_le_bytes());
        buf[28..32].copy_from_slice(&sizeimage.to_le_bytes());
        buf[32..36].copy_from_slice(&V4L2_COLORSPACE_SRGB.to_le_bytes());
        buf
    }

    pub fn has_binary(name: &str) -> bool {
        let Some(path_env) = std::env::var_os("PATH") else {
            return false;
        };
        std::env::split_paths(&path_env).any(|dir| dir.join(name).is_file())
    }

    pub fn parse_proc_net_route_gateway(contents: &str) -> Option<String> {
        for line in contents.lines().skip(1) {
            let mut cols = line.split_whitespace();
            let _iface = cols.next()?;
            let dest = cols.next()?;
            let gw = cols.next()?;
            if dest == "00000000" && gw.len() == 8 && gw != "00000000" {
                let raw = u32::from_str_radix(gw, 16).ok()?;
                let octets = raw.to_ne_bytes();
                return Some(format!(
                    "{}.{}.{}.{}",
                    octets[0], octets[1], octets[2], octets[3]
                ));
            }
        }
        None
    }
}

impl PlatformBackend for LinuxPlatform {
    fn os_name(&self) -> &'static str {
        "linux"
    }

    fn state_dir(&self) -> PathBuf {
        if let Some(xdg) = std::env::var_os("XDG_STATE_HOME") {
            return PathBuf::from(xdg).join("phonecam");
        }
        let home = std::env::var_os("HOME").unwrap_or_else(|| ".".into());
        PathBuf::from(home).join(".local/state/phonecam")
    }

    fn recordings_dir(&self) -> PathBuf {
        let home = std::env::var_os("HOME").unwrap_or_else(|| ".".into());
        PathBuf::from(home).join("Videos/PhoneCam")
    }

    fn default_gateway_ipv4(&self) -> Option<String> {
        let raw = fs::read_to_string("/proc/net/route").ok()?;
        Self::parse_proc_net_route_gateway(&raw)
    }

    fn doctor_checks(&self) -> Vec<HealthCheck> {
        let mut checks = Vec::new();
        match Self::find_v4l2_device_in(
            Path::new("/sys/devices/virtual/video4linux"),
            Path::new("/dev"),
        ) {
            Some(dev) => checks.push(HealthCheck::ok(
                "virtual_camera_v4l2",
                format!("v4l2loopback available at {}", dev.display()),
            )),
            None => checks.push(HealthCheck::warn(
                "virtual_camera_v4l2",
                "v4l2loopback virtual camera device not found",
                "Install v4l2loopback-dkms and load it with exclusive_caps=1 card_label=\"PhoneCam\"",
            )),
        }
        if Self::has_binary("pw-cat") {
            checks.push(HealthCheck::ok(
                "virtual_mic",
                "PipeWire pw-cat available for PhoneCam Mic",
            ));
        } else if Self::has_binary("pactl") {
            checks.push(HealthCheck::warn(
                "virtual_mic",
                "pw-cat missing; will fall back to PulseAudio module-pipe-source",
                "Install pipewire-bin / pipewire-utils for crash-safe virtual microphone support",
            ));
        } else {
            checks.push(HealthCheck::fail(
                "virtual_mic",
                "Neither pw-cat nor pactl found",
                "Install pipewire and pulseaudio-utils",
            ));
        }
        if Self::has_binary("gst-launch-1.0") {
            checks.push(HealthCheck::ok(
                "virtual_camera_pipewire",
                "GStreamer available for user-space PipeWire Video/Source",
            ));
        } else {
            checks.push(HealthCheck::warn(
                "virtual_camera_pipewire",
                "gst-launch-1.0 not installed (optional)",
                "Install gstreamer pipewire plugin for native PipeWire/portal camera apps",
            ));
        }
        if Self::has_binary("ffmpeg") {
            checks.push(HealthCheck::ok("ffmpeg", "FFmpeg available"));
        } else {
            checks.push(HealthCheck::fail(
                "ffmpeg",
                "FFmpeg missing",
                "Install ffmpeg for video decoding and MP4 muxing",
            ));
        }
        checks
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn v4l2_yuyv_layout_matches_linux_abi() {
        let raw = LinuxPlatform::build_v4l2_yuyv_format(1920, 1080);
        assert_eq!(
            u32::from_le_bytes([raw[0], raw[1], raw[2], raw[3]]),
            V4L2_BUF_TYPE_VIDEO_OUTPUT
        );
        assert_eq!(u32::from_le_bytes([raw[8], raw[9], raw[10], raw[11]]), 1920);
        assert_eq!(
            u32::from_le_bytes([raw[12], raw[13], raw[14], raw[15]]),
            1080
        );
        assert_eq!(
            u32::from_le_bytes([raw[16], raw[17], raw[18], raw[19]]),
            V4L2_PIX_FMT_YUYV
        );
        assert_eq!(
            u32::from_le_bytes([raw[28], raw[29], raw[30], raw[31]]),
            1920 * 1080 * 2
        );
    }

    #[test]
    fn parse_proc_net_route_extracts_default_gateway() {
        let sample = "\
Iface\tDestination\tGateway\tFlags\tRefCnt\tUse\tMetric\tMask\n\
wlo1\t00000000\t010200C0\t0003\t0\t0\t600\t00000000\n";
        let gw = LinuxPlatform::parse_proc_net_route_gateway(sample);
        if cfg!(target_endian = "little") {
            assert_eq!(gw.as_deref(), Some("192.0.2.1"));
        }
    }
}
