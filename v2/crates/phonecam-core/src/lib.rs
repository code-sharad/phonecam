//! Shared core logic for PhoneCam v2: preferences, pairing store,
//! deterministic session state machine, diagnostics model, and OS backend traits.

pub mod doctor;
pub mod pairing;
pub mod platform;
pub mod prefs;
pub mod session;

pub use doctor::{CheckStatus, HealthCheck};
pub use pairing::{
    PairedDevice, PairedStore, PairingError, constant_time_eq, sha256_hex, valid_pair_code,
    valid_sha256,
};
pub use platform::{
    PlatformBackend, VideoCanvasConfig, VirtualCameraBackend, VirtualCameraState,
    VirtualMicBackend, VirtualMicState,
};
pub use prefs::{MonitorMode, Preferences, TransportKind};
pub use session::{SessionEvent, SessionPhase, SessionState, TransitionError};
