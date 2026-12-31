use phonecam_proto::is_same_rotation_parity;
use thiserror::Error;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SessionPhase {
    Idle,
    Connecting,
    Preview,
    Recording,
    Stopping,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SessionEvent {
    BeginConnect,
    PreviewStarted,
    RecordStarted,
    RequestStop,
    Stopped,
    Failed,
    Rotate(u16),
}

#[derive(Debug, Error, PartialEq, Eq)]
pub enum TransitionError {
    #[error("invalid transition {event:?} while in {phase:?}")]
    InvalidTransition {
        phase: SessionPhase,
        event: SessionEvent,
    },
    #[error("cross-parity rotation ({from} -> {to}) is not allowed while recording")]
    RotationRestartBlocked { from: u16, to: u16 },
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SessionState {
    pub phase: SessionPhase,
    pub rotation: u16,
    pub virtual_devices_active: bool,
    pub last_error: Option<String>,
}

impl Default for SessionState {
    fn default() -> Self {
        Self {
            phase: SessionPhase::Idle,
            rotation: 0,
            virtual_devices_active: true,
            last_error: None,
        }
    }
}

impl SessionState {
    pub fn apply(&mut self, event: SessionEvent) -> Result<bool, TransitionError> {
        // Returns true when caller must restart preview stream (cross-parity rotation).
        match (self.phase, event) {
            (SessionPhase::Idle, SessionEvent::BeginConnect) => {
                self.phase = SessionPhase::Connecting;
                self.last_error = None;
                Ok(false)
            }
            (SessionPhase::Connecting, SessionEvent::PreviewStarted) => {
                self.phase = SessionPhase::Preview;
                Ok(false)
            }
            (SessionPhase::Connecting, SessionEvent::RecordStarted) => {
                self.phase = SessionPhase::Recording;
                Ok(false)
            }
            (SessionPhase::Preview | SessionPhase::Recording | SessionPhase::Connecting, SessionEvent::RequestStop) => {
                self.phase = SessionPhase::Stopping;
                Ok(false)
            }
            (SessionPhase::Stopping | SessionPhase::Connecting, SessionEvent::Stopped) => {
                self.phase = SessionPhase::Idle;
                Ok(false)
            }
            (_, SessionEvent::Failed) => {
                self.phase = SessionPhase::Idle;
                Ok(false)
            }
            (SessionPhase::Idle, SessionEvent::Rotate(deg)) => {
                self.rotation = deg;
                Ok(false)
            }
            (SessionPhase::Preview, SessionEvent::Rotate(deg)) => {
                let restart = !is_same_rotation_parity(self.rotation, deg);
                self.rotation = deg;
                Ok(restart)
            }
            (SessionPhase::Recording, SessionEvent::Rotate(deg)) => {
                if !is_same_rotation_parity(self.rotation, deg) {
                    return Err(TransitionError::RotationRestartBlocked {
                        from: self.rotation,
                        to: deg,
                    });
                }
                self.rotation = deg;
                Ok(false)
            }
            (phase, event) => Err(TransitionError::InvalidTransition { phase, event }),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rotation_parity_rules_during_preview_and_record() -> Result<(), TransitionError> {
        let mut s = SessionState::default();
        assert!(!s.apply(SessionEvent::BeginConnect)?);
        assert!(!s.apply(SessionEvent::PreviewStarted)?);
        assert!(!s.apply(SessionEvent::Rotate(180))?); // same parity: live flip
        assert!(s.apply(SessionEvent::Rotate(90))?); // cross parity: restart preview
        assert!(!s.apply(SessionEvent::RequestStop)?);
        assert!(!s.apply(SessionEvent::Stopped)?);

        assert!(!s.apply(SessionEvent::BeginConnect)?);
        assert!(!s.apply(SessionEvent::RecordStarted)?);
        assert!(!s.apply(SessionEvent::Rotate(270))?); // same parity: live flip allowed
        assert_eq!(
            s.apply(SessionEvent::Rotate(0)),
            Err(TransitionError::RotationRestartBlocked { from: 270, to: 0 })
        );
        Ok(())
    }
}
