use phonecam_proto::{Lens, Quality};
use serde::{Deserialize, Serialize};
use std::fs;
use std::io;
use std::path::Path;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum TransportKind {
    Companion,
    Usb,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum MonitorMode {
    Off,
    Meter,
    Listen,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Preferences {
    pub lens: Lens,
    pub rotation: u16,
    pub rear_rotation: u16,
    pub front_rotation: u16,
    pub auto_rotate: bool,
    pub use_phone_mic: bool,
    pub quality: Quality,
    pub bitrate_mbps: u32,
    pub monitor: MonitorMode,
    pub transport: TransportKind,
    pub virtual_cam_enabled: bool,
    pub virtual_mic_enabled: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_companion_addr: Option<String>,
}

impl Default for Preferences {
    fn default() -> Self {
        Self {
            lens: Lens::Back,
            rotation: 0,
            rear_rotation: 0,
            front_rotation: 0,
            auto_rotate: false,
            use_phone_mic: true,
            quality: Quality::P1080,
            bitrate_mbps: 16,
            monitor: MonitorMode::Meter,
            transport: TransportKind::Companion,
            virtual_cam_enabled: true,
            virtual_mic_enabled: true,
            last_companion_addr: None,
        }
    }
}

impl Preferences {
    pub const FILE_NAME: &'static str = "preferences.json";

    /// Load persisted preferences from `state_dir/preferences.json`, falling back
    /// to safe defaults if missing or unreadable.
    pub fn load(state_dir: &Path) -> Self {
        let path = state_dir.join(Self::FILE_NAME);
        let Ok(raw) = fs::read_to_string(path) else {
            return Self::default();
        };
        serde_json::from_str::<Self>(&raw)
            .unwrap_or_default()
            .sanitized_for_load()
    }

    /// Persist preferences atomically with private file permissions (`0600` on Unix).
    pub fn save(&self, state_dir: &Path) -> Result<(), io::Error> {
        crate::pairing::ensure_private_dir(state_dir)?;
        let path = state_dir.join(Self::FILE_NAME);
        let bytes = serde_json::to_vec_pretty(self)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
        crate::pairing::write_private_atomic(&path, &bytes)
    }

    /// Never auto-restore speaker monitoring to avoid startling feedback on launch.
    pub fn sanitized_for_load(mut self) -> Self {
        if self.monitor == MonitorMode::Listen {
            self.monitor = MonitorMode::Meter;
        }
        if !matches!(self.rotation, 0 | 90 | 180 | 270) {
            self.rotation = 0;
        }
        if !matches!(self.bitrate_mbps, 4 | 8 | 12 | 16 | 24) {
            self.bitrate_mbps = 16;
        }
        self
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn defaults_enable_virtual_devices_and_sanitize_listen() {
        let prefs = Preferences::default();
        assert!(prefs.virtual_cam_enabled);
        assert!(prefs.virtual_mic_enabled);
        assert_eq!(prefs.transport, TransportKind::Companion);

        let noisy = Preferences {
            monitor: MonitorMode::Listen,
            rotation: 45,
            bitrate_mbps: 99,
            ..Preferences::default()
        }
        .sanitized_for_load();
        assert_eq!(noisy.monitor, MonitorMode::Meter);
        assert_eq!(noisy.rotation, 0);
        assert_eq!(noisy.bitrate_mbps, 16);
    }

    #[test]
    fn preferences_persist_atomically_and_sanitize_on_load() -> Result<(), Box<dyn std::error::Error>>
    {
        let dir = std::env::temp_dir().join(format!(
            "phonecam-prefs-test-{}",
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)?
                .as_nanos()
        ));
        let missing = Preferences::load(&dir);
        assert!(missing.virtual_cam_enabled);
        assert!(missing.virtual_mic_enabled);

        let prefs = Preferences {
            lens: Lens::Front,
            rotation: 90,
            bitrate_mbps: 24,
            monitor: MonitorMode::Listen,
            virtual_cam_enabled: false,
            ..Preferences::default()
        };
        prefs.save(&dir)?;
        let loaded = Preferences::load(&dir);
        assert_eq!(loaded.lens, Lens::Front);
        assert_eq!(loaded.rotation, 90);
        assert_eq!(loaded.bitrate_mbps, 24);
        assert_eq!(loaded.monitor, MonitorMode::Meter);
        assert!(!loaded.virtual_cam_enabled);
        let _ = fs::remove_dir_all(&dir);
        Ok(())
    }
}
