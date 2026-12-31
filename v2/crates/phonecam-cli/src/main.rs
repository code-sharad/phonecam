use clap::{Parser, Subcommand, ValueEnum};
use phonecam_core::{
    CheckStatus, PairedStore, PlatformBackend, Preferences, VideoCanvasConfig,
    VirtualCameraBackend, VirtualMicBackend,
};
use phonecam_media::{AudioDecoder, Mp4Recorder, VideoDecoder};
use phonecam_proto::{
    CtrlMessage, DEFAULT_PORT, Frame, HEARTBEAT_INTERVAL_MS, Lens, MsgType, Quality, StreamMode,
    VideoCodec,
};
use phonecam_transport::{
    Identity, candidate_endpoints, connect_first_paired, pair_with_code, resolve_socket_addr,
};
use std::io::ErrorKind;
use std::process::ExitCode;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

#[derive(Debug, Parser)]
#[command(
    name = "phonecam-v2",
    about = "PhoneCam v2 cross-platform CLI & diagnostics (mTLS TCP)"
)]
struct Cli {
    #[command(subcommand)]
    cmd: Command,
}

#[derive(Debug, Clone, Copy, ValueEnum)]
enum CliMode {
    Preview,
    Record,
}

#[derive(Debug, Clone, Copy, ValueEnum)]
enum CliLens {
    Back,
    Front,
}

#[derive(Debug, Subcommand)]
enum Command {
    /// Inspect system readiness, virtual camera, virtual microphone, and transport.
    Doctor {
        /// Emit machine-readable JSON output.
        #[arg(long)]
        json: bool,
    },
    /// Show identity fingerprint, paired device count, and defaults.
    Status,
    /// Hold virtual camera & virtual mic live in standby until Ctrl-C (or --seconds).
    Standby {
        #[arg(long, default_value_t = 1080)]
        quality: u32,
        #[arg(long)]
        seconds: Option<u64>,
    },
    /// Probe the paired phone over pinned mTLS TCP and print its capabilities.
    Probe {
        #[arg(long)]
        addr: Option<String>,
    },
    /// Pair with the phone using its single-use 6-digit numeric code.
    PairCode {
        #[arg(long)]
        code: String,
        #[arg(long)]
        addr: Option<String>,
    },
    /// Stream phone camera & mic over mTLS TCP to virtual devices (and optional MP4).
    Stream {
        #[arg(long, value_enum, default_value_t = CliMode::Preview)]
        mode: CliMode,
        #[arg(long, value_enum, default_value_t = CliLens::Back)]
        lens: CliLens,
        #[arg(long, default_value_t = 0)]
        rotate: u16,
        #[arg(long, default_value_t = 1080)]
        quality: u32,
        #[arg(long, default_value_t = 16)]
        bitrate: u32,
        #[arg(long)]
        addr: Option<String>,
        #[arg(long)]
        seconds: Option<u64>,
        #[arg(long)]
        no_vcam: bool,
        #[arg(long)]
        no_vmic: bool,
    },
}

fn current_platform() -> Box<dyn PlatformBackend> {
    #[cfg(target_os = "windows")]
    {
        Box::new(phonecam_platform_windows::WindowsPlatform)
    }
    #[cfg(not(target_os = "windows"))]
    {
        Box::new(phonecam_platform_linux::LinuxPlatform)
    }
}

fn laptop_name() -> String {
    std::env::var("HOSTNAME")
        .or_else(|_| std::env::var("COMPUTERNAME"))
        .unwrap_or_else(|_| "phonecam-desktop".to_string())
}

fn run_doctor(platform: &dyn PlatformBackend, json: bool) -> ExitCode {
    let checks = platform.doctor_checks();
    if json {
        match serde_json::to_string_pretty(&checks) {
            Ok(text) => println!("{text}"),
            Err(err) => {
                eprintln!("error: {err}");
                return ExitCode::FAILURE;
            }
        }
    } else {
        println!(
            "PhoneCam v2 doctor ({}) · transport: mTLS TCP (default)",
            platform.os_name()
        );
        for check in &checks {
            let tag = match check.status {
                CheckStatus::Ok => "ok",
                CheckStatus::Warn => "warn",
                CheckStatus::Fail => "fail",
            };
            println!("  [{tag:4}] {}: {}", check.area, check.summary);
            if let Some(fix) = &check.fix {
                println!("         fix: {fix}");
            }
        }
    }
    if checks.iter().any(|c| c.status == CheckStatus::Fail) {
        ExitCode::FAILURE
    } else {
        ExitCode::SUCCESS
    }
}

struct StreamOpts {
    mode: CliMode,
    lens: CliLens,
    rotate: u16,
    quality: u32,
    bitrate: u32,
    addr: Option<String>,
    seconds: Option<u64>,
    no_vcam: bool,
    no_vmic: bool,
}

fn run_stream(platform: &dyn PlatformBackend, opts: StreamOpts) -> ExitCode {
    let StreamOpts {
        mode,
        lens,
        rotate,
        quality: quality_num,
        bitrate,
        addr,
        seconds,
        no_vcam,
        no_vmic,
    } = opts;
    let quality = if quality_num == 720 {
        Quality::P720
    } else {
        Quality::P1080
    };
    let (cw, ch) = if quality == Quality::P720 {
        (1280, 720)
    } else {
        (1920, 1080)
    };
    let rotation = if matches!(rotate, 0 | 90 | 180 | 270) {
        rotate
    } else {
        0
    };
    let safe_bitrate = if matches!(bitrate, 4 | 8 | 12 | 16 | 24) {
        bitrate
    } else {
        16
    };

    let stop_flag = Arc::new(AtomicBool::new(false));
    let stop_cb = Arc::clone(&stop_flag);
    let _ = ctrlc::set_handler(move || {
        stop_cb.store(true, Ordering::Relaxed);
    });

    #[cfg(target_os = "linux")]
    let vcam_shared: Option<Arc<Mutex<phonecam_platform_linux::LinuxVirtualCam>>> = if !no_vcam {
        let mut cam = phonecam_platform_linux::LinuxVirtualCam::default();
        match cam.start(VideoCanvasConfig {
            width: cw,
            height: ch,
            fps: 30,
        }) {
            Ok(state) => {
                println!("vcam: {state:?}");
                Some(Arc::new(Mutex::new(cam)))
            }
            Err(err) => {
                eprintln!("warn: virtual camera unavailable: {err}");
                None
            }
        }
    } else {
        None
    };
    #[cfg(not(target_os = "linux"))]
    let _ = (no_vcam, cw, ch);

    #[cfg(target_os = "linux")]
    let vmic_shared: Option<Arc<Mutex<phonecam_platform_linux::LinuxVirtualMic>>> = if !no_vmic {
        let mut mic = phonecam_platform_linux::LinuxVirtualMic::default();
        match mic.start() {
            Ok(state) => {
                println!("vmic: {state:?}");
                Some(Arc::new(Mutex::new(mic)))
            }
            Err(err) => {
                eprintln!("warn: virtual mic unavailable: {err}");
                None
            }
        }
    } else {
        None
    };
    #[cfg(not(target_os = "linux"))]
    let _ = no_vmic;

    let tls_dir = platform.state_dir().join("tls");
    let identity = match Identity::load_or_create(&tls_dir, "phonecam-laptop") {
        Ok(id) => id,
        Err(err) => {
            eprintln!("error: identity: {err}");
            return ExitCode::FAILURE;
        }
    };
    let mut store = match PairedStore::open(&tls_dir) {
        Ok(s) => s,
        Err(err) => {
            eprintln!("error: paired store: {err}");
            return ExitCode::FAILURE;
        }
    };
    let gw = platform.default_gateway_ipv4();
    let (mut client, hello, host, port) = match connect_first_paired(
        &identity,
        &mut store,
        addr.as_deref(),
        gw.as_deref(),
        &laptop_name(),
        Duration::from_secs(5),
    ) {
        Ok(res) => res,
        Err(err) => {
            eprintln!("error: could not reach paired phone: {err}");
            return ExitCode::FAILURE;
        }
    };
    let phone_hevc = match &hello {
        CtrlMessage::HelloOk { capabilities, .. } => {
            capabilities.as_ref().map(|c| c.hevc).unwrap_or(false)
        }
        _ => false,
    };
    let start_codec = if phone_hevc {
        VideoCodec::Hevc
    } else {
        VideoCodec::H264
    };
    println!("connected: {host}:{port} (codec={start_codec:?})");

    let start_msg = CtrlMessage::Start {
        mode: match mode {
            CliMode::Preview => StreamMode::Preview,
            CliMode::Record => StreamMode::Record,
        },
        lens: match lens {
            CliLens::Back => Lens::Back,
            CliLens::Front => Lens::Front,
        },
        rotation,
        quality,
        bitrate_mbps: safe_bitrate,
        fps: 30,
        audio: true,
        codec: Some(start_codec),
        auto_rotate: false,
    };
    let start_frame = match Frame::ctrl(&start_msg) {
        Ok(f) => f,
        Err(err) => {
            eprintln!("error: {err}");
            return ExitCode::FAILURE;
        }
    };
    if let Err(err) = client.send_frame(&start_frame) {
        eprintln!("error: failed sending start: {err}");
        return ExitCode::FAILURE;
    }

    let _ = client.set_read_timeout(Some(Duration::from_millis(250)));
    let started_deadline = Instant::now() + Duration::from_secs(10);
    let (active_w, active_h, active_fps, active_codec) = loop {
        if stop_flag.load(Ordering::Relaxed) || Instant::now() >= started_deadline {
            eprintln!("error: timed out waiting for phone start acknowledgement");
            return ExitCode::FAILURE;
        }
        match client.recv_frame() {
            Ok(Some(frame)) if frame.msg_type == MsgType::Ctrl => match frame.parse_ctrl() {
                Ok(CtrlMessage::Started {
                    width,
                    height,
                    fps,
                    codec,
                    ..
                }) => {
                    break (width, height, fps.max(1), codec.unwrap_or(VideoCodec::H264));
                }
                Ok(CtrlMessage::Error { message, .. }) => {
                    eprintln!("error: phone rejected start: {message}");
                    return ExitCode::FAILURE;
                }
                _ => {}
            },
            Ok(Some(_)) => {}
            Ok(None) => {
                eprintln!("error: phone disconnected before start");
                return ExitCode::FAILURE;
            }
            Err(phonecam_transport::TransportError::Io(e))
                if matches!(e.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut) => {}
            Err(phonecam_transport::TransportError::Protocol(phonecam_proto::ProtoError::Io(e)))
                if matches!(e.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut) => {}
            Err(err) => {
                eprintln!("error: {err}");
                return ExitCode::FAILURE;
            }
        }
    };

    println!("streaming: {active_w}x{active_h} @ {active_fps} fps ({active_codec:?})");
    #[cfg(target_os = "linux")]
    let vcam_cb = vcam_shared.clone();
    let mut vdec = match VideoDecoder::spawn(active_codec, cw, ch, move |_frame| {
        #[cfg(target_os = "linux")]
        if let Some(cam) = &vcam_cb
            && let Ok(mut g) = cam.lock()
        {
            let _ = g.push_yuyv_frame(&_frame);
        }
    }) {
        Ok(d) => d,
        Err(err) => {
            eprintln!("error: video decoder failed: {err}");
            return ExitCode::FAILURE;
        }
    };

    #[cfg(target_os = "linux")]
    let vmic_cb = vmic_shared.clone();
    let peak_db = Arc::new(Mutex::new(-60i32));
    let peak_cb = Arc::clone(&peak_db);
    let mut adec = match AudioDecoder::spawn(move |_pcm, db| {
        if let Ok(mut p) = peak_cb.lock()
            && db > *p
        {
            *p = db;
        }
        #[cfg(target_os = "linux")]
        if let Some(mic) = &vmic_cb
            && let Ok(mut g) = mic.lock()
        {
            let _ = g.push_pcm_s16le_mono(_pcm);
        }
    }) {
        Ok(d) => d,
        Err(err) => {
            eprintln!("error: audio decoder failed: {err}");
            return ExitCode::FAILURE;
        }
    };

    let mut recorder = if matches!(mode, CliMode::Record) {
        match Mp4Recorder::start(
            platform.recordings_dir(),
            active_codec,
            active_w,
            active_h,
            active_fps,
        ) {
            Ok(r) => Some(r),
            Err(err) => {
                eprintln!("error: recorder start failed: {err}");
                return ExitCode::FAILURE;
            }
        }
    } else {
        None
    };

    let began = Instant::now();
    let mut last_hb = Instant::now();
    let mut last_report = Instant::now();
    let mut last_recv = Instant::now();
    let mut video_frames = 0u64;
    let mut audio_frames = 0u64;
    let mut video_bytes = 0u64;
    let mut stop_sent = false;
    let mut stop_deadline: Option<Instant> = None;

    loop {
        let now = Instant::now();
        let hit_limit = seconds.map(|s| now.duration_since(began).as_secs() >= s).unwrap_or(false);
        if !stop_sent && (stop_flag.load(Ordering::Relaxed) || hit_limit) {
            if let Ok(f) = Frame::ctrl(&CtrlMessage::Stop) {
                let _ = client.send_frame(&f);
            }
            stop_sent = true;
            stop_deadline = Some(now + Duration::from_secs(2));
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
            eprintln!("error: connection stalled (no frames or heartbeat for 12 s)");
            break;
        }
        if now.duration_since(last_report) >= Duration::from_secs(1) {
            let db = peak_db.lock().map(|mut g| std::mem::replace(&mut *g, -60)).unwrap_or(-60);
            println!(
                "stats: video_frames={video_frames} audio_frames={audio_frames} \
                 mbps={:.2} mic_peak={db}dBFS",
                (video_bytes as f64 * 8.0) / 1_000_000.0
            );
            video_bytes = 0;
            last_report = now;
        }

        match client.recv_frame() {
            Ok(Some(frame)) => {
                last_recv = Instant::now();
                match frame.msg_type {
                    MsgType::Video => {
                        video_frames += 1;
                        video_bytes += frame.payload.len() as u64;
                        if let Some(rec) = &mut recorder {
                            let _ = rec.write_video(&frame.payload);
                        }
                        vdec.push(&frame.payload);
                    }
                    MsgType::Audio => {
                        audio_frames += 1;
                        if let Some(rec) = &mut recorder {
                            let _ = rec.write_audio(&frame.payload);
                        }
                        adec.push(&frame.payload);
                    }
                    MsgType::Ctrl => {
                        if let Ok(CtrlMessage::Stopped { reason, .. }) = frame.parse_ctrl() {
                            println!("stopped: {reason}");
                            break;
                        }
                    }
                    MsgType::Heartbeat => {}
                }
            }
            Ok(None) => break,
            Err(phonecam_transport::TransportError::Io(e))
                if matches!(e.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut) => {}
            Err(phonecam_transport::TransportError::Protocol(phonecam_proto::ProtoError::Io(e)))
                if matches!(e.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut) => {}
            Err(err) => {
                if !stop_sent {
                    eprintln!("error: stream ended: {err}");
                }
                break;
            }
        }
    }

    vdec.shutdown();
    adec.shutdown();
    #[cfg(target_os = "linux")]
    {
        if let Some(cam) = &vcam_shared
            && let Ok(mut g) = cam.lock()
        {
            g.clear_to_standby();
            g.stop();
        }
        if let Some(mic) = &vmic_shared
            && let Ok(mut g) = mic.lock()
        {
            g.clear_buffer();
            g.stop();
        }
    }

    if let Some(rec) = recorder {
        match rec.finish() {
            Ok(res) => println!(
                "saved: {} ({:.2}s, {} video frames, {} audio frames)",
                res.final_path.display(),
                res.duration_secs,
                res.video_frames,
                res.audio_frames
            ),
            Err(err) => {
                eprintln!("error: save failed: {err}");
                return ExitCode::FAILURE;
            }
        }
    }
    ExitCode::SUCCESS
}

fn main() -> ExitCode {
    let cli = Cli::parse();
    let platform = current_platform();
    match cli.cmd {
        Command::Doctor { json } => run_doctor(platform.as_ref(), json),
        Command::Status => {
            let state_dir = platform.state_dir();
            let tls_dir = state_dir.join("tls");
            let prefs = Preferences::load(&state_dir);
            let paired = PairedStore::open(&tls_dir)
                .map(|s| s.all().len())
                .unwrap_or(0);
            let fp = Identity::load_or_create(&tls_dir, "phonecam-laptop")
                .map(|id| id.sha256[..12].to_string())
                .unwrap_or_else(|_| "unavailable".to_string());
            println!(
                "os={} state={} paired={} laptop_fp={} default_vcam={} default_vmic={} gateway={}",
                platform.os_name(),
                state_dir.display(),
                paired,
                fp,
                prefs.virtual_cam_enabled,
                prefs.virtual_mic_enabled,
                platform
                    .default_gateway_ipv4()
                    .unwrap_or_else(|| "none".to_string())
            );
            ExitCode::SUCCESS
        }
        Command::Standby { quality, seconds } => {
            let stop_flag = Arc::new(AtomicBool::new(false));
            let stop_cb = Arc::clone(&stop_flag);
            let _ = ctrlc::set_handler(move || {
                stop_cb.store(true, Ordering::Relaxed);
            });
            let (cw, ch) = if quality == 720 { (1280, 720) } else { (1920, 1080) };
            #[cfg(target_os = "linux")]
            {
                let mut cam = phonecam_platform_linux::LinuxVirtualCam::default();
                let mut mic = phonecam_platform_linux::LinuxVirtualMic::default();
                match cam.start(VideoCanvasConfig {
                    width: cw,
                    height: ch,
                    fps: 30,
                }) {
                    Ok(st) => println!("vcam: {st:?}"),
                    Err(err) => eprintln!("warn: vcam: {err}"),
                }
                match mic.start() {
                    Ok(st) => println!("vmic: {st:?}"),
                    Err(err) => eprintln!("warn: vmic: {err}"),
                }
                let began = Instant::now();
                while !stop_flag.load(Ordering::Relaxed) {
                    if seconds.map(|s| began.elapsed().as_secs() >= s).unwrap_or(false) {
                        break;
                    }
                    std::thread::sleep(Duration::from_millis(100));
                }
                cam.stop();
                mic.stop();
                println!("stopped");
            }
            #[cfg(not(target_os = "linux"))]
            {
                let _ = (cw, ch, seconds, stop_flag);
                eprintln!("standby virtual devices are implemented on Linux; Windows 11 backend is Phase 3");
                return ExitCode::FAILURE;
            }
            ExitCode::SUCCESS
        }
        Command::Probe { addr } => {
            let tls_dir = platform.state_dir().join("tls");
            let Ok(identity) = Identity::load_or_create(&tls_dir, "phonecam-laptop") else {
                eprintln!("error: could not load laptop TLS identity");
                return ExitCode::FAILURE;
            };
            let Ok(mut store) = PairedStore::open(&tls_dir) else {
                eprintln!("error: could not open paired store");
                return ExitCode::FAILURE;
            };
            let gw = platform.default_gateway_ipv4();
            match connect_first_paired(
                &identity,
                &mut store,
                addr.as_deref(),
                gw.as_deref(),
                &laptop_name(),
                Duration::from_secs(3),
            ) {
                Ok((_client, hello, host, port)) => {
                    let out = serde_json::json!({
                        "state": "ready",
                        "ip": host,
                        "port": port,
                        "hello": hello,
                    });
                    println!("{out}");
                    ExitCode::SUCCESS
                }
                Err(err) => {
                    eprintln!("error: {err}");
                    ExitCode::FAILURE
                }
            }
        }
        Command::PairCode { code, addr } => {
            let tls_dir = platform.state_dir().join("tls");
            let Ok(identity) = Identity::load_or_create(&tls_dir, "phonecam-laptop") else {
                eprintln!("error: could not load laptop TLS identity");
                return ExitCode::FAILURE;
            };
            let Ok(mut store) = PairedStore::open(&tls_dir) else {
                eprintln!("error: could not open paired store");
                return ExitCode::FAILURE;
            };
            let gw = platform.default_gateway_ipv4();
            let candidates =
                candidate_endpoints(None, addr.as_deref(), gw.as_deref(), DEFAULT_PORT);
            let mut last_err = String::from("no candidate phone address found");
            for (host, port) in candidates {
                let Ok(sock_addr) = resolve_socket_addr(&host, port) else {
                    continue;
                };
                match pair_with_code(
                    sock_addr,
                    &identity,
                    &laptop_name(),
                    &code,
                    Duration::from_secs(10),
                ) {
                    Ok(rec) => {
                        if let Err(err) = store.upsert(rec.clone()) {
                            eprintln!("error: could not save pairing: {err}");
                            return ExitCode::FAILURE;
                        }
                        println!(
                            "paired: {} ({}:{}) [{}]",
                            rec.name,
                            host,
                            port,
                            &rec.sha256[..12.min(rec.sha256.len())]
                        );
                        return ExitCode::SUCCESS;
                    }
                    Err(err) => {
                        last_err = err.to_string();
                    }
                }
            }
            eprintln!("error: {last_err}");
            ExitCode::FAILURE
        }
        Command::Stream {
            mode,
            lens,
            rotate,
            quality,
            bitrate,
            addr,
            seconds,
            no_vcam,
            no_vmic,
        } => run_stream(
            platform.as_ref(),
            StreamOpts {
                mode,
                lens,
                rotate,
                quality,
                bitrate,
                addr,
                seconds,
                no_vcam,
                no_vmic,
            },
        ),
    }
}
