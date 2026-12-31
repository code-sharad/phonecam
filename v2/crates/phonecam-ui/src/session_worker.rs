//! Background mTLS TCP session worker for `phonecam-ui`.
//!
//! Keeps all Rune imports out of networking/media code so the entire
//! connect -> decode -> virtual-device -> record -> standby-reset pipeline
//! is directly testable over a loopback mTLS mock phone server.

#[cfg(target_os = "linux")]
use phonecam_core::{VideoCanvasConfig, VirtualCameraBackend, VirtualMicBackend};
use phonecam_core::{PairedStore, Preferences, SessionEvent, SessionPhase, SessionState};
use phonecam_media::{
    AudioDecoder, Mp4Recorder, VideoDecoder, make_standby_yuyv, yuyv_to_rgba_scaled,
};
use phonecam_proto::{
    CtrlMessage, Frame, HEARTBEAT_INTERVAL_MS, MsgType, Quality, StreamMode, VideoCodec,
};
use phonecam_transport::{Identity, StartedStream, connect_first_paired};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU64, Ordering};
use std::sync::mpsc::{self, Receiver, Sender};
use std::sync::Arc;
#[cfg(any(target_os = "linux", test))]
use std::sync::Mutex;
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

pub const PREVIEW_W: usize = 640;
pub const PREVIEW_H: usize = 360;

pub type FrameSink = Arc<dyn Fn(usize, usize, Vec<u8>) + Send + Sync>;
pub type WakeFn = Arc<dyn Fn() + Send + Sync>;

#[derive(Debug, Clone)]
pub struct SessionConfig {
    pub state_dir: PathBuf,
    pub recordings_dir: PathBuf,
    pub gateway_ipv4: Option<String>,
    pub explicit_addr: Option<String>,
    pub laptop_name: String,
    pub initial_prefs: Preferences,
    pub enable_virtual_devices: bool,
    pub connect_timeout: Duration,
}

#[derive(Debug, Clone)]
pub enum UiCommand {
    StartPreview,
    StartRecord,
    Stop,
    SetPrefs(Preferences),
    SetRotation(u16),
    SetVirtualCam(bool),
    SetVirtualMic(bool),
    Shutdown,
}

#[derive(Debug, Clone)]
pub struct WorkerSnapshot {
    pub phase: SessionPhase,
    pub connected: bool,
    pub peer_name: Option<String>,
    pub vcam_status: String,
    pub vmic_status: String,
    pub notice: String,
    pub paired_count: usize,
    pub laptop_fp: String,
    pub video_frames: u64,
    pub audio_frames: u64,
    pub level_bars: usize,
    pub active_rotation: u16,
    pub last_saved_path: Option<PathBuf>,
}

impl WorkerSnapshot {
    fn new(prefs: &Preferences) -> Self {
        Self {
            phase: SessionPhase::Idle,
            connected: false,
            peer_name: None,
            vcam_status: "Standby · YUYV".to_string(),
            vmic_status: "Ready · 48 kHz mono".to_string(),
            notice: "mTLS TCP transport · virtual devices active by default".to_string(),
            paired_count: 0,
            laptop_fp: String::new(),
            video_frames: 0,
            audio_frames: 0,
            level_bars: 0,
            active_rotation: prefs.rotation,
            last_saved_path: None,
        }
    }
}

pub fn dbfs_to_bars(db: i32) -> usize {
    let clamped = db.clamp(-60, 0);
    (((clamped + 60) * 18 + 30) / 60).clamp(0, 18) as usize
}

pub struct SessionHandle {
    cmd_tx: Sender<UiCommand>,
    event_rx: Receiver<WorkerSnapshot>,
    stop_flag: Arc<AtomicBool>,
    join: Option<JoinHandle<()>>,
}

impl SessionHandle {
    pub fn spawn(cfg: SessionConfig, frame_sink: FrameSink, wake: WakeFn) -> Self {
        let (cmd_tx, cmd_rx) = mpsc::channel();
        let (event_tx, event_rx) = mpsc::channel();
        let stop_flag = Arc::new(AtomicBool::new(false));
        let stop_worker = Arc::clone(&stop_flag);
        let join = thread::spawn(move || {
            run_worker(cfg, cmd_rx, event_tx, frame_sink, wake, stop_worker);
        });
        Self {
            cmd_tx,
            event_rx,
            stop_flag,
            join: Some(join),
        }
    }

    pub fn send(&self, cmd: UiCommand) {
        let _ = self.cmd_tx.send(cmd);
    }

    pub fn try_recv_latest(&self) -> Option<WorkerSnapshot> {
        let mut latest = None;
        while let Ok(ev) = self.event_rx.try_recv() {
            latest = Some(ev);
        }
        latest
    }

    pub fn shutdown(&mut self) {
        self.stop_flag.store(true, Ordering::Relaxed);
        let _ = self.cmd_tx.send(UiCommand::Shutdown);
        if let Some(handle) = self.join.take() {
            let _ = handle.join();
        }
    }
}

impl Drop for SessionHandle {
    fn drop(&mut self) {
        self.shutdown();
    }
}

#[cfg(target_os = "linux")]
type DeviceSlot<T> = Arc<Mutex<Option<Arc<Mutex<T>>>>>;

struct VirtualDevices {
    #[cfg(target_os = "linux")]
    cam: DeviceSlot<phonecam_platform_linux::LinuxVirtualCam>,
    #[cfg(target_os = "linux")]
    mic: DeviceSlot<phonecam_platform_linux::LinuxVirtualMic>,
    enabled: bool,
    quality: Quality,
    cam_status: String,
    mic_status: String,
}

impl VirtualDevices {
    fn new(enabled: bool) -> Self {
        Self {
            #[cfg(target_os = "linux")]
            cam: Arc::new(Mutex::new(None)),
            #[cfg(target_os = "linux")]
            mic: Arc::new(Mutex::new(None)),
            enabled,
            quality: Quality::P1080,
            cam_status: if enabled {
                "Starting...".to_string()
            } else {
                "Standby · YUYV".to_string()
            },
            mic_status: if enabled {
                "Starting...".to_string()
            } else {
                "Ready · 48 kHz mono".to_string()
            },
        }
    }

    fn apply_cam(&mut self, want: bool, quality: Quality) {
        self.quality = quality;
        if !self.enabled {
            self.cam_status = if want {
                "Disabled (test mode)".to_string()
            } else {
                "Off".to_string()
            };
            return;
        }
        if !want {
            self.stop_cam();
            self.cam_status = "Off".to_string();
            return;
        }
        #[cfg(target_os = "linux")]
        {
            let Ok(mut slot) = self.cam.lock() else {
                return;
            };
            if slot.is_some() {
                return;
            }
            let (width, height) = match quality {
                Quality::P720 => (1280, 720),
                Quality::P1080 => (1920, 1080),
            };
            let mut cam = phonecam_platform_linux::LinuxVirtualCam::default();
            match cam.start(VideoCanvasConfig {
                width,
                height,
                fps: 30,
            }) {
                Ok(phonecam_core::VirtualCameraState::Standby { endpoint }) => {
                    self.cam_status = format!("Standby ({endpoint} · YUYV)");
                    *slot = Some(Arc::new(Mutex::new(cam)));
                }
                Ok(phonecam_core::VirtualCameraState::Streaming { endpoint }) => {
                    self.cam_status = format!("Live ({endpoint} · YUYV)");
                    *slot = Some(Arc::new(Mutex::new(cam)));
                }
                Ok(phonecam_core::VirtualCameraState::Stopped) => {
                    self.cam_status = "Stopped".to_string();
                }
                Err(err) => self.cam_status = format!("Unavailable: {err}"),
            }
        }
        #[cfg(not(target_os = "linux"))]
        {
            let _ = quality;
            self.cam_status = "Unavailable (Windows 11 COM DLL pending)".to_string();
        }
    }

    fn apply_mic(&mut self, want: bool) {
        if !self.enabled {
            self.mic_status = if want {
                "Disabled (test mode)".to_string()
            } else {
                "Off".to_string()
            };
            return;
        }
        if !want {
            self.stop_mic();
            self.mic_status = "Off".to_string();
            return;
        }
        #[cfg(target_os = "linux")]
        {
            let Ok(mut slot) = self.mic.lock() else {
                return;
            };
            if slot.is_some() {
                return;
            }
            let mut mic = phonecam_platform_linux::LinuxVirtualMic::default();
            match mic.start() {
                Ok(phonecam_core::VirtualMicState::Ready { endpoint }) => {
                    self.mic_status = format!("Ready ({endpoint} · 48 kHz)");
                    *slot = Some(Arc::new(Mutex::new(mic)));
                }
                Ok(phonecam_core::VirtualMicState::Streaming { endpoint }) => {
                    self.mic_status = format!("Live ({endpoint} · 48 kHz)");
                    *slot = Some(Arc::new(Mutex::new(mic)));
                }
                Ok(phonecam_core::VirtualMicState::Stopped) => {
                    self.mic_status = "Stopped".to_string();
                }
                Err(err) => self.mic_status = format!("Unavailable: {err}"),
            }
        }
        #[cfg(not(target_os = "linux"))]
        {
            self.mic_status = "Unavailable (signed WDK driver pending)".to_string();
        }
    }

    fn clear_to_standby(&mut self) {
        #[cfg(target_os = "linux")]
        {
            if let Some(cam) = self.cam.lock().ok().and_then(|slot| slot.clone())
                && let Ok(g) = cam.lock()
            {
                g.clear_to_standby();
                if let phonecam_core::VirtualCameraState::Standby { endpoint } = g.state() {
                    self.cam_status = format!("Standby ({endpoint} · YUYV)");
                }
            }
            if let Some(mic) = self.mic.lock().ok().and_then(|slot| slot.clone())
                && let Ok(g) = mic.lock()
            {
                g.clear_buffer();
                if let phonecam_core::VirtualMicState::Ready { endpoint } = g.state() {
                    self.mic_status = format!("Ready ({endpoint} · 48 kHz)");
                }
            }
        }
    }

    fn stop_cam(&mut self) {
        #[cfg(target_os = "linux")]
        if let Some(cam) = self.cam.lock().ok().and_then(|mut slot| slot.take())
            && let Ok(mut g) = cam.lock()
        {
            g.stop();
        }
    }

    fn stop_mic(&mut self) {
        #[cfg(target_os = "linux")]
        if let Some(mic) = self.mic.lock().ok().and_then(|mut slot| slot.take())
            && let Ok(mut g) = mic.lock()
        {
            g.stop();
        }
    }

    fn stop_all(&mut self) {
        self.stop_cam();
        self.stop_mic();
    }
}

fn push_standby_preview(frame_sink: &FrameSink) {
    let standby = make_standby_yuyv(PREVIEW_W, PREVIEW_H);
    let mut rgba = Vec::new();
    yuyv_to_rgba_scaled(
        &standby, PREVIEW_W, PREVIEW_H, PREVIEW_W, PREVIEW_H, &mut rgba,
    );
    frame_sink(PREVIEW_W, PREVIEW_H, rgba);
}

fn emit(tx: &Sender<WorkerSnapshot>, wake: &WakeFn, snap: &WorkerSnapshot) {
    let _ = tx.send(snap.clone());
    wake();
}

struct StreamOutcome {
    restart_mode: Option<StreamMode>,
    shutdown: bool,
}

fn run_worker(
    cfg: SessionConfig,
    cmd_rx: Receiver<UiCommand>,
    event_tx: Sender<WorkerSnapshot>,
    frame_sink: FrameSink,
    wake: WakeFn,
    stop_flag: Arc<AtomicBool>,
) {
    let mut prefs = cfg.initial_prefs.clone();
    let mut session = SessionState {
        rotation: prefs.rotation,
        virtual_devices_active: prefs.virtual_cam_enabled,
        ..SessionState::default()
    };
    let mut snap = WorkerSnapshot::new(&prefs);
    let mut vdevs = VirtualDevices::new(cfg.enable_virtual_devices);
    vdevs.apply_cam(prefs.virtual_cam_enabled, prefs.quality);
    vdevs.apply_mic(prefs.virtual_mic_enabled);
    snap.vcam_status = vdevs.cam_status.clone();
    snap.vmic_status = vdevs.mic_status.clone();

    let tls_dir = cfg.state_dir.join("tls");
    let identity = match Identity::load_or_create(&tls_dir, "phonecam-laptop") {
        Ok(id) => {
            snap.laptop_fp = id.sha256[..12.min(id.sha256.len())].to_string();
            Some(id)
        }
        Err(err) => {
            snap.notice = format!("TLS identity error: {err}");
            None
        }
    };
    let mut store = match PairedStore::open(&tls_dir) {
        Ok(s) => {
            snap.paired_count = s.all().len();
            Some(s)
        }
        Err(err) => {
            snap.notice = format!("Paired store error: {err}");
            None
        }
    };

    if snap.paired_count == 0 && identity.is_some() && store.is_some() {
        snap.notice = "Unpaired · run: phonecam-v2 pair-code --code <6-digit>".to_string();
    } else if snap.paired_count > 0 {
        snap.notice = format!(
            "Paired ({}) · ready to stream over mTLS TCP",
            snap.paired_count
        );
    }
    emit(&event_tx, &wake, &snap);

    let mut pending_start: Option<StreamMode> = None;

    while !stop_flag.load(Ordering::Relaxed) {
        let next_mode = if let Some(m) = pending_start.take() {
            Some(m)
        } else {
            match cmd_rx.recv_timeout(Duration::from_millis(100)) {
                Ok(UiCommand::StartPreview) => Some(StreamMode::Preview),
                Ok(UiCommand::StartRecord) => Some(StreamMode::Record),
                Ok(UiCommand::Stop) => None,
                Ok(UiCommand::SetPrefs(next)) => {
                    let quality_changed = next.quality != prefs.quality;
                    let cam_changed =
                        next.virtual_cam_enabled != prefs.virtual_cam_enabled || quality_changed;
                    let mic_changed = next.virtual_mic_enabled != prefs.virtual_mic_enabled;
                    prefs = next;
                    session.rotation = prefs.rotation;
                    snap.active_rotation = prefs.rotation;
                    if cam_changed {
                        if quality_changed {
                            vdevs.stop_cam();
                        }
                        vdevs.apply_cam(prefs.virtual_cam_enabled, prefs.quality);
                        snap.vcam_status = vdevs.cam_status.clone();
                    }
                    if mic_changed {
                        vdevs.apply_mic(prefs.virtual_mic_enabled);
                        snap.vmic_status = vdevs.mic_status.clone();
                    }
                    emit(&event_tx, &wake, &snap);
                    None
                }
                Ok(UiCommand::SetRotation(deg)) => {
                    prefs.rotation = deg;
                    session.rotation = deg;
                    snap.active_rotation = deg;
                    emit(&event_tx, &wake, &snap);
                    None
                }
                Ok(UiCommand::SetVirtualCam(on)) => {
                    prefs.virtual_cam_enabled = on;
                    vdevs.apply_cam(on, vdevs.quality);
                    snap.vcam_status = vdevs.cam_status.clone();
                    emit(&event_tx, &wake, &snap);
                    None
                }
                Ok(UiCommand::SetVirtualMic(on)) => {
                    prefs.virtual_mic_enabled = on;
                    vdevs.apply_mic(on);
                    snap.vmic_status = vdevs.mic_status.clone();
                    emit(&event_tx, &wake, &snap);
                    None
                }
                Ok(UiCommand::Shutdown) => break,
                Err(mpsc::RecvTimeoutError::Timeout) => None,
                Err(mpsc::RecvTimeoutError::Disconnected) => break,
            }
        };

        let Some(mode) = next_mode else {
            continue;
        };

        // Reload paired store on each connect attempt so pairing via CLI takes effect live.
        if let Ok(reloaded) = PairedStore::open(&tls_dir) {
            snap.paired_count = reloaded.all().len();
            store = Some(reloaded);
        }
        let (Some(id), Some(st)) = (identity.as_ref(), store.as_mut()) else {
            snap.notice = "TLS identity unavailable".to_string();
            emit(&event_tx, &wake, &snap);
            continue;
        };
        if st.primary().is_none() {
            snap.notice = "Unpaired · run: phonecam-v2 pair-code --code <6-digit>".to_string();
            emit(&event_tx, &wake, &snap);
            continue;
        }

        let outcome = run_stream_session(
            &cfg,
            mode,
            id,
            st,
            &mut prefs,
            &mut session,
            &mut vdevs,
            &mut snap,
            &cmd_rx,
            &event_tx,
            &frame_sink,
            &wake,
            &stop_flag,
        );
        if vdevs.quality != prefs.quality {
            vdevs.stop_cam();
        }
        vdevs.apply_cam(prefs.virtual_cam_enabled, prefs.quality);
        vdevs.apply_mic(prefs.virtual_mic_enabled);
        session.rotation = prefs.rotation;
        snap.active_rotation = prefs.rotation;
        vdevs.clear_to_standby();
        push_standby_preview(&frame_sink);
        snap.connected = false;
        snap.phase = SessionPhase::Idle;
        snap.level_bars = 0;
        snap.vcam_status = vdevs.cam_status.clone();
        snap.vmic_status = vdevs.mic_status.clone();
        emit(&event_tx, &wake, &snap);

        if outcome.shutdown {
            break;
        }
        pending_start = outcome.restart_mode;
    }

    vdevs.stop_all();
}

#[allow(clippy::too_many_arguments)]
fn run_stream_session(
    cfg: &SessionConfig,
    mode: StreamMode,
    identity: &Identity,
    store: &mut PairedStore,
    prefs: &mut Preferences,
    session: &mut SessionState,
    vdevs: &mut VirtualDevices,
    snap: &mut WorkerSnapshot,
    cmd_rx: &Receiver<UiCommand>,
    event_tx: &Sender<WorkerSnapshot>,
    frame_sink: &FrameSink,
    wake: &WakeFn,
    stop_flag: &AtomicBool,
) -> StreamOutcome {
    let _ = session.apply(SessionEvent::BeginConnect);
    snap.phase = SessionPhase::Connecting;
    snap.connected = false;
    snap.video_frames = 0;
    snap.audio_frames = 0;
    snap.level_bars = 0;
    snap.last_saved_path = None;
    snap.notice = "Connecting over pinned mTLS TCP...".to_string();
    emit(event_tx, wake, snap);

    let (mut client, hello, host, port) = match connect_first_paired(
        identity,
        store,
        cfg.explicit_addr.as_deref(),
        cfg.gateway_ipv4.as_deref(),
        &cfg.laptop_name,
        cfg.connect_timeout,
    ) {
        Ok(res) => res,
        Err(err) => {
            let _ = session.apply(SessionEvent::Failed);
            snap.notice = format!("Connect failed: {err}");
            return StreamOutcome {
                restart_mode: None,
                shutdown: false,
            };
        }
    };

    let (peer_name, phone_hevc) = match &hello {
        CtrlMessage::HelloOk {
            name, capabilities, ..
        } => (
            name.clone(),
            capabilities.as_ref().map(|c| c.hevc).unwrap_or(false),
        ),
        _ => ("Phone".to_string(), false),
    };
    let start_codec = if phone_hevc {
        VideoCodec::Hevc
    } else {
        VideoCodec::H264
    };
    let (cw, ch) = match prefs.quality {
        Quality::P720 => (1280u32, 720u32),
        Quality::P1080 => (1920u32, 1080u32),
    };
    snap.connected = true;
    snap.peer_name = Some(peer_name.clone());
    snap.notice = format!("Connected to {peer_name} ({host}:{port}) · starting stream...");
    emit(event_tx, wake, snap);

    let start_msg = CtrlMessage::Start {
        mode,
        lens: prefs.lens,
        rotation: prefs.rotation,
        quality: prefs.quality,
        bitrate_mbps: prefs.bitrate_mbps,
        fps: 30,
        audio: prefs.use_phone_mic,
        codec: Some(start_codec),
        auto_rotate: prefs.auto_rotate,
    };
    let mut queued_commands = std::collections::VecDeque::new();
    let mut shutdown = false;
    let mut cancel = false;
    let started = client.start_stream(&start_msg, Duration::from_millis(120), || {
        shutdown |= stop_flag.load(Ordering::Relaxed);
        while let Ok(command) = cmd_rx.try_recv() {
            match command {
                UiCommand::Stop => cancel = true,
                UiCommand::Shutdown => shutdown = true,
                command => queued_commands.push_back(command),
            }
        }
        shutdown || cancel
    });
    let StartedStream {
        width: active_w,
        height: active_h,
        fps: active_fps,
        codec: active_codec,
    } = match started {
        Ok(started) => started,
        Err(err) => {
            for command in queued_commands {
                match command {
                    UiCommand::SetPrefs(next) => *prefs = next,
                    UiCommand::SetRotation(deg) => prefs.rotation = deg,
                    UiCommand::SetVirtualCam(on) => prefs.virtual_cam_enabled = on,
                    UiCommand::SetVirtualMic(on) => prefs.virtual_mic_enabled = on,
                    _ => {}
                }
            }
            let _ = session.apply(SessionEvent::Failed);
            snap.notice = err.to_string();
            return StreamOutcome {
                restart_mode: None,
                shutdown,
            };
        }
    };

    let _ = session.apply(match mode {
        StreamMode::Preview | StreamMode::Test => SessionEvent::PreviewStarted,
        StreamMode::Record => SessionEvent::RecordStarted,
    });
    snap.phase = session.phase;
    snap.notice = format!(
        "{} {active_w}×{active_h}@{active_fps} ({active_codec:?}) · mTLS TCP",
        if mode == StreamMode::Record {
            "Recording"
        } else {
            "Preview live"
        }
    );
    emit(event_tx, wake, snap);

    let decoded_video_count = Arc::new(AtomicU64::new(0));
    let decoded_video_cb = Arc::clone(&decoded_video_count);
    let sink_cb = Arc::clone(frame_sink);
    #[cfg(target_os = "linux")]
    let cam_cb = Arc::clone(&vdevs.cam);
    let mut rgba_scratch = Vec::new();
    let mut vdec = match VideoDecoder::spawn(active_codec, cw, ch, move |yuyv| {
        #[cfg(target_os = "linux")]
        if let Some(cam) = cam_cb.lock().ok().and_then(|slot| slot.clone())
            && let Ok(mut g) = cam.lock()
        {
            let _ = g.push_yuyv_frame(&yuyv);
        }
        yuyv_to_rgba_scaled(
            &yuyv,
            cw as usize,
            ch as usize,
            PREVIEW_W,
            PREVIEW_H,
            &mut rgba_scratch,
        );
        if rgba_scratch.len() == PREVIEW_W * PREVIEW_H * 4 {
            decoded_video_cb.fetch_add(1, Ordering::Relaxed);
            sink_cb(PREVIEW_W, PREVIEW_H, rgba_scratch.clone());
        }
    }) {
        Ok(d) => d,
        Err(err) => {
            let _ = session.apply(SessionEvent::Failed);
            snap.notice = format!("Video decoder failed: {err}");
            return StreamOutcome {
                restart_mode: None,
                shutdown: false,
            };
        }
    };

    let peak_db = Arc::new(AtomicI32::new(-60));
    let peak_cb = Arc::clone(&peak_db);
    #[cfg(target_os = "linux")]
    let mic_cb = Arc::clone(&vdevs.mic);
    let mut adec = match AudioDecoder::spawn(move |pcm, db| {
        peak_cb.fetch_max(db, Ordering::Relaxed);
        #[cfg(target_os = "linux")]
        if let Some(mic) = mic_cb.lock().ok().and_then(|slot| slot.clone())
            && let Ok(mut g) = mic.lock()
        {
            let _ = g.push_pcm_s16le_mono(pcm);
        }
        #[cfg(not(target_os = "linux"))]
        let _ = pcm;
    }) {
        Ok(d) => d,
        Err(err) => {
            vdec.shutdown();
            let _ = session.apply(SessionEvent::Failed);
            snap.notice = format!("Audio decoder failed: {err}");
            return StreamOutcome {
                restart_mode: None,
                shutdown: false,
            };
        }
    };

    let mut recorder = if mode == StreamMode::Record {
        match Mp4Recorder::start(
            cfg.recordings_dir.clone(),
            active_codec,
            active_w,
            active_h,
            active_fps,
        ) {
            Ok(r) => Some(r),
            Err(err) => {
                vdec.shutdown();
                adec.shutdown();
                let _ = session.apply(SessionEvent::Failed);
                snap.notice = format!("Recorder start failed: {err}");
                return StreamOutcome {
                    restart_mode: None,
                    shutdown: false,
                };
            }
        }
    } else {
        None
    };

    let mut last_hb = Instant::now();
    let mut last_meter = Instant::now();
    let mut last_recv = Instant::now();
    let mut stop_sent = false;
    let mut stop_deadline: Option<Instant> = None;
    let mut restart_mode: Option<StreamMode> = None;
    let mut shutdown = false;

    loop {
        let now = Instant::now();
        while let Some(cmd) = queued_commands
            .pop_front()
            .or_else(|| cmd_rx.try_recv().ok())
        {
            match cmd {
                UiCommand::Stop => {
                    restart_mode = None;
                    if !stop_sent {
                        let _ = session.apply(SessionEvent::RequestStop);
                        if let Ok(f) = Frame::ctrl(&CtrlMessage::Stop) {
                            let _ = client.send_frame(&f);
                        }
                        stop_sent = true;
                        stop_deadline = Some(now + Duration::from_secs(2));
                    }
                }
                UiCommand::Shutdown => {
                    shutdown = true;
                    restart_mode = None;
                    if !stop_sent {
                        if let Ok(f) = Frame::ctrl(&CtrlMessage::Stop) {
                            let _ = client.send_frame(&f);
                        }
                        stop_sent = true;
                        stop_deadline = Some(now + Duration::from_millis(800));
                    }
                }
                UiCommand::SetRotation(deg) => match session.apply(SessionEvent::Rotate(deg)) {
                    Ok(false) => {
                        prefs.rotation = deg;
                        snap.active_rotation = deg;
                        if let Ok(f) = Frame::ctrl(&CtrlMessage::SetRotation { rotation: deg }) {
                            let _ = client.send_frame(&f);
                        }
                        emit(event_tx, wake, snap);
                    }
                    Ok(true) => {
                        prefs.rotation = deg;
                        snap.active_rotation = deg;
                        restart_mode = Some(mode);
                        if let Ok(f) = Frame::ctrl(&CtrlMessage::Stop) {
                            let _ = client.send_frame(&f);
                        }
                        stop_sent = true;
                        stop_deadline = Some(now + Duration::from_secs(1));
                    }
                    Err(err) => {
                        snap.notice = err.to_string();
                        emit(event_tx, wake, snap);
                    }
                },
                UiCommand::SetVirtualCam(on) => {
                    prefs.virtual_cam_enabled = on;
                    vdevs.apply_cam(on, vdevs.quality);
                    snap.vcam_status = vdevs.cam_status.clone();
                    emit(event_tx, wake, snap);
                }
                UiCommand::SetVirtualMic(on) => {
                    prefs.virtual_mic_enabled = on;
                    vdevs.apply_mic(on);
                    snap.vmic_status = vdevs.mic_status.clone();
                    emit(event_tx, wake, snap);
                }
                UiCommand::SetPrefs(next) => {
                    let stream_changed = next.lens != prefs.lens
                        || next.quality != prefs.quality
                        || next.bitrate_mbps != prefs.bitrate_mbps
                        || next.use_phone_mic != prefs.use_phone_mic
                        || next.auto_rotate != prefs.auto_rotate;
                    let active_quality = vdevs.quality;
                    vdevs.apply_cam(next.virtual_cam_enabled, active_quality);
                    vdevs.apply_mic(next.virtual_mic_enabled);
                    snap.vcam_status = vdevs.cam_status.clone();
                    snap.vmic_status = vdevs.mic_status.clone();
                    *prefs = next;
                    if stream_changed && !stop_sent {
                        if mode == StreamMode::Record {
                            snap.notice = "Capture settings saved for the next stream".to_string();
                        } else {
                            restart_mode = Some(mode);
                        }
                    }
                    emit(event_tx, wake, snap);
                }
                UiCommand::StartRecord if mode == StreamMode::Preview && !stop_sent => {
                    restart_mode = Some(StreamMode::Record);
                }
                UiCommand::StartPreview | UiCommand::StartRecord => {}
            }
        }

        if restart_mode.is_some() && !stop_sent {
            let _ = session.apply(SessionEvent::RequestStop);
            if let Ok(frame) = Frame::ctrl(&CtrlMessage::Stop) {
                let _ = client.send_frame(&frame);
            }
            stop_sent = true;
            stop_deadline = Some(now + Duration::from_secs(1));
        }
        if stop_flag.load(Ordering::Relaxed) && !stop_sent {
            shutdown = true;
            if let Ok(f) = Frame::ctrl(&CtrlMessage::Stop) {
                let _ = client.send_frame(&f);
            }
            stop_sent = true;
            stop_deadline = Some(now + Duration::from_millis(800));
        }
        if let Some(dl) = stop_deadline
            && now >= dl
        {
            break;
        }
        if !stop_sent && now.duration_since(last_hb) >= Duration::from_millis(HEARTBEAT_INTERVAL_MS)
        {
            let _ = client.send_frame(&Frame::heartbeat());
            last_hb = now;
        }
        if !stop_sent && now.duration_since(last_recv) >= Duration::from_secs(12) {
            snap.notice = "Connection stalled (no frames or heartbeat for 12 s)".to_string();
            break;
        }
        if now.duration_since(last_meter) >= Duration::from_millis(80) {
            let db = peak_db.swap(-60, Ordering::Relaxed);
            snap.level_bars = dbfs_to_bars(db);
            snap.video_frames = decoded_video_count.load(Ordering::Relaxed);
            emit(event_tx, wake, snap);
            last_meter = now;
        }

        match client.recv_frame() {
            Ok(Some(frame)) => {
                last_recv = Instant::now();
                match frame.msg_type {
                    MsgType::Video => {
                        if let Some(rec) = &mut recorder {
                            let _ = rec.write_video(&frame.payload);
                        }
                        vdec.push(&frame.payload);
                    }
                    MsgType::Audio => {
                        snap.audio_frames += 1;
                        if let Some(rec) = &mut recorder {
                            let _ = rec.write_audio(&frame.payload);
                        }
                        adec.push(&frame.payload);
                    }
                    MsgType::Ctrl => {
                        if let Ok(CtrlMessage::Stopped { reason, .. }) = frame.parse_ctrl() {
                            snap.notice = format!("Stopped: {reason}");
                            break;
                        }
                    }
                    MsgType::Heartbeat => {}
                }
            }
            Ok(None) => {
                if !stop_sent {
                    snap.notice = "Phone disconnected".to_string();
                }
                break;
            }
            Err(err) if err.is_timeout() => {}
            Err(err) => {
                if !stop_sent {
                    snap.notice = format!("Stream ended: {err}");
                }
                break;
            }
        }
    }

    vdec.shutdown();
    adec.shutdown();
    snap.video_frames = decoded_video_count.load(Ordering::Relaxed);

    if let Some(rec) = recorder {
        match rec.finish() {
            Ok(res) => {
                let name = res
                    .final_path
                    .file_name()
                    .and_then(|n| n.to_str())
                    .unwrap_or("recording.mp4");
                snap.notice = format!("Saved {name} ({:.1}s)", res.duration_secs);
                snap.last_saved_path = Some(res.final_path);
            }
            Err(err) => {
                snap.notice = format!("Save failed: {err}");
            }
        }
    }
    let _ = session.apply(SessionEvent::RequestStop);
    let _ = session.apply(SessionEvent::Stopped);
    StreamOutcome {
        restart_mode,
        shutdown,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use phonecam_core::PairedDevice;
    use phonecam_proto::{Capabilities, read_frame};
    use phonecam_transport::build_pinned_server_config;
    use std::io::Write;
    use std::net::TcpListener;
    use std::process::Command;

    fn split_annex_b_nals(data: &[u8]) -> Vec<Vec<u8>> {
        let mut starts = Vec::new();
        let mut i = 0usize;
        while i + 3 < data.len() {
            if data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1 {
                starts.push(i);
                i += 3;
            } else if i + 4 < data.len()
                && data[i] == 0
                && data[i + 1] == 0
                && data[i + 2] == 0
                && data[i + 3] == 1
            {
                starts.push(i);
                i += 4;
            } else {
                i += 1;
            }
        }
        let mut out = Vec::new();
        for w in starts.windows(2) {
            out.push(data[w[0]..w[1]].to_vec());
        }
        if let Some(&last) = starts.last() {
            out.push(data[last..].to_vec());
        }
        out
    }

    fn split_adts_frames(data: &[u8]) -> Vec<Vec<u8>> {
        let mut out = Vec::new();
        let mut off = 0usize;
        while off + 7 <= data.len() {
            if data[off] != 0xff || (data[off + 1] & 0xf0) != 0xf0 {
                break;
            }
            let len = (((data[off + 3] & 0x03) as usize) << 11)
                | ((data[off + 4] as usize) << 3)
                | (((data[off + 5] & 0xe0) as usize) >> 5);
            if len < 7 || off + len > data.len() {
                break;
            }
            out.push(data[off..off + len].to_vec());
            off += len;
        }
        out
    }

    #[test]
    fn loopback_mtls_session_streams_decodes_records_and_restores_standby()
    -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
        let base_dir = std::env::temp_dir().join(format!(
            "phonecam-ui-loopback-{}",
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)?
                .as_nanos()
        ));
        let state_dir = base_dir.join("state");
        let rec_dir = base_dir.join("recordings");
        let tls_dir = state_dir.join("tls");
        let laptop_id = Identity::load_or_create(&tls_dir, "phonecam-laptop")?;
        let phone_id = Identity::generate("phonecam-android")?;
        let phone_fp = phone_id.sha256.clone();

        let mut store = PairedStore::open(&tls_dir)?;
        let listener = TcpListener::bind("127.0.0.1:0")?;
        let port = listener.local_addr()?.port();
        store.upsert(PairedDevice {
            device_id: phone_fp[..16].to_string(),
            name: "LoopbackPhone".to_string(),
            cert_pem: phone_id.cert_pem.clone(),
            sha256: phone_fp.clone(),
            last_ips: vec!["127.0.0.1".to_string()],
            port,
            paired_at: "2026-12-31T00:00:00Z".to_string(),
        })?;

        let h264 = Command::new("ffmpeg")
            .args([
                "-nostdin",
                "-loglevel",
                "error",
                "-f",
                "lavfi",
                "-i",
                "color=c=0x00ff00:s=320x180:d=1.0:r=30",
                "-c:v",
                "libx264",
                "-preset",
                "ultrafast",
                "-pix_fmt",
                "yuv420p",
                "-g",
                "15",
                "-f",
                "h264",
                "pipe:1",
            ])
            .output()?
            .stdout;
        let aac = Command::new("ffmpeg")
            .args([
                "-nostdin",
                "-loglevel",
                "error",
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=440:sample_rate=48000:duration=1.0",
                "-ac",
                "1",
                "-c:a",
                "aac",
                "-b:a",
                "64k",
                "-f",
                "adts",
                "pipe:1",
            ])
            .output()?
            .stdout;
        let nals = split_annex_b_nals(&h264);
        let adts = split_adts_frames(&aac);
        assert!(!nals.is_empty() && !adts.is_empty());

        let server_cfg = build_pinned_server_config(&phone_id, &laptop_id.sha256)?;
        let server_thread = thread::spawn(
            move || -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
                let (tcp, _) = listener.accept()?;
                tcp.set_nodelay(true)?;
                tcp.set_read_timeout(Some(Duration::from_millis(50)))?;
                let conn = rustls::ServerConnection::new(server_cfg)?;
                let mut tls = rustls::StreamOwned::new(conn, tcp);

                let hello = read_frame(&mut tls)?.ok_or("missing hello")?;
                assert!(matches!(hello.parse_ctrl()?, CtrlMessage::Hello { .. }));
                let hello_ok = Frame::ctrl(&CtrlMessage::HelloOk {
                    v: phonecam_proto::PROTOCOL_VERSION,
                    device_id: "phone1".to_string(),
                    name: "LoopbackPhone".to_string(),
                    capabilities: Some(Capabilities {
                        video: vec!["h264".to_string()],
                        fps: 30,
                        bitrates: vec![8, 16],
                        audio_hz: 48_000,
                        rotation_egl: true,
                        hevc: false,
                        studio_controls: false,
                        studio_looks: false,
                    }),
                })?;
                tls.write_all(&hello_ok.encode_to_vec()?)?;
                tls.flush()?;

                let start = read_frame(&mut tls)?.ok_or("missing start")?;
                assert!(matches!(start.parse_ctrl()?, CtrlMessage::Start { .. }));
                let started = Frame::ctrl(&CtrlMessage::Started {
                    width: 320,
                    height: 180,
                    fps: 30,
                    audio: true,
                    codec: Some(VideoCodec::H264),
                    audio_hz: 48_000,
                    audio_channels: 1,
                    session_id: Some("sess1".to_string()),
                })?;
                tls.write_all(&started.encode_to_vec()?)?;
                tls.flush()?;

                for (i, nal) in nals.iter().enumerate() {
                    let vf = Frame {
                        msg_type: MsgType::Video,
                        pts_us: (i as u64) * 33_333,
                        payload: nal.clone(),
                    };
                    if tls.write_all(&vf.encode_to_vec()?).is_err() {
                        break;
                    }
                    if i < adts.len() {
                        let af = Frame {
                            msg_type: MsgType::Audio,
                            pts_us: (i as u64) * 21_333,
                            payload: adts[i].clone(),
                        };
                        if tls.write_all(&af.encode_to_vec()?).is_err() {
                            break;
                        }
                    }
                    let _ = tls.flush();
                    thread::sleep(Duration::from_millis(8));
                }

                let deadline = Instant::now() + Duration::from_secs(4);
                while Instant::now() < deadline {
                    match read_frame(&mut tls) {
                        Ok(Some(f)) if f.msg_type == MsgType::Ctrl => {
                            if matches!(f.parse_ctrl(), Ok(CtrlMessage::Stop)) {
                                let stopped = Frame::ctrl(&CtrlMessage::Stopped {
                                    reason: "user_stop".to_string(),
                                    drained: Some(true),
                                })?;
                                let _ = tls.write_all(&stopped.encode_to_vec()?);
                                let _ = tls.flush();
                                break;
                            }
                        }
                        Ok(Some(_)) => {}
                        Ok(None) => break,
                        Err(_) => {}
                    }
                }
                Ok(())
            },
        );

        let got_frames = Arc::new(AtomicU64::new(0));
        let got_frames_cb = Arc::clone(&got_frames);
        let sink: FrameSink = Arc::new(move |w, h, rgba| {
            if w == PREVIEW_W && h == PREVIEW_H && rgba.len() == w * h * 4 {
                got_frames_cb.fetch_add(1, Ordering::Relaxed);
            }
        });
        let wake: WakeFn = Arc::new(|| {});

        let mut handle = SessionHandle::spawn(
            SessionConfig {
                state_dir,
                recordings_dir: rec_dir,
                gateway_ipv4: None,
                explicit_addr: Some(format!("127.0.0.1:{port}")),
                laptop_name: "test-host".to_string(),
                initial_prefs: Preferences::default(),
                enable_virtual_devices: false,
                connect_timeout: Duration::from_secs(3),
            },
            sink,
            wake,
        );
        handle.send(UiCommand::StartRecord);

        let mut saw_recording = false;
        let mut saw_audio = false;
        let mut saw_blocked_rotate = false;
        let mut peak_bars = 0usize;
        let deadline = Instant::now() + Duration::from_secs(8);
        let mut stop_sent = false;
        let mut saved_path: Option<PathBuf> = None;

        while Instant::now() < deadline {
            if let Some(ev) = handle.try_recv_latest() {
                if ev.phase == SessionPhase::Recording && !saw_recording {
                    saw_recording = true;
                    // Cross-parity rotation while recording must be blocked.
                    handle.send(UiCommand::SetRotation(90));
                }
                if ev.notice.contains("not allowed while recording") {
                    saw_blocked_rotate = true;
                }
                if ev.audio_frames > 0 {
                    saw_audio = true;
                }
                peak_bars = peak_bars.max(ev.level_bars);
                if saw_recording && saw_blocked_rotate && ev.audio_frames >= 5 && !stop_sent {
                    handle.send(UiCommand::Stop);
                    stop_sent = true;
                }
                if let Some(path) = ev.last_saved_path {
                    saved_path = Some(path);
                    break;
                }
            }
            thread::sleep(Duration::from_millis(25));
        }

        handle.shutdown();
        let _ = server_thread.join();

        assert!(saw_recording, "worker never entered Recording phase");
        assert!(
            saw_blocked_rotate,
            "cross-parity rotation was not blocked during recording"
        );
        assert!(saw_audio, "no audio frames received");
        assert!(peak_bars > 0, "audio peak meter never lit up");
        assert!(
            got_frames.load(Ordering::Relaxed) > 0,
            "preview sink received no frames"
        );
        let saved = saved_path.ok_or("expected saved MP4 path")?;
        assert!(saved.exists(), "saved MP4 missing at {}", saved.display());
        let _ = std::fs::remove_dir_all(&base_dir);
        Ok(())
    }
}
