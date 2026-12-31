use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::BTreeMap;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Write};
use std::path::{Path, PathBuf};
use thiserror::Error;
use zeroize::Zeroizing;

#[derive(Debug, Error)]
pub enum PairingError {
    #[error("invalid SHA-256 fingerprint")]
    InvalidFingerprint,
    #[error("invalid device id")]
    InvalidDeviceId,
    #[error("pairing code must be 6 ASCII digits")]
    InvalidPairCode,
    #[error("device not found")]
    NotFound,
    #[error("corrupt paired store: {0}")]
    CorruptStore(#[from] serde_json::Error),
    #[error("I/O error: {0}")]
    Io(#[from] io::Error),
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PairedDevice {
    pub device_id: String,
    pub name: String,
    pub cert_pem: String,
    pub sha256: String,
    #[serde(default)]
    pub last_ips: Vec<String>,
    pub port: u16,
    pub paired_at: String,
}

pub fn sha256_hex(bytes: &[u8]) -> String {
    let mut hasher = Sha256::new();
    hasher.update(bytes);
    hex::encode(hasher.finalize())
}

pub fn valid_sha256(value: &str) -> bool {
    value.len() == 64
        && value
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

pub fn valid_device_id(value: &str) -> bool {
    !value.is_empty()
        && value.len() <= 64
        && value
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

pub fn valid_pair_code(code: &str) -> bool {
    let secret = Zeroizing::new(code.as_bytes().to_vec());
    secret.len() == 6 && secret.iter().all(|b| b.is_ascii_digit())
}

/// Constant-time equality comparison for secrets, pairing codes, and fingerprints.
pub fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff: u8 = 0;
    for (x, y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

#[derive(Debug)]
pub struct PairedStore {
    path: PathBuf,
    records: BTreeMap<String, PairedDevice>,
}

impl PairedStore {
    pub fn open(dir: impl AsRef<Path>) -> Result<Self, PairingError> {
        let dir = dir.as_ref();
        ensure_private_dir(dir)?;
        let path = dir.join("paired.json");
        let records = if path.exists() {
            let text = fs::read_to_string(&path)?;
            let parsed: BTreeMap<String, PairedDevice> = serde_json::from_str(&text)?;
            for (k, rec) in &parsed {
                if !valid_device_id(k) || k != &rec.device_id {
                    return Err(PairingError::InvalidDeviceId);
                }
                if !valid_sha256(&rec.sha256) {
                    return Err(PairingError::InvalidFingerprint);
                }
            }
            parsed
        } else {
            BTreeMap::new()
        };
        Ok(Self { path, records })
    }

    pub fn upsert(&mut self, device: PairedDevice) -> Result<(), PairingError> {
        if !valid_device_id(&device.device_id) {
            return Err(PairingError::InvalidDeviceId);
        }
        if !valid_sha256(&device.sha256) {
            return Err(PairingError::InvalidFingerprint);
        }
        self.update(|records| {
            records.insert(device.device_id.clone(), device);
            ((), true)
        })
    }

    pub fn remove(&mut self, device_id: &str) -> Result<bool, PairingError> {
        self.update(|records| {
            let removed = records.remove(device_id).is_some();
            (removed, removed)
        })
    }

    pub fn get(&self, device_id: &str) -> Option<&PairedDevice> {
        self.records.get(device_id)
    }

    pub fn primary(&self) -> Option<&PairedDevice> {
        self.records
            .values()
            .max_by(|a, b| a.paired_at.cmp(&b.paired_at))
    }

    pub fn all(&self) -> Vec<&PairedDevice> {
        self.records.values().collect()
    }

    fn update<T>(
        &mut self,
        edit: impl FnOnce(&mut BTreeMap<String, PairedDevice>) -> (T, bool),
    ) -> Result<T, PairingError> {
        let dir = self
            .path
            .parent()
            .ok_or(io::Error::other("missing paired-store directory"))?;
        let _lock = lock_state_file(&dir.join("paired.lock"))?;
        let mut current = Self::open(dir)?;
        let (result, changed) = edit(&mut current.records);
        if changed {
            let data = serde_json::to_vec_pretty(&current.records)?;
            write_private_atomic(&self.path, &data)?;
        }
        self.records = current.records;
        Ok(result)
    }
}

pub fn ensure_private_dir(dir: &Path) -> io::Result<()> {
    fs::create_dir_all(dir)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(dir, fs::Permissions::from_mode(0o700))?;
    }
    Ok(())
}

/// Obtain an exclusive process lock for a state transaction.
pub fn lock_state_file(path: &Path) -> io::Result<File> {
    let mut opts = OpenOptions::new();
    opts.read(true).write(true).create(true).truncate(false);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.mode(0o600);
    }
    let file = opts.open(path)?;
    file.lock()?;
    Ok(file)
}

pub fn write_private_atomic(path: &Path, data: &[u8]) -> io::Result<()> {
    let parent = path
        .parent()
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "path has no parent"))?;
    ensure_private_dir(parent)?;
    let name = path
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("phonecam");
    let _lock = lock_state_file(&parent.join(format!(".{name}.write.lock")))?;
    let tmp = parent.join(format!(".{name}.tmp"));
    let mut opts = OpenOptions::new();
    opts.write(true).create(true).truncate(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.mode(0o600);
    }
    let mut file = opts.open(&tmp)?;
    file.write_all(data)?;
    file.sync_all()?;
    drop(file);
    fs::rename(&tmp, path)?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pairing_validation_and_constant_time_eq() {
        assert!(valid_pair_code("123456"));
        assert!(!valid_pair_code("12345"));
        assert!(!valid_pair_code("12345a"));
        assert!(valid_sha256(&"a".repeat(64)));
        assert!(!valid_sha256(&"A".repeat(64)));
        assert!(!valid_sha256("short"));
        assert!(constant_time_eq(b"secret", b"secret"));
        assert!(!constant_time_eq(b"secret", b"secreT"));
        assert!(!constant_time_eq(b"short", b"longer"));
    }

    #[test]
    fn paired_store_round_trip() -> Result<(), Box<dyn std::error::Error>> {
        let dir = std::env::temp_dir().join(format!("phonecam-store-test-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let mut store = PairedStore::open(&dir)?;
        let fp = sha256_hex(b"mock-cert");
        store.upsert(PairedDevice {
            device_id: "phone1".to_string(),
            name: "Pixel".to_string(),
            cert_pem: "-----BEGIN CERTIFICATE-----\nMOCK\n-----END CERTIFICATE-----\n".to_string(),
            sha256: fp.clone(),
            last_ips: vec!["192.0.2.1".to_string()],
            port: 42100,
            paired_at: "2026-12-31T00:00:00Z".to_string(),
        })?;
        let reloaded = PairedStore::open(&dir)?;
        let dev = reloaded.primary().ok_or("expected primary paired device")?;
        assert_eq!(dev.sha256, fp);
        assert_eq!(dev.name, "Pixel");
        let _ = fs::remove_dir_all(&dir);
        Ok(())
    }
}
