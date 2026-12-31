//! PhoneCam Companion Protocol v1 framing, message types, and validation.
//!
//! Pure, zero-IO crate verified directly against `proto/v1/*.json` golden vectors
//! shared with Android (`android/`) and v1 desktop workers (`desktop/`).

use serde::{Deserialize, Serialize};
use std::io::{self, Read};
use thiserror::Error;

pub const PROTOCOL_VERSION: u32 = 1;
pub const DEFAULT_PORT: u16 = 42100;
pub const HEADER_SIZE: usize = 13;
pub const MAX_PAYLOAD: usize = 8 * 1024 * 1024;
pub const HEARTBEAT_INTERVAL_MS: u64 = 2_000;
pub const READ_TIMEOUT_MS: u64 = 12_000;
pub const AUDIO_SAMPLE_RATE: u32 = 48_000;
pub const AUDIO_CHANNELS: u8 = 1;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum MsgType {
    Ctrl = 0x01,
    Video = 0x02,
    Audio = 0x03,
    Heartbeat = 0x04,
}

impl TryFrom<u8> for MsgType {
    type Error = ProtoError;

    fn try_from(value: u8) -> Result<Self, Self::Error> {
        match value {
            0x01 => Ok(Self::Ctrl),
            0x02 => Ok(Self::Video),
            0x03 => Ok(Self::Audio),
            0x04 => Ok(Self::Heartbeat),
            other => Err(ProtoError::UnknownMsgType(other)),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Frame {
    pub msg_type: MsgType,
    pub pts_us: u64,
    pub payload: Vec<u8>,
}

#[derive(Debug, Error)]
pub enum ProtoError {
    #[error("unknown frame type: 0x{0:02x}")]
    UnknownMsgType(u8),
    #[error("payload length {0} exceeds maximum {MAX_PAYLOAD}")]
    PayloadTooLarge(usize),
    #[error("timestamp {0} exceeds signed 64-bit range")]
    TimestampOverflow(u64),
    #[error("invalid control JSON: {0}")]
    InvalidJson(#[from] serde_json::Error),
    #[error("control payload is not valid UTF-8: {0}")]
    InvalidUtf8(#[from] std::string::FromUtf8Error),
    #[error("unexpected EOF")]
    UnexpectedEof,
    #[error("I/O error: {0}")]
    Io(#[from] io::Error),
}

impl Frame {
    pub fn heartbeat() -> Self {
        Self {
            msg_type: MsgType::Heartbeat,
            pts_us: 0,
            payload: Vec::new(),
        }
    }

    pub fn ctrl(msg: &CtrlMessage) -> Result<Self, ProtoError> {
        let payload = serde_json::to_vec(msg)?;
        if payload.len() > MAX_PAYLOAD {
            return Err(ProtoError::PayloadTooLarge(payload.len()));
        }
        Ok(Self {
            msg_type: MsgType::Ctrl,
            pts_us: 0,
            payload,
        })
    }

    pub fn encode_header(&self) -> Result<[u8; HEADER_SIZE], ProtoError> {
        encode_header(self.msg_type, self.payload.len(), self.pts_us)
    }

    pub fn encode_to_vec(&self) -> Result<Vec<u8>, ProtoError> {
        let header = self.encode_header()?;
        let mut out = Vec::with_capacity(HEADER_SIZE + self.payload.len());
        out.extend_from_slice(&header);
        out.extend_from_slice(&self.payload);
        Ok(out)
    }

    pub fn parse_ctrl(&self) -> Result<CtrlMessage, ProtoError> {
        let text = String::from_utf8(self.payload.clone())?;
        Ok(serde_json::from_str(&text)?)
    }
}

pub fn encode_header(
    msg_type: MsgType,
    payload_len: usize,
    pts_us: u64,
) -> Result<[u8; HEADER_SIZE], ProtoError> {
    if payload_len > MAX_PAYLOAD {
        return Err(ProtoError::PayloadTooLarge(payload_len));
    }
    if pts_us > i64::MAX as u64 {
        return Err(ProtoError::TimestampOverflow(pts_us));
    }
    let len_u32 = payload_len as u32;
    let mut header = [0u8; HEADER_SIZE];
    header[0] = msg_type as u8;
    header[1..5].copy_from_slice(&len_u32.to_be_bytes());
    header[5..13].copy_from_slice(&pts_us.to_be_bytes());
    Ok(header)
}

pub fn decode_header(header: [u8; HEADER_SIZE]) -> Result<(MsgType, usize, u64), ProtoError> {
    let msg_type = MsgType::try_from(header[0])?;
    let payload_len = u32::from_be_bytes([header[1], header[2], header[3], header[4]]) as usize;
    if payload_len > MAX_PAYLOAD {
        return Err(ProtoError::PayloadTooLarge(payload_len));
    }
    let pts_us = u64::from_be_bytes([
        header[5], header[6], header[7], header[8], header[9], header[10], header[11], header[12],
    ]);
    if pts_us > i64::MAX as u64 {
        return Err(ProtoError::TimestampOverflow(pts_us));
    }
    Ok((msg_type, payload_len, pts_us))
}

/// Reads a single framed message from `reader`.
/// Returns `Ok(None)` on clean EOF before byte 0 of the header.
pub fn read_frame<R: Read>(reader: &mut R) -> Result<Option<Frame>, ProtoError> {
    let mut header = [0u8; HEADER_SIZE];
    match reader.read(&mut header[..1]) {
        Ok(0) => return Ok(None),
        Ok(_) => {}
        Err(err) if err.kind() == io::ErrorKind::UnexpectedEof => return Ok(None),
        Err(err) => return Err(ProtoError::Io(err)),
    }
    if let Err(err) = reader.read_exact(&mut header[1..]) {
        if err.kind() == io::ErrorKind::UnexpectedEof {
            return Err(ProtoError::UnexpectedEof);
        }
        return Err(ProtoError::Io(err));
    }
    let (msg_type, payload_len, pts_us) = decode_header(header)?;
    let mut payload = vec![0u8; payload_len];
    if payload_len > 0
        && let Err(err) = reader.read_exact(&mut payload)
    {
        if err.kind() == io::ErrorKind::UnexpectedEof {
            return Err(ProtoError::UnexpectedEof);
        }
        return Err(ProtoError::Io(err));
    }
    Ok(Some(Frame {
        msg_type,
        pts_us,
        payload,
    }))
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum StreamMode {
    Preview,
    Record,
    Test,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Lens {
    Back,
    Front,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum VideoCodec {
    H264,
    Hevc,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum Quality {
    #[serde(rename = "720")]
    P720,
    #[serde(rename = "1080")]
    P1080,
}

impl Quality {
    pub fn dimensions(self, rotation: u16) -> (u32, u32) {
        let (w, h) = match self {
            Self::P720 => (1280, 720),
            Self::P1080 => (1920, 1080),
        };
        if rotation % 180 == 0 { (w, h) } else { (h, w) }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Capabilities {
    #[serde(default)]
    pub video: Vec<String>,
    #[serde(default)]
    pub fps: u32,
    #[serde(default)]
    pub bitrates: Vec<u32>,
    #[serde(default)]
    pub audio_hz: u32,
    #[serde(default)]
    pub rotation_egl: bool,
    #[serde(default)]
    pub hevc: bool,
    #[serde(default)]
    pub studio_controls: bool,
    #[serde(default)]
    pub studio_looks: bool,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum CtrlMessage {
    Hello {
        v: u32,
        role: String,
        device_id: String,
        name: String,
    },
    HelloOk {
        v: u32,
        device_id: String,
        name: String,
        #[serde(default)]
        capabilities: Option<Capabilities>,
    },
    PairRequest {
        v: u32,
        token: String,
        device_id: String,
        name: String,
    },
    PairCode {
        v: u32,
        code: String,
        device_id: String,
        name: String,
    },
    PairOk {
        v: u32,
        device_id: String,
        name: String,
        phone_fp: String,
    },
    Start {
        mode: StreamMode,
        lens: Lens,
        rotation: u16,
        quality: Quality,
        bitrate_mbps: u32,
        fps: u32,
        audio: bool,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        codec: Option<VideoCodec>,
        #[serde(default)]
        auto_rotate: bool,
    },
    Started {
        width: u32,
        height: u32,
        fps: u32,
        audio: bool,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        codec: Option<VideoCodec>,
        #[serde(default)]
        audio_hz: u32,
        #[serde(default)]
        audio_channels: u8,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        session_id: Option<String>,
    },
    Stop,
    Stopped {
        reason: String,
        #[serde(default)]
        drained: Option<bool>,
    },
    Error {
        code: String,
        message: String,
    },
    RequestKeyframe,
    SetZoom {
        ratio: f64,
    },
    SetExposure {
        ev: i32,
    },
    SetTorch {
        enabled: bool,
    },
    SetLock {
        locked: bool,
    },
    SetMirror {
        enabled: bool,
    },
    SetRotation {
        rotation: u16,
    },
    SetAutoRotate {
        enabled: bool,
    },
    SetFocus {
        #[serde(default, skip_serializing_if = "Option::is_none")]
        x: Option<f64>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        y: Option<f64>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        reset: Option<bool>,
    },
    SetLook {
        #[serde(default, skip_serializing_if = "Option::is_none")]
        preset: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        intensity: Option<f64>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        brightness: Option<f64>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        warmth: Option<f64>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        vignette: Option<f64>,
    },
    ControlOk {
        cmd: String,
        #[serde(default)]
        state: Option<serde_json::Value>,
    },
    CameraState(serde_json::Value),
    Stats(serde_json::Value),
}

pub fn sanitize_rotation(deg: i32) -> Option<u16> {
    match deg {
        0 | 90 | 180 | 270 => Some(deg as u16),
        _ => None,
    }
}

pub fn is_valid_bitrate(mbps: u32) -> bool {
    matches!(mbps, 4 | 8 | 12 | 16 | 24)
}

pub fn is_valid_look_preset(preset: &str) -> bool {
    matches!(
        preset,
        "natural" | "clean" | "soft_skin" | "warm" | "cinema" | "bw" | "balanced"
    )
}

pub fn is_same_rotation_parity(a: u16, b: u16) -> bool {
    (a % 180) == (b % 180)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    #[derive(Deserialize)]
    struct FrameVectors {
        version: u32,
        header_size: usize,
        max_payload: usize,
        valid_frames: Vec<FrameVec>,
        invalid_headers_hex: Vec<String>,
    }

    #[derive(Deserialize)]
    struct FrameVec {
        name: String,
        #[serde(rename = "type")]
        msg_type: u8,
        pts_us: u64,
        payload_hex: String,
        wire_hex: String,
    }

    #[derive(Deserialize)]
    struct ControlVectors {
        messages: Vec<CtrlVec>,
        valid_rotations: Vec<i32>,
        invalid_rotations: Vec<i32>,
        valid_bitrates_mbps: Vec<u32>,
        valid_looks: Vec<String>,
    }

    #[derive(Deserialize)]
    struct CtrlVec {
        name: String,
        json: String,
    }

    #[test]
    fn golden_frame_vectors_round_trip() -> Result<(), Box<dyn std::error::Error>> {
        let raw = include_str!("../../../../proto/v1/frame_vectors.json");
        let vectors: FrameVectors = serde_json::from_str(raw)?;
        assert_eq!(vectors.version, PROTOCOL_VERSION);
        assert_eq!(vectors.header_size, HEADER_SIZE);
        assert_eq!(vectors.max_payload, MAX_PAYLOAD);

        for vec in vectors.valid_frames {
            let expected_wire = hex::decode(&vec.wire_hex)?;
            let payload = hex::decode(&vec.payload_hex)?;
            let frame = Frame {
                msg_type: MsgType::try_from(vec.msg_type)?,
                pts_us: vec.pts_us,
                payload,
            };
            assert_eq!(
                frame.encode_to_vec()?,
                expected_wire,
                "encode mismatch for {}",
                vec.name
            );
            let mut cursor = Cursor::new(expected_wire);
            let decoded = read_frame(&mut cursor)?
                .ok_or_else(|| format!("expected frame for {}", vec.name))?;
            assert_eq!(decoded, frame, "decode mismatch for {}", vec.name);
            assert!(read_frame(&mut cursor)?.is_none());
        }

        for bad_hex in vectors.invalid_headers_hex {
            let bytes = hex::decode(&bad_hex)?;
            let header: [u8; HEADER_SIZE] = bytes
                .try_into()
                .map_err(|_| format!("bad test vector length for {bad_hex}"))?;
            assert!(
                decode_header(header).is_err(),
                "expected error for invalid header {bad_hex}"
            );
        }
        Ok(())
    }

    #[test]
    fn golden_control_vectors_parse_and_validate() -> Result<(), Box<dyn std::error::Error>> {
        let raw = include_str!("../../../../proto/v1/control_vectors.json");
        let vectors: ControlVectors = serde_json::from_str(raw)?;
        for item in vectors.messages {
            let parsed: CtrlMessage = serde_json::from_str(&item.json)
                .map_err(|err| format!("failed parsing {}: {err}", item.name))?;
            let reencoded = serde_json::to_string(&parsed)?;
            let reparsed: CtrlMessage = serde_json::from_str(&reencoded)?;
            assert_eq!(reparsed, parsed, "round-trip mismatch for {}", item.name);
        }
        for r in vectors.valid_rotations {
            assert!(sanitize_rotation(r).is_some());
        }
        for r in vectors.invalid_rotations {
            assert!(sanitize_rotation(r).is_none());
        }
        for b in vectors.valid_bitrates_mbps {
            assert!(is_valid_bitrate(b));
        }
        for look in vectors.valid_looks {
            assert!(is_valid_look_preset(&look));
        }
        assert!(is_same_rotation_parity(0, 180));
        assert!(is_same_rotation_parity(90, 270));
        assert!(!is_same_rotation_parity(0, 90));
        assert_eq!(Quality::P1080.dimensions(90), (1080, 1920));
        assert_eq!(Quality::P720.dimensions(0), (1280, 720));
        Ok(())
    }

    #[test]
    fn truncated_stream_is_error() {
        let mut cursor = Cursor::new(vec![0x01, 0x00, 0x00]);
        assert!(matches!(
            read_frame(&mut cursor),
            Err(ProtoError::UnexpectedEof)
        ));
    }
}
