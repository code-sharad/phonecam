//! mTLS TCP transport for PhoneCam v2 (primary & sole transport).
//!
//! Uses in-process ECDSA P-256 certificates (`rcgen`) + `rustls` (TLS 1.3
//! preferred, min TLS 1.2) with strict SHA-256 DER fingerprint pinning—zero
//! `openssl` CLI dependency, zero WebRTC wrapper bitrate collapse.

use phonecam_core::{
    PairedDevice, PairedStore, constant_time_eq, sha256_hex, valid_pair_code, valid_sha256,
};
use phonecam_proto::{
    CtrlMessage, DEFAULT_PORT, Frame, HEADER_SIZE, PROTOCOL_VERSION, ProtoError, READ_TIMEOUT_MS,
    VideoCodec, decode_header, read_frame,
};
use rcgen::{CertificateParams, DistinguishedName, DnType, KeyPair, PKCS_ECDSA_P256_SHA256};
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, ServerName, UnixTime, pem::PemObject};
use rustls::server::danger::{ClientCertVerified, ClientCertVerifier};
use rustls::{
    ClientConfig, DigitallySignedStruct, Error as TlsError, ServerConfig, SignatureScheme,
};
use std::fs;
use std::io::{self, Read, Write};
use std::net::{SocketAddr, TcpStream, ToSocketAddrs};
use std::path::Path;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use thiserror::Error;
use zeroize::Zeroizing;

#[derive(Debug, Error)]
pub enum TransportError {
    #[error("invalid pinned certificate fingerprint")]
    InvalidFingerprint,
    #[error("invalid pairing code (must be 6 digits)")]
    InvalidPairCode,
    #[error("pairing rejected or failed: {0}")]
    PairingFailed(String),
    #[error("phone rejected capture: {0}")]
    CaptureRejected(String),
    #[error("no reachable phone endpoint found")]
    Unreachable,
    #[error("certificate generation failed: {0}")]
    CertGen(#[from] rcgen::Error),
    #[error("TLS error: {0}")]
    Tls(#[from] TlsError),
    #[error("PEM error: {0}")]
    Pem(String),
    #[error("protocol error: {0}")]
    Protocol(#[from] ProtoError),
    #[error("I/O error: {0}")]
    Io(#[from] io::Error),
}

#[derive(Debug, Clone)]
pub struct Identity {
    pub cert_pem: String,
    pub key_pem: String,
    pub sha256: String,
}

impl Identity {
    pub fn generate(common_name: &str) -> Result<Self, TransportError> {
        let mut params = CertificateParams::default();
        let mut dn = DistinguishedName::new();
        dn.push(DnType::CommonName, common_name);
        params.distinguished_name = dn;
        params.not_before = time::OffsetDateTime::now_utc() - time::Duration::days(1);
        params.not_after = time::OffsetDateTime::now_utc() + time::Duration::days(3650);

        let key_pair = KeyPair::generate_for(&PKCS_ECDSA_P256_SHA256)?;
        let cert = params.self_signed(&key_pair)?;
        let sha256 = sha256_hex(cert.der());
        Ok(Self {
            cert_pem: cert.pem(),
            key_pem: key_pair.serialize_pem(),
            sha256,
        })
    }

    pub fn load_or_create(dir: &Path, common_name: &str) -> Result<Self, TransportError> {
        phonecam_core::pairing::ensure_private_dir(dir)?;
        let _lock = phonecam_core::pairing::lock_state_file(&dir.join("identity.lock"))?;
        let cert_path = dir.join("laptop.crt");
        let key_path = dir.join("laptop.key");
        if cert_path.exists() && key_path.exists() {
            let cert_pem = fs::read_to_string(&cert_path)?;
            let key_pem = fs::read_to_string(&key_path)?;
            let cert_der = parse_single_cert_der(&cert_pem)?;
            let sha256 = sha256_hex(cert_der.as_ref());
            return Ok(Self {
                cert_pem,
                key_pem,
                sha256,
            });
        }
        let id = Self::generate(common_name)?;
        phonecam_core::pairing::write_private_atomic(&cert_path, id.cert_pem.as_bytes())?;
        phonecam_core::pairing::write_private_atomic(&key_path, id.key_pem.as_bytes())?;
        Ok(id)
    }
}

fn parse_single_cert_der(pem: &str) -> Result<CertificateDer<'static>, TransportError> {
    CertificateDer::from_pem_slice(pem.as_bytes())
        .map_err(|e| TransportError::Pem(format!("invalid certificate PEM: {e}")))
}

fn parse_private_key_der(pem: &str) -> Result<PrivateKeyDer<'static>, TransportError> {
    PrivateKeyDer::from_pem_slice(pem.as_bytes())
        .map_err(|e| TransportError::Pem(format!("invalid private key PEM: {e}")))
}

/// Central crypto provider selection (`ring` builds without CMake/NASM on Linux & Windows;
/// revisit `aws-lc-rs` once post-quantum cipher negotiation is added on Android too).
#[allow(deprecated)]
fn crypto_provider() -> rustls::crypto::CryptoProvider {
    rustls::crypto::ring::default_provider()
}

fn verify_cert_sig(
    message: &[u8],
    cert: &CertificateDer<'_>,
    dss: &DigitallySignedStruct,
) -> Result<HandshakeSignatureValid, TlsError> {
    rustls::crypto::verify_tls13_signature(
        message,
        cert,
        dss,
        &crypto_provider().signature_verification_algorithms,
    )
}

fn verify_cert_sig_12(
    message: &[u8],
    cert: &CertificateDer<'_>,
    dss: &DigitallySignedStruct,
) -> Result<HandshakeSignatureValid, TlsError> {
    rustls::crypto::verify_tls12_signature(
        message,
        cert,
        dss,
        &crypto_provider().signature_verification_algorithms,
    )
}

#[derive(Debug)]
struct PinnedServerVerifier {
    expected_sha256: String,
    schemes: Vec<SignatureScheme>,
}

impl ServerCertVerifier for PinnedServerVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, TlsError> {
        let actual = sha256_hex(end_entity.as_ref());
        if constant_time_eq(actual.as_bytes(), self.expected_sha256.as_bytes()) {
            Ok(ServerCertVerified::assertion())
        } else {
            Err(TlsError::General(
                "server certificate SHA-256 fingerprint mismatch".into(),
            ))
        }
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, TlsError> {
        verify_cert_sig_12(message, cert, dss)
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, TlsError> {
        verify_cert_sig(message, cert, dss)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.schemes.clone()
    }
}

#[derive(Debug)]
struct PinnedClientVerifier {
    expected_sha256: String,
    schemes: Vec<SignatureScheme>,
}

impl ClientCertVerifier for PinnedClientVerifier {
    fn root_hint_subjects(&self) -> &[rustls::DistinguishedName] {
        &[]
    }

    fn verify_client_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _now: UnixTime,
    ) -> Result<ClientCertVerified, TlsError> {
        let actual = sha256_hex(end_entity.as_ref());
        if constant_time_eq(actual.as_bytes(), self.expected_sha256.as_bytes()) {
            Ok(ClientCertVerified::assertion())
        } else {
            Err(TlsError::General(
                "client certificate SHA-256 fingerprint mismatch".into(),
            ))
        }
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, TlsError> {
        verify_cert_sig_12(message, cert, dss)
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, TlsError> {
        verify_cert_sig(message, cert, dss)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.schemes.clone()
    }
}

pub fn build_pinned_client_config(
    identity: &Identity,
    peer_sha256: &str,
) -> Result<Arc<ClientConfig>, TransportError> {
    if !valid_sha256(peer_sha256) {
        return Err(TransportError::InvalidFingerprint);
    }
    let provider = Arc::new(crypto_provider());
    let schemes = provider
        .signature_verification_algorithms
        .supported_schemes();
    let verifier = Arc::new(PinnedServerVerifier {
        expected_sha256: peer_sha256.to_owned(),
        schemes,
    });
    let cert = parse_single_cert_der(&identity.cert_pem)?;
    let key = parse_private_key_der(&identity.key_pem)?;
    let cfg = ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()?
        .dangerous()
        .with_custom_certificate_verifier(verifier)
        .with_client_auth_cert(vec![cert], key)?;
    Ok(Arc::new(cfg))
}

pub fn build_pinned_server_config(
    identity: &Identity,
    peer_sha256: &str,
) -> Result<Arc<ServerConfig>, TransportError> {
    if !valid_sha256(peer_sha256) {
        return Err(TransportError::InvalidFingerprint);
    }
    let provider = Arc::new(crypto_provider());
    let schemes = provider
        .signature_verification_algorithms
        .supported_schemes();
    let verifier = Arc::new(PinnedClientVerifier {
        expected_sha256: peer_sha256.to_owned(),
        schemes,
    });
    let cert = parse_single_cert_der(&identity.cert_pem)?;
    let key = parse_private_key_der(&identity.key_pem)?;
    let cfg = ServerConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()?
        .with_client_cert_verifier(verifier)
        .with_single_cert(vec![cert], key)?;
    Ok(Arc::new(cfg))
}

impl TransportError {
    pub fn is_timeout(&self) -> bool {
        matches!(
            self,
            Self::Io(err) | Self::Protocol(ProtoError::Io(err))
                if matches!(err.kind(), io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock)
        )
    }
}

#[derive(Debug, Clone, Copy)]
pub struct StartedStream {
    pub width: u32,
    pub height: u32,
    pub fps: u32,
    pub codec: VideoCodec,
}

#[derive(Debug)]
pub struct FramedTlsClient {
    stream: rustls::StreamOwned<rustls::ClientConnection, TcpStream>,
    reader: FrameReader,
}

#[derive(Debug, Default)]
struct FrameReader {
    header: [u8; HEADER_SIZE],
    header_read: usize,
    payload: Vec<u8>,
    payload_read: usize,
}

impl FrameReader {
    fn recv(&mut self, stream: &mut impl Read) -> Result<Option<Frame>, TransportError> {
        if !read_remaining(stream, &mut self.header, &mut self.header_read)? {
            if self.header_read == 0 {
                return Ok(None);
            }
            return Err(ProtoError::UnexpectedEof.into());
        }
        let (msg_type, len, pts_us) = decode_header(self.header)?;
        self.payload.resize(len, 0);
        if !read_remaining(stream, &mut self.payload, &mut self.payload_read)? {
            return Err(ProtoError::UnexpectedEof.into());
        }
        self.header_read = 0;
        self.payload_read = 0;
        Ok(Some(Frame {
            msg_type,
            pts_us,
            payload: std::mem::take(&mut self.payload),
        }))
    }
}

// Preserve the cursor when the socket times out partway through a header or payload.
fn read_remaining(
    stream: &mut impl Read,
    bytes: &mut [u8],
    offset: &mut usize,
) -> io::Result<bool> {
    while *offset < bytes.len() {
        match stream.read(&mut bytes[*offset..]) {
            Ok(0) => return Ok(false),
            Ok(n) => *offset += n,
            Err(err) if err.kind() == io::ErrorKind::Interrupted => continue,
            Err(err) => return Err(err),
        }
    }
    Ok(true)
}

impl FramedTlsClient {
    pub fn connect_pinned(
        addr: SocketAddr,
        identity: &Identity,
        peer_sha256: &str,
        connect_timeout: Duration,
    ) -> Result<Self, TransportError> {
        let cfg = build_pinned_client_config(identity, peer_sha256)?;
        let tcp = TcpStream::connect_timeout(&addr, connect_timeout)?;
        tcp.set_nodelay(true)?;
        tcp.set_read_timeout(Some(Duration::from_millis(READ_TIMEOUT_MS)))?;
        tcp.set_write_timeout(Some(Duration::from_secs(5)))?;
        let server_name = ServerName::try_from("phonecam.local")
            .map_err(|e| TransportError::Pem(format!("invalid server name: {e}")))?;
        let conn = rustls::ClientConnection::new(cfg, server_name)?;
        Ok(Self {
            stream: rustls::StreamOwned::new(conn, tcp),
            reader: FrameReader::default(),
        })
    }

    pub fn send_frame(&mut self, frame: &Frame) -> Result<(), TransportError> {
        self.stream.write_all(&frame.encode_header()?)?;
        self.stream.write_all(&frame.payload)?;
        self.stream.flush()?;
        Ok(())
    }

    pub fn recv_frame(&mut self) -> Result<Option<Frame>, TransportError> {
        self.reader.recv(&mut self.stream)
    }

    pub fn set_read_timeout(&mut self, timeout: Option<Duration>) -> Result<(), TransportError> {
        self.stream.sock.set_read_timeout(timeout)?;
        Ok(())
    }

    /// Start capture and wait for the phone's negotiated format.
    ///
    /// Cancel is evaluated between reads, including socket read timeouts.
    pub fn start_stream(
        &mut self,
        start: &CtrlMessage,
        poll_interval: Duration,
        mut cancelled: impl FnMut() -> bool,
    ) -> Result<StartedStream, TransportError> {
        self.set_read_timeout(Some(poll_interval))?;
        if cancelled() {
            return Err(io::Error::other("capture cancelled").into());
        }
        self.send_frame(&Frame::ctrl(start)?)?;
        let deadline = Instant::now() + Duration::from_secs(10);
        while !cancelled() && Instant::now() < deadline {
            let frame = match self.recv_frame() {
                Ok(Some(frame)) if frame.msg_type == phonecam_proto::MsgType::Ctrl => frame,
                Ok(Some(_)) => continue,
                Ok(None) => {
                    return Err(io::Error::new(
                        io::ErrorKind::UnexpectedEof,
                        "phone disconnected before capture started",
                    )
                    .into());
                }
                Err(err) if err.is_timeout() => continue,
                Err(err) => return Err(err),
            };
            match frame.parse_ctrl()? {
                CtrlMessage::Started {
                    width,
                    height,
                    fps,
                    codec,
                    ..
                } => {
                    return Ok(StartedStream {
                        width,
                        height,
                        fps: fps.max(1),
                        codec: codec.unwrap_or(VideoCodec::H264),
                    });
                }
                CtrlMessage::Error { message, .. } => {
                    return Err(TransportError::CaptureRejected(message));
                }
                _ => {}
            }
        }
        if Instant::now() >= deadline {
            Err(io::Error::new(
                io::ErrorKind::TimedOut,
                "waiting for phone capture acknowledgement",
            )
            .into())
        } else {
            Err(io::Error::other("capture cancelled").into())
        }
    }

    pub fn peer_hello(
        &mut self,
        identity: &Identity,
        laptop_name: &str,
    ) -> Result<CtrlMessage, TransportError> {
        let device_id = identity.sha256[..16.min(identity.sha256.len())].to_string();
        self.send_frame(&Frame::ctrl(&CtrlMessage::Hello {
            v: PROTOCOL_VERSION,
            role: "laptop".to_string(),
            device_id,
            name: laptop_name.to_string(),
        })?)?;
        loop {
            let Some(frame) = self.recv_frame()? else {
                return Err(TransportError::Io(io::Error::new(
                    io::ErrorKind::UnexpectedEof,
                    "phone closed connection before hello_ok",
                )));
            };
            if frame.msg_type == phonecam_proto::MsgType::Heartbeat {
                continue;
            }
            if frame.msg_type == phonecam_proto::MsgType::Ctrl {
                return Ok(frame.parse_ctrl()?);
            }
        }
    }
}

/// Captures the peer certificate during one-time pairing so `pair_ok.phone_fp`
/// can be verified strictly against the actual TLS peer DER certificate.
#[derive(Debug)]
struct ProvisionalPairingVerifier {
    captured_der: Arc<Mutex<Option<Vec<u8>>>>,
    schemes: Vec<SignatureScheme>,
}

impl ServerCertVerifier for ProvisionalPairingVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, TlsError> {
        if let Ok(mut slot) = self.captured_der.lock() {
            *slot = Some(end_entity.as_ref().to_vec());
        }
        Ok(ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, TlsError> {
        verify_cert_sig_12(message, cert, dss)
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, TlsError> {
        verify_cert_sig(message, cert, dss)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.schemes.clone()
    }
}

/// Build deduplicated candidate endpoints: explicit -> default gateway -> cached last IPs.
pub fn candidate_endpoints(
    store: Option<&PairedDevice>,
    explicit: Option<&str>,
    gateway_ipv4: Option<&str>,
    default_port: u16,
) -> Vec<(String, u16)> {
    let mut out = Vec::new();
    let mut push_unique = |host: String, port: u16| {
        if !host.is_empty() && !out.iter().any(|(h, p)| h == &host && *p == port) {
            out.push((host, port));
        }
    };
    if let Some(ep) = explicit.map(str::trim).filter(|s| !s.is_empty()) {
        if let Some((h, p_str)) = ep.rsplit_once(':')
            && let Ok(p) = p_str.parse::<u16>()
            && p > 0
        {
            push_unique(h.to_string(), p);
        } else {
            push_unique(
                ep.to_string(),
                store.map(|d| d.port).unwrap_or(default_port),
            );
        }
        return out;
    }
    let port = store.map(|d| d.port).unwrap_or(default_port);
    if let Some(dev) = store {
        for ip in &dev.last_ips {
            push_unique(ip.clone(), dev.port);
        }
    }
    if let Some(gw) = gateway_ipv4.map(str::trim).filter(|s| !s.is_empty()) {
        push_unique(gw.to_string(), port);
    }
    out
}

pub fn resolve_socket_addr(host: &str, port: u16) -> Result<SocketAddr, TransportError> {
    (host, port)
        .to_socket_addrs()?
        .find(|a| a.is_ipv4())
        .ok_or(TransportError::Unreachable)
}

pub fn connect_first_paired(
    identity: &Identity,
    store: &mut PairedStore,
    explicit: Option<&str>,
    gateway_ipv4: Option<&str>,
    laptop_name: &str,
    connect_timeout: Duration,
) -> Result<(FramedTlsClient, CtrlMessage, String, u16), TransportError> {
    let target = store
        .primary()
        .cloned()
        .ok_or(TransportError::Unreachable)?;
    let candidates = candidate_endpoints(Some(&target), explicit, gateway_ipv4, DEFAULT_PORT);
    let mut last_err = TransportError::Unreachable;
    for (host, port) in candidates {
        let addr = match resolve_socket_addr(&host, port) {
            Ok(a) => a,
            Err(e) => {
                last_err = e;
                continue;
            }
        };
        let mut client = match FramedTlsClient::connect_pinned(
            addr,
            identity,
            &target.sha256,
            connect_timeout,
        ) {
            Ok(c) => c,
            Err(e) => {
                last_err = e;
                continue;
            }
        };
        match client.peer_hello(identity, laptop_name) {
            Ok(reply @ CtrlMessage::HelloOk { .. }) => {
                return Ok((client, reply, host, port));
            }
            Ok(CtrlMessage::Error { message, .. }) => {
                last_err = TransportError::PairingFailed(message);
            }
            Ok(_) => {
                last_err = TransportError::PairingFailed("unexpected handshake reply".into());
            }
            Err(e) => {
                last_err = e;
            }
        }
    }
    Err(last_err)
}

/// Pair with a listening phone using a single-use 6-digit numeric code (memory-only).
pub fn pair_with_code(
    addr: SocketAddr,
    identity: &Identity,
    laptop_name: &str,
    code: &str,
    timeout: Duration,
) -> Result<PairedDevice, TransportError> {
    let code_secret = Zeroizing::new(code.trim().to_string());
    if !valid_pair_code(&code_secret) {
        return Err(TransportError::InvalidPairCode);
    }
    let captured = Arc::new(Mutex::new(None::<Vec<u8>>));
    let provider = Arc::new(crypto_provider());
    let schemes = provider
        .signature_verification_algorithms
        .supported_schemes();
    let verifier = Arc::new(ProvisionalPairingVerifier {
        captured_der: Arc::clone(&captured),
        schemes,
    });
    let cert = parse_single_cert_der(&identity.cert_pem)?;
    let key = parse_private_key_der(&identity.key_pem)?;
    let cfg = ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()?
        .dangerous()
        .with_custom_certificate_verifier(verifier)
        .with_client_auth_cert(vec![cert], key)?;
    let tcp = TcpStream::connect_timeout(&addr, timeout)?;
    tcp.set_nodelay(true)?;
    tcp.set_read_timeout(Some(timeout))?;
    tcp.set_write_timeout(Some(timeout))?;
    let server_name = ServerName::try_from("phonecam.local")
        .map_err(|e| TransportError::Pem(format!("invalid server name: {e}")))?;
    let conn = rustls::ClientConnection::new(Arc::new(cfg), server_name)?;
    let mut tls = rustls::StreamOwned::new(conn, tcp);

    let device_id = identity.sha256[..16.min(identity.sha256.len())].to_string();
    let req = Frame::ctrl(&CtrlMessage::PairCode {
        v: PROTOCOL_VERSION,
        code: (*code_secret).clone(),
        device_id,
        name: laptop_name.to_string(),
    })?;
    tls.write_all(&req.encode_to_vec()?)?;
    tls.flush()?;

    let Some(frame) = read_frame(&mut tls)? else {
        return Err(TransportError::PairingFailed(
            "phone closed connection".into(),
        ));
    };
    let reply = frame.parse_ctrl()?;
    let (phone_id, phone_name, claimed_fp) = match reply {
        CtrlMessage::PairOk {
            device_id,
            name,
            phone_fp,
            ..
        } => (device_id, name, phone_fp),
        CtrlMessage::Error { message, .. } => {
            return Err(TransportError::PairingFailed(message));
        }
        _ => {
            return Err(TransportError::PairingFailed(
                "unexpected pairing reply".into(),
            ));
        }
    };
    let actual_der = captured
        .lock()
        .ok()
        .and_then(|g| g.clone())
        .ok_or_else(|| TransportError::PairingFailed("missing peer certificate".into()))?;
    let actual_fp = sha256_hex(&actual_der);
    if !valid_sha256(&claimed_fp) || !constant_time_eq(actual_fp.as_bytes(), claimed_fp.as_bytes())
    {
        return Err(TransportError::PairingFailed(
            "phone fingerprint mismatch".into(),
        ));
    }
    let cert_pem = pem_encode_certificate(&actual_der);
    Ok(PairedDevice {
        device_id: phone_id,
        name: phone_name,
        cert_pem,
        sha256: actual_fp,
        last_ips: vec![addr.ip().to_string()],
        port: addr.port(),
        paired_at: time::OffsetDateTime::now_utc().to_string(),
    })
}

fn pem_encode_certificate(der: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut b64 = String::with_capacity(der.len().div_ceil(3) * 4);
    for chunk in der.chunks(3) {
        let b0 = chunk[0] as u32;
        let b1 = if chunk.len() > 1 { chunk[1] as u32 } else { 0 };
        let b2 = if chunk.len() > 2 { chunk[2] as u32 } else { 0 };
        let n = (b0 << 16) | (b1 << 8) | b2;
        b64.push(TABLE[((n >> 18) & 63) as usize] as char);
        b64.push(TABLE[((n >> 12) & 63) as usize] as char);
        b64.push(if chunk.len() > 1 {
            TABLE[((n >> 6) & 63) as usize] as char
        } else {
            '='
        });
        b64.push(if chunk.len() > 2 {
            TABLE[(n & 63) as usize] as char
        } else {
            '='
        });
    }
    let mut pem = String::from("-----BEGIN CERTIFICATE-----\n");
    for line in b64.as_bytes().chunks(64) {
        if let Ok(s) = std::str::from_utf8(line) {
            pem.push_str(s);
            pem.push('\n');
        }
    }
    pem.push_str("-----END CERTIFICATE-----\n");
    pem
}

#[cfg(test)]
mod tests {
    use super::*;
    use phonecam_proto::{CtrlMessage, PROTOCOL_VERSION};
    use std::net::TcpListener;
    use std::thread;

    #[test]
    fn fragmented_frame_survives_header_and_payload_timeouts()
    -> Result<(), Box<dyn std::error::Error>> {
        struct TimedChunk<'a>(&'a [u8]);

        impl Read for TimedChunk<'_> {
            fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
                if self.0.is_empty() {
                    return Err(io::ErrorKind::TimedOut.into());
                }
                self.0.read(buf)
            }
        }

        let frame = Frame::ctrl(&CtrlMessage::Stop)?;
        let mut bytes = frame.encode_to_vec()?;
        bytes.extend(Frame::heartbeat().encode_to_vec()?);
        let mut reader = FrameReader::default();
        for chunk in [&bytes[..4], &bytes[4..HEADER_SIZE + 1]] {
            assert!(matches!(
                reader.recv(&mut TimedChunk(chunk)),
                Err(TransportError::Io(err)) if err.kind() == io::ErrorKind::TimedOut
            ));
        }
        let mut remaining = &bytes[HEADER_SIZE + 1..];
        assert_eq!(reader.recv(&mut remaining)?, Some(frame));
        assert_eq!(reader.recv(&mut remaining)?, Some(Frame::heartbeat()));
        assert_eq!(reader.recv(&mut remaining)?, None);
        Ok(())
    }

    #[test]
    fn mtls_pinned_loopback_accepts_match_and_rejects_mismatch()
    -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
        let server_id = Identity::generate("phonecam-android")?;
        let client_id = Identity::generate("phonecam-laptop")?;
        let wrong_id = Identity::generate("phonecam-rogue")?;

        let server_cfg = build_pinned_server_config(&server_id, &client_id.sha256)?;
        let listener = TcpListener::bind("127.0.0.1:0")?;
        let addr = listener.local_addr()?;

        let handle = thread::spawn(
            move || -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
                let (tcp, _) = listener.accept()?;
                tcp.set_nodelay(true)?;
                let conn = rustls::ServerConnection::new(server_cfg)?;
                let mut tls = rustls::StreamOwned::new(conn, tcp);
                let frame = read_frame(&mut tls)?.ok_or("missing hello frame")?;
                assert!(matches!(frame.parse_ctrl()?, CtrlMessage::Hello { .. }));
                let reply = Frame::ctrl(&CtrlMessage::HelloOk {
                    v: PROTOCOL_VERSION,
                    device_id: "phone1".to_string(),
                    name: "TestPhone".to_string(),
                    capabilities: None,
                })?;
                tls.write_all(&reply.encode_to_vec()?)?;
                tls.flush()?;
                Ok(())
            },
        );

        let mut client = FramedTlsClient::connect_pinned(
            addr,
            &client_id,
            &server_id.sha256,
            Duration::from_secs(3),
        )?;
        client.send_frame(&Frame::ctrl(&CtrlMessage::Hello {
            v: PROTOCOL_VERSION,
            role: "laptop".to_string(),
            device_id: "laptop1".to_string(),
            name: "workstation".to_string(),
        })?)?;
        let reply = client.recv_frame()?.ok_or("missing hello_ok")?;
        assert!(matches!(reply.parse_ctrl()?, CtrlMessage::HelloOk { .. }));
        drop(client);
        handle.join().map_err(|_| "server thread panicked")??;

        // Verify wrong server pin is rejected during handshake.
        let listener2 = TcpListener::bind("127.0.0.1:0")?;
        let addr2 = listener2.local_addr()?;
        let server_cfg2 = build_pinned_server_config(&server_id, &client_id.sha256)?;
        let handle2 = thread::spawn(move || {
            if let Ok((tcp, _)) = listener2.accept()
                && let Ok(conn) = rustls::ServerConnection::new(server_cfg2)
            {
                let mut tls = rustls::StreamOwned::new(conn, tcp);
                let _ = read_frame(&mut tls);
            }
        });
        let bad = FramedTlsClient::connect_pinned(
            addr2,
            &client_id,
            &wrong_id.sha256,
            Duration::from_secs(3),
        );
        let err = match bad {
            Ok(mut c) => c.send_frame(&Frame::heartbeat()).is_err(),
            Err(_) => true,
        };
        assert!(err, "mismatched pinned certificate must be rejected");
        let _ = handle2.join();
        Ok(())
    }
}
