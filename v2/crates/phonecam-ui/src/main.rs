//! PhoneCam v2 native GPU UI built on pinned `anomalyco/rune`.
//!
//! - Zero unsafe code (`#![forbid(unsafe_code)]`).
//! - Uses `NativeSurface` (`Format::Rgbx`) so live camera frames render GPU-natively
//!   from the exact same single video decode feeding the virtual camera.
//! - Headless `--snap <file.png> --scene <name>` verification works with no display server
//!   and never touches user state, network sockets, or virtual devices.

#![forbid(unsafe_code)]

mod session_worker;

use phonecam_core::{MonitorMode, PlatformBackend, Preferences, SessionPhase, TransportKind};
use phonecam_media::{make_standby_yuyv, yuyv_to_rgba};
use phonecam_proto::{Lens, Quality, is_same_rotation_parity};
use rune::native_surface::{ByteFrame, ColorInfo, Format};
use rune::tok::TextStyle;
use rune::{AppSpec, Color, Cx, El, NativeSurface, SurfaceFit, Tx, Waker, col, el, row, text};
use session_worker::{FrameSink, PREVIEW_H, PREVIEW_W, SessionConfig, SessionHandle, UiCommand};
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

#[derive(Clone, Copy)]
struct Palette {
    bg: Color,
    card: Color,
    ctrl: Color,
    border: Color,
    border_strong: Color,
    divider: Color,
    fg: Color,
    muted: Color,
    accent: Color,
    accent_fg: Color,
    tally: Color,
    ok: Color,
    warn: Color,
    stage: Color,
    stage_muted: Color,
}

fn palette(light: bool) -> Palette {
    if light {
        Palette {
            bg: Color::srgb(0xecebe6),
            card: Color::srgb(0xf6f5f1),
            ctrl: Color::srgb(0xe2e0d9),
            border: Color::srgb(0xc9c6bc),
            border_strong: Color::srgb(0x141414),
            divider: Color::srgb(0xd4d1c8),
            fg: Color::srgb(0x141414),
            muted: Color::srgb(0x585650),
            accent: Color::srgb(0x141414),
            accent_fg: Color::srgb(0xf6f5f1),
            tally: Color::srgb(0xff551a),
            ok: Color::srgb(0x1b6e42),
            warn: Color::srgb(0xb85d00),
            stage: Color::srgb(0x111110),
            stage_muted: Color::srgb(0x9c9b93),
        }
    } else {
        Palette {
            bg: Color::srgb(0x111110),
            card: Color::srgb(0x1d1d1b),
            ctrl: Color::srgb(0x282825),
            border: Color::srgb(0x343430),
            border_strong: Color::srgb(0xecebe6),
            divider: Color::srgb(0x2e2e2a),
            fg: Color::srgb(0xf2f1ec),
            muted: Color::srgb(0xa1a098),
            accent: Color::srgb(0xf2f1ec),
            accent_fg: Color::srgb(0x111110),
            tally: Color::srgb(0xff551a),
            ok: Color::srgb(0x3dbb78),
            warn: Color::srgb(0xf2a93b),
            stage: Color::srgb(0x050505),
            stage_muted: Color::srgb(0x9a9991),
        }
    }
}

const W_REGULAR: f32 = 400.0;
const W_MEDIUM: f32 = 500.0;
const W_SEMIBOLD: f32 = 600.0;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ActiveMode {
    Idle,
    Connecting,
    Preview,
    Recording,
}

struct AppState {
    prefs: Preferences,
    light_mode: bool,
    mode: ActiveMode,
    connected: bool,
    vcam_status: String,
    vmic_status: String,
    surface: NativeSurface,
    level_bars: usize,
    notice: String,
    state_dir: Option<PathBuf>,
    worker: Option<SessionHandle>,
}

impl AppState {
    fn save_and_sync_prefs(&self) {
        if let Some(dir) = &self.state_dir {
            let _ = self.prefs.save(dir);
        }
        if let Some(worker) = &self.worker {
            worker.send(UiCommand::SetPrefs(self.prefs.clone()));
        }
    }

    fn set_lens(&mut self, lens: Lens) {
        self.prefs.lens = lens;
        self.prefs.rotation = match lens {
            Lens::Back => self.prefs.rear_rotation,
            Lens::Front => self.prefs.front_rotation,
        };
        self.save_and_sync_prefs();
    }

    fn set_rotation(&mut self, deg: u16) {
        if self.worker.is_some()
            && self.mode == ActiveMode::Recording
            && !is_same_rotation_parity(self.prefs.rotation, deg)
        {
            if let Some(worker) = &self.worker {
                worker.send(UiCommand::SetRotation(deg));
            }
            return;
        }
        self.prefs.rotation = deg;
        match self.prefs.lens {
            Lens::Back => self.prefs.rear_rotation = deg,
            Lens::Front => self.prefs.front_rotation = deg,
        }
        self.save_and_sync_prefs();
        if let Some(worker) = &self.worker {
            worker.send(UiCommand::SetRotation(deg));
        }
    }

    fn set_virtual_cam(&mut self, enabled: bool) {
        self.prefs.virtual_cam_enabled = enabled;
        self.save_and_sync_prefs();
        if let Some(worker) = &self.worker {
            worker.send(UiCommand::SetVirtualCam(enabled));
        } else {
            self.vcam_status = if enabled {
                "Standby · YUYV".to_string()
            } else {
                "Off".to_string()
            };
        }
    }

    fn set_virtual_mic(&mut self, enabled: bool) {
        self.prefs.virtual_mic_enabled = enabled;
        self.save_and_sync_prefs();
        if let Some(worker) = &self.worker {
            worker.send(UiCommand::SetVirtualMic(enabled));
        }
    }

    fn toggle_preview(&mut self) {
        if let Some(worker) = &self.worker {
            if matches!(self.mode, ActiveMode::Preview | ActiveMode::Connecting) {
                worker.send(UiCommand::Stop);
            } else if self.mode == ActiveMode::Idle {
                self.mode = ActiveMode::Connecting;
                worker.send(UiCommand::StartPreview);
            }
        } else {
            self.mode = if self.mode == ActiveMode::Preview {
                ActiveMode::Idle
            } else {
                ActiveMode::Preview
            };
        }
    }

    fn toggle_record(&mut self) {
        if let Some(worker) = &self.worker {
            if matches!(self.mode, ActiveMode::Recording | ActiveMode::Connecting) {
                worker.send(UiCommand::Stop);
            } else {
                self.mode = ActiveMode::Connecting;
                worker.send(UiCommand::StartRecord);
            }
        } else {
            self.mode = if self.mode == ActiveMode::Recording {
                ActiveMode::Idle
            } else {
                ActiveMode::Recording
            };
        }
    }
}

impl Default for AppState {
    fn default() -> Self {
        let surface = NativeSurface::new();
        let standby = make_standby_yuyv(PREVIEW_W, PREVIEW_H);
        let mut rgba = Vec::new();
        yuyv_to_rgba(&standby, PREVIEW_W, PREVIEW_H, &mut rgba);
        let _ = surface.push_bytes(
            ByteFrame::new(
                PREVIEW_W as u32,
                PREVIEW_H as u32,
                Format::Rgbx,
                ColorInfo::default(),
                [rgba, Vec::new()],
            ),
            0,
        );
        Self {
            prefs: Preferences::default(),
            light_mode: true,
            mode: ActiveMode::Idle,
            connected: false,
            vcam_status: "Standby · YUYV".to_string(),
            vmic_status: "Ready · 48 kHz mono".to_string(),
            surface,
            level_bars: 6,
            notice: "mTLS TCP transport · virtual devices active by default".to_string(),
            state_dir: None,
            worker: None,
        }
    }
}

fn is_headless_cli() -> bool {
    std::env::args().any(|a| {
        matches!(
            a.as_str(),
            "--snap" | "--frames" | "--first-pixels" | "--tree" | "--trace" | "--strip"
        )
    })
}

fn current_platform() -> Option<Box<dyn PlatformBackend>> {
    #[cfg(target_os = "linux")]
    {
        Some(Box::new(phonecam_platform_linux::LinuxPlatform))
    }
    #[cfg(target_os = "windows")]
    {
        Some(Box::new(phonecam_platform_windows::WindowsPlatform))
    }
    #[cfg(not(any(target_os = "linux", target_os = "windows")))]
    {
        None
    }
}

fn laptop_name() -> String {
    std::env::var("HOSTNAME")
        .or_else(|_| std::env::var("COMPUTERNAME"))
        .unwrap_or_else(|_| "phonecam-desktop".to_string())
}

fn setup(s: &mut AppState, wake: Waker) {
    s.surface.set_waker(wake.clone());
    if is_headless_cli() {
        return;
    }
    let Some(plat) = current_platform() else {
        return;
    };
    let state_dir = plat.state_dir();
    let recordings_dir = plat.recordings_dir();
    let gateway_ipv4 = plat.default_gateway_ipv4();
    let prefs = Preferences::load(&state_dir);
    let explicit_addr = prefs.last_companion_addr.clone();
    s.prefs = prefs.clone();
    s.state_dir = Some(state_dir.clone());
    s.level_bars = 0;

    let surf = s.surface.clone();
    let frame_sink: FrameSink = Arc::new(move |w, h, rgba| {
        let _ = surf.push_bytes(
            ByteFrame::new(
                w as u32,
                h as u32,
                Format::Rgbx,
                ColorInfo::default(),
                [rgba, Vec::new()],
            ),
            0,
        );
    });
    let worker = SessionHandle::spawn(
        SessionConfig {
            state_dir,
            recordings_dir,
            gateway_ipv4,
            explicit_addr,
            laptop_name: laptop_name(),
            initial_prefs: prefs,
            enable_virtual_devices: true,
            connect_timeout: Duration::from_secs(5),
        },
        frame_sink,
        wake,
    );
    s.worker = Some(worker);
}

fn poll(s: &mut AppState, _secs: f64, _tx: &mut Tx) -> bool {
    let Some(worker) = &s.worker else {
        return false;
    };
    let Some(snap) = worker.try_recv_latest() else {
        return false;
    };
    s.mode = match snap.phase {
        SessionPhase::Idle | SessionPhase::Stopping => ActiveMode::Idle,
        SessionPhase::Connecting => ActiveMode::Connecting,
        SessionPhase::Preview => ActiveMode::Preview,
        SessionPhase::Recording => ActiveMode::Recording,
    };
    s.connected = snap.connected;
    s.vcam_status = snap.vcam_status;
    s.vmic_status = snap.vmic_status;
    s.level_bars = snap.level_bars;
    s.notice = snap.notice;
    s.prefs.rotation = snap.active_rotation;
    true
}

fn font_style(size: f32, weight: f32) -> TextStyle {
    TextStyle::new(size, weight)
}

fn seg_btn(
    key: &'static str,
    label: &'static str,
    active: bool,
    p: Palette,
    on_press: impl Fn(&mut AppState) + 'static,
) -> El {
    el().key(key)
        .role("button")
        .label(label)
        .focusable(true)
        .size(68.0, 30.0)
        .center()
        .fill(if active { p.tally } else { p.ctrl })
        .border(1.0, if active { p.tally } else { p.border })
        .on_press(on_press)
        .child(
            text(label)
                .font(font_style(12.0, if active { W_SEMIBOLD } else { W_MEDIUM }))
                .color(if active {
                    Color::srgb(0xffffff)
                } else {
                    p.fg
                }),
        )
}

fn label_col(name: &'static str, p: Palette) -> El {
    el().size(74.0, 30.0)
        .center_y()
        .child(text(name).font(font_style(12.5, W_MEDIUM)).color(p.muted))
}

fn view(s: &AppState, _: &mut Cx<AppState>) -> El {
    let p = palette(s.light_mode);
    let mode_text = match s.mode {
        ActiveMode::Idle => "Idle · ready to stream",
        ActiveMode::Connecting => "Connecting over mTLS TCP...",
        ActiveMode::Preview => "Preview live",
        ActiveMode::Recording => "Recording MP4",
    };
    let conn_label = match (s.prefs.transport, s.connected) {
        (TransportKind::Companion, true) => "Companion · Connected",
        (TransportKind::Companion, false) => "Companion · Waiting",
        (TransportKind::Usb, true) => "USB · Connected",
        (TransportKind::Usb, false) => "USB · Disconnected",
    };

    let header = row()
        .key("header")
        .w_full()
        .h(42.0)
        .center_y()
        .gap(12.0)
        .child(
            text("PHONECAM")
                .font(font_style(22.0, W_SEMIBOLD))
                .color(p.fg),
        )
        .child(
            text(match s.prefs.quality {
                Quality::P720 => "720p · 30 fps · mTLS TCP",
                Quality::P1080 => "1080p · 30 fps · mTLS TCP",
            })
            .font(font_style(12.0, W_REGULAR))
            .color(p.muted),
        )
        .child(el().grow(1.0))
        .child(
            el().key("theme-toggle")
                .role("button")
                .label(if s.light_mode { "Dark" } else { "Light" })
                .focusable(true)
                .size(64.0, 30.0)
                .center()
                .fill(p.ctrl)
                .border(1.0, p.border)
                .on_press(|s: &mut AppState| s.light_mode = !s.light_mode)
                .child(
                    text(if s.light_mode { "Dark" } else { "Light" })
                        .font(font_style(12.0, W_MEDIUM))
                        .color(p.fg),
                ),
        )
        .child(
            row()
                .key("conn-chip")
                .h(30.0)
                .px(10.0)
                .center_y()
                .gap(7.0)
                .fill(p.card)
                .border(1.0, p.border_strong)
                .child(
                    el().size(8.0, 8.0)
                        .fill(if s.connected { p.ok } else { p.warn }),
                )
                .child(
                    text(conn_label)
                        .font(font_style(12.0, W_SEMIBOLD))
                        .color(p.fg),
                ),
        );

    let stage_card = col()
        .key("stage-col")
        .grow(1.0)
        .gap(12.0)
        .child(
            col()
                .key("stage")
                .w_full()
                .h(360.0)
                .center()
                .fill(p.stage)
                .border(1.0, p.border_strong)
                .child(
                    el().key("preview-surface")
                        .size(560.0, 315.0)
                        .native_surface(&s.surface, SurfaceFit::Fit),
                )
                .child(
                    text(mode_text)
                        .font(font_style(12.0, W_MEDIUM))
                        .color(if s.mode == ActiveMode::Recording {
                            p.tally
                        } else {
                            p.stage_muted
                        }),
                ),
        )
        .child(
            row()
                .key("notice-row")
                .w_full()
                .center_y()
                .gap(8.0)
                .child(
                    text(s.notice.as_str())
                        .font(font_style(12.0, W_MEDIUM))
                        .color(p.muted),
                ),
        )
        .child(
            row()
                .key("action-bar")
                .w_full()
                .h(44.0)
                .gap(10.0)
                .child(
                    el().key("btn-preview")
                        .role("button")
                        .label("Preview")
                        .focusable(true)
                        .size(160.0, 44.0)
                        .center()
                        .fill(p.ctrl)
                        .border(1.0, p.border_strong)
                        .on_press(AppState::toggle_preview)
                        .child(
                            text(if s.mode == ActiveMode::Preview {
                                "Close preview"
                            } else if s.mode == ActiveMode::Connecting {
                                "Cancel"
                            } else {
                                "Preview"
                            })
                            .font(font_style(13.5, W_SEMIBOLD))
                            .color(p.fg),
                        ),
                )
                .child(
                    el().key("btn-record")
                        .role("button")
                        .label("Record")
                        .focusable(true)
                        .grow(1.0)
                        .h(44.0)
                        .center()
                        .fill(if s.mode == ActiveMode::Recording {
                            p.tally
                        } else {
                            p.accent
                        })
                        .on_press(AppState::toggle_record)
                        .child(
                            text(if s.mode == ActiveMode::Recording {
                                "Stop & save"
                            } else {
                                "Record"
                            })
                            .font(font_style(14.5, W_SEMIBOLD))
                            .color(if s.mode == ActiveMode::Recording {
                                Color::srgb(0xffffff)
                            } else {
                                p.accent_fg
                            }),
                        ),
                ),
        );

    let mut meter = row().key("meter-row").center_y().gap(3.0).child(
        el().size(56.0, 14.0).child(
            text(if s.prefs.use_phone_mic {
                "PHONE"
            } else {
                "LAPTOP"
            })
            .font(font_style(11.0, W_SEMIBOLD))
            .color(p.fg),
        ),
    );
    for i in 0..18usize {
        let lit = i < s.level_bars;
        let fill = if !lit {
            p.ctrl
        } else if i >= 16 {
            p.tally
        } else if i >= 13 {
            p.warn
        } else {
            p.ok
        };
        meter = meter.child(el().size(7.0, 12.0).fill(fill).border(1.0, p.border));
    }

    let controls = col()
        .key("controls-panel")
        .size(416.0, 444.0)
        .px(16.0)
        .py(14.0)
        .gap(10.0)
        .fill(p.card)
        .border(1.0, p.border)
        .child(
            row()
                .key("vcam-row")
                .center_y()
                .gap(6.0)
                .child(label_col("Webcam", p))
                .child(seg_btn(
                    "vcam-off",
                    "Off",
                    !s.prefs.virtual_cam_enabled,
                    p,
                    |s| s.set_virtual_cam(false),
                ))
                .child(seg_btn(
                    "vcam-on",
                    "All apps",
                    s.prefs.virtual_cam_enabled,
                    p,
                    |s| s.set_virtual_cam(true),
                )),
        )
        .child(
            text(format!("Camera: {}", s.vcam_status).as_str())
                .font(font_style(11.0, W_REGULAR))
                .color(if s.prefs.virtual_cam_enabled {
                    p.ok
                } else {
                    p.muted
                }),
        )
        .child(
            text(format!("Mic: {}", s.vmic_status).as_str())
                .font(font_style(11.0, W_REGULAR))
                .color(if s.prefs.virtual_mic_enabled {
                    p.ok
                } else {
                    p.muted
                }),
        )
        .child(el().w_full().h(1.0).fill(p.divider))
        .child(
            row()
                .key("lens-row")
                .center_y()
                .gap(6.0)
                .child(label_col("Camera", p))
                .child(seg_btn(
                    "lens-back",
                    "Rear",
                    s.prefs.lens == Lens::Back,
                    p,
                    |s| s.set_lens(Lens::Back),
                ))
                .child(seg_btn(
                    "lens-front",
                    "Front",
                    s.prefs.lens == Lens::Front,
                    p,
                    |s| s.set_lens(Lens::Front),
                )),
        )
        .child(
            row()
                .key("rot-row")
                .center_y()
                .gap(6.0)
                .child(label_col("Rotate", p))
                .child(seg_btn(
                    "rot-0",
                    "0°",
                    s.prefs.rotation == 0,
                    p,
                    |s| s.set_rotation(0),
                ))
                .child(seg_btn(
                    "rot-90",
                    "90°",
                    s.prefs.rotation == 90,
                    p,
                    |s| s.set_rotation(90),
                ))
                .child(seg_btn(
                    "rot-180",
                    "180°",
                    s.prefs.rotation == 180,
                    p,
                    |s| s.set_rotation(180),
                ))
                .child(seg_btn(
                    "rot-270",
                    "270°",
                    s.prefs.rotation == 270,
                    p,
                    |s| s.set_rotation(270),
                )),
        )
        .child(
            row()
                .key("quality-row")
                .center_y()
                .gap(6.0)
                .child(label_col("Quality", p))
                .child(seg_btn(
                    "q-720",
                    "720p",
                    s.prefs.quality == Quality::P720,
                    p,
                    |s| {
                        s.prefs.quality = Quality::P720;
                        s.save_and_sync_prefs();
                    },
                ))
                .child(seg_btn(
                    "q-1080",
                    "1080p",
                    s.prefs.quality == Quality::P1080,
                    p,
                    |s| {
                        s.prefs.quality = Quality::P1080;
                        s.save_and_sync_prefs();
                    },
                )),
        )
        .child(
            row()
                .key("bitrate-row")
                .center_y()
                .gap(6.0)
                .child(label_col("Max Mbps", p))
                .child(seg_btn(
                    "br-8",
                    "8",
                    s.prefs.bitrate_mbps == 8,
                    p,
                    |s| {
                        s.prefs.bitrate_mbps = 8;
                        s.save_and_sync_prefs();
                    },
                ))
                .child(seg_btn(
                    "br-16",
                    "16",
                    s.prefs.bitrate_mbps == 16,
                    p,
                    |s| {
                        s.prefs.bitrate_mbps = 16;
                        s.save_and_sync_prefs();
                    },
                ))
                .child(seg_btn(
                    "br-24",
                    "24",
                    s.prefs.bitrate_mbps == 24,
                    p,
                    |s| {
                        s.prefs.bitrate_mbps = 24;
                        s.save_and_sync_prefs();
                    },
                )),
        )
        .child(el().w_full().h(1.0).fill(p.divider))
        .child(
            row()
                .key("mic-row")
                .center_y()
                .gap(6.0)
                .child(label_col("Mic", p))
                .child(seg_btn(
                    "mic-phone",
                    "Phone",
                    s.prefs.use_phone_mic,
                    p,
                    |s| {
                        s.prefs.use_phone_mic = true;
                        s.set_virtual_mic(true);
                    },
                ))
                .child(seg_btn(
                    "mic-laptop",
                    "Laptop",
                    !s.prefs.use_phone_mic,
                    p,
                    |s| {
                        s.prefs.use_phone_mic = false;
                        s.set_virtual_mic(false);
                    },
                )),
        )
        .child(meter)
        .child(
            row()
                .key("monitor-row")
                .center_y()
                .gap(6.0)
                .child(label_col("Monitor", p))
                .child(seg_btn(
                    "mon-off",
                    "Off",
                    s.prefs.monitor == MonitorMode::Off,
                    p,
                    |s| {
                        s.prefs.monitor = MonitorMode::Off;
                        s.save_and_sync_prefs();
                    },
                ))
                .child(seg_btn(
                    "mon-meter",
                    "Meter",
                    s.prefs.monitor == MonitorMode::Meter,
                    p,
                    |s| {
                        s.prefs.monitor = MonitorMode::Meter;
                        s.save_and_sync_prefs();
                    },
                ))
                .child(seg_btn(
                    "mon-listen",
                    "Listen",
                    s.prefs.monitor == MonitorMode::Listen,
                    p,
                    |s| {
                        s.prefs.monitor = MonitorMode::Listen;
                        s.save_and_sync_prefs();
                    },
                )),
        );

    col()
        .key("root")
        .w_full()
        .h_full()
        .px(20.0)
        .py(18.0)
        .gap(14.0)
        .fill(p.bg)
        .child(header)
        .child(el().w_full().h(1.0).fill(p.divider))
        .child(
            row()
                .key("body")
                .w_full()
                .gap(18.0)
                .child(stage_card)
                .child(controls),
        )
        .child(el().w_full().h(1.0).fill(p.divider))
        .child(
            text("PhoneCam v2 · Rust + Rune GPU UI · Linux & Windows 11")
                .font(font_style(11.5, W_REGULAR))
                .color(p.muted),
        )
}

fn main() -> std::process::ExitCode {
    if !cfg!(debug_assertions) && is_headless_cli() {
        eprintln!("Headless capture requires a developer build of phonecam-ui.");
        return std::process::ExitCode::FAILURE;
    }
    rune::App::new(AppSpec::<AppState> {
        setup: Some(setup),
        poll: Some(poll),
        scenes: &[
            ("dark", |s| {
                s.light_mode = false;
                s.connected = true;
            }),
            ("recording", |s| {
                s.connected = true;
                s.mode = ActiveMode::Recording;
                s.level_bars = 12;
                s.notice = "Recording 1080p30 HEVC · PhoneCam Mic live".to_string();
            }),
        ],
        ..AppSpec::new("PhoneCam v2", (1040.0, 600.0), AppState::default, view)
    })
    .on_close_request(|state, _| {
        if let Some(mut worker) = state.worker.take() {
            worker.shutdown();
        }
        rune::CloseResponse::Close
    })
    .run();
    std::process::ExitCode::SUCCESS
}

#[cfg(test)]
mod tests {
    use super::*;
    use rune::{Env, Runtime};

    #[test]
    fn headless_interactions_toggle_theme_vcam_lens_and_record() {
        let env = Env {
            system_dark: false,
            scale: 1.0,
        };
        let mut rt = Runtime::new(AppState::default(), view, (1040.0, 600.0), env);
        rt.frame(0.0);
        assert!(rt.state.light_mode);
        assert!(rt.state.prefs.virtual_cam_enabled);
        assert!(rt.state.prefs.virtual_mic_enabled);

        let click = |rt: &mut Runtime<AppState>, key: &str| {
            let (x, y) = rt.find(key).unwrap_or((0.0, 0.0));
            assert!(x > 0.0 || y > 0.0, "missing key {key}");
            rt.pointer_down(x, y);
            rt.pointer_up(x, y);
            rt.frame(1.0 / 60.0);
        };

        click(&mut rt, "theme-toggle");
        assert!(!rt.state.light_mode);
        click(&mut rt, "vcam-off");
        assert!(!rt.state.prefs.virtual_cam_enabled);
        click(&mut rt, "vcam-on");
        assert!(rt.state.prefs.virtual_cam_enabled);
        click(&mut rt, "lens-front");
        assert_eq!(rt.state.prefs.lens, Lens::Front);
        click(&mut rt, "rot-90");
        assert_eq!(rt.state.prefs.rotation, 90);
        click(&mut rt, "btn-record");
        assert_eq!(rt.state.mode, ActiveMode::Recording);
        click(&mut rt, "btn-record");
        assert_eq!(rt.state.mode, ActiveMode::Idle);
    }
}
