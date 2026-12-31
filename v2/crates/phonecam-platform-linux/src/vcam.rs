use crate::{LinuxPlatform, V4L2_PIX_FMT_YUYV, VIDIOC_S_FMT};
use phonecam_core::platform::PlatformError;
use phonecam_core::{VideoCanvasConfig, VirtualCameraBackend, VirtualCameraState};
use phonecam_media::make_standby_yuyv;
use std::fs::{File, OpenOptions};
use std::io::Write;
use std::path::Path;
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

const VCAM_NODE_NAME: &str = "phonecam_video";
const VCAM_DESCRIPTION: &str = "PhoneCam";

#[derive(Debug)]
struct SharedVideoSlot {
    standby: Vec<u8>,
    live: Option<(Vec<u8>, Instant)>,
    frame_bytes: usize,
    streaming: bool,
}

#[derive(Debug)]
struct PwSlot {
    state: Mutex<(u64, Option<Vec<u8>>, bool)>,
    cond: Condvar,
}

impl PwSlot {
    fn new() -> Self {
        Self {
            state: Mutex::new((0, None, false)),
            cond: Condvar::new(),
        }
    }

    fn publish(&self, frame: Vec<u8>) {
        if let Ok(mut guard) = self.state.lock()
            && !guard.2
        {
            guard.0 += 1;
            guard.1 = Some(frame);
            self.cond.notify_all();
        }
    }

    fn wait_next(&self, last_seq: u64, timeout: Duration) -> Option<(u64, Vec<u8>)> {
        let guard = self.state.lock().ok()?;
        let (guard, _) = self
            .cond
            .wait_timeout_while(guard, timeout, |g| g.0 == last_seq && !g.2)
            .ok()?;
        if guard.2 || guard.0 == last_seq {
            return None;
        }
        guard.1.clone().map(|f| (guard.0, f))
    }

    fn close(&self) {
        if let Ok(mut guard) = self.state.lock() {
            guard.2 = true;
            self.cond.notify_all();
        }
    }
}

#[derive(Debug, Default)]
pub struct LinuxVirtualCam {
    cfg: VideoCanvasConfig,
    endpoint: String,
    slot: Option<Arc<Mutex<SharedVideoSlot>>>,
    pw_slot: Option<Arc<PwSlot>>,
    stop_flag: Option<Arc<AtomicBool>>,
    pacer: Option<JoinHandle<()>>,
    pw_writer: Option<JoinHandle<()>>,
    pw_child: Option<Arc<Mutex<Option<Child>>>>,
}

impl LinuxVirtualCam {
    pub fn clear_to_standby(&self) {
        if let Some(slot) = &self.slot
            && let Ok(mut g) = slot.lock()
        {
            g.live = None;
            g.streaming = false;
        }
    }

    #[cfg(target_os = "linux")]
    fn open_v4l2(dev: &Path, cfg: VideoCanvasConfig) -> Result<File, PlatformError> {
        use std::os::unix::io::AsRawFd;
        let mut file = OpenOptions::new()
            .write(true)
            .open(dev)
            .map_err(|e| PlatformError::Device(format!("open {}: {e}", dev.display())))?;
        let mut fmt = LinuxPlatform::build_v4l2_yuyv_format(cfg.width, cfg.height);
        // SAFETY: `fmt` is a valid 208-byte `struct v4l2_format` buffer owned exclusively here,
        // and `file.as_raw_fd()` is an open writable `/dev/videoN` file descriptor.
        #[allow(unsafe_code)]
        let rc = unsafe { libc::ioctl(file.as_raw_fd(), VIDIOC_S_FMT as libc::c_ulong, fmt.as_mut_ptr()) };
        if rc != 0 {
            return Err(PlatformError::Device(format!(
                "VIDIOC_S_FMT failed on {}: {}",
                dev.display(),
                std::io::Error::last_os_error()
            )));
        }
        let got_w = u32::from_le_bytes([fmt[8], fmt[9], fmt[10], fmt[11]]);
        let got_h = u32::from_le_bytes([fmt[12], fmt[13], fmt[14], fmt[15]]);
        let got_pix = u32::from_le_bytes([fmt[16], fmt[17], fmt[18], fmt[19]]);
        if got_w != cfg.width || got_h != cfg.height || got_pix != V4L2_PIX_FMT_YUYV {
            return Err(PlatformError::Device(format!(
                "{} rejected {}x{} YUYV (got {}x{})",
                dev.display(),
                cfg.width,
                cfg.height,
                got_w,
                got_h
            )));
        }
        let standby = make_standby_yuyv(cfg.width as usize, cfg.height as usize);
        file.write_all(&standby)
            .map_err(|e| PlatformError::Device(format!("initial write {}: {e}", dev.display())))?;
        Ok(file)
    }

    fn has_gst_pipewiresink() -> bool {
        if !LinuxPlatform::has_binary("gst-launch-1.0")
            || !LinuxPlatform::has_binary("gst-inspect-1.0")
        {
            return false;
        }
        Command::new("gst-inspect-1.0")
            .arg("pipewiresink")
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status()
            .map(|s| s.success())
            .unwrap_or(false)
    }

    fn spawn_pipewire(cfg: VideoCanvasConfig) -> Option<Child> {
        let frame_bytes = (cfg.width as usize) * (cfg.height as usize) * 2;
        let props = format!(
            "properties,media.class=Video/Source,media.role=Camera,node.name={VCAM_NODE_NAME},node.description={VCAM_DESCRIPTION}"
        );
        let mut command = Command::new("gst-launch-1.0");
        #[cfg(target_os = "linux")]
        crate::stop_child_with_parent(&mut command);
        command
            .args([
                "-q",
                "fdsrc",
                "fd=0",
                &format!("blocksize={frame_bytes}"),
                "!",
                "rawvideoparse",
                "format=yuy2",
                &format!("width={}", cfg.width),
                &format!("height={}", cfg.height),
                &format!("framerate={}/1", cfg.fps.max(1)),
                "!",
                "pipewiresink",
                "mode=provide",
                &format!("stream-properties={props}"),
                &format!("client-name={VCAM_DESCRIPTION}"),
            ])
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .ok()
    }
}

impl VirtualCameraBackend for LinuxVirtualCam {
    fn start(&mut self, cfg: VideoCanvasConfig) -> Result<VirtualCameraState, PlatformError> {
        if self.stop_flag.is_some() {
            return Ok(self.state());
        }
        #[cfg(not(target_os = "linux"))]
        {
            let _ = cfg;
            return Err(PlatformError::Unsupported("LinuxVirtualCam requires Linux"));
        }
        #[cfg(target_os = "linux")]
        {
            let frame_bytes = (cfg.width as usize)
                .saturating_mul(cfg.height as usize)
                .saturating_mul(2);
            let standby = make_standby_yuyv(cfg.width as usize, cfg.height as usize);
            let mut v4l2_file = None;
            let mut endpoint = String::new();

            if let Some(dev) = LinuxPlatform::find_v4l2_device_in(
                Path::new("/sys/devices/virtual/video4linux"),
                Path::new("/dev"),
            ) && let Ok(f) = Self::open_v4l2(&dev, cfg)
            {
                endpoint = dev.display().to_string();
                v4l2_file = Some(f);
            }

            let pw_child_raw = if Self::has_gst_pipewiresink() {
                Self::spawn_pipewire(cfg)
            } else {
                None
            };
            if v4l2_file.is_none() && pw_child_raw.is_none() {
                return Err(PlatformError::Device(
                    "no v4l2loopback device or GStreamer pipewiresink available".into(),
                ));
            }
            if endpoint.is_empty() {
                endpoint = "pipewire".into();
            }

            let slot = Arc::new(Mutex::new(SharedVideoSlot {
                standby,
                live: None,
                frame_bytes,
                streaming: false,
            }));
            let stop_flag = Arc::new(AtomicBool::new(false));
            let pw_slot = Arc::new(PwSlot::new());
            let pw_child_holder = Arc::new(Mutex::new(pw_child_raw));

            if let Ok(mut guard) = pw_child_holder.lock()
                && let Some(child) = guard.as_mut()
                && let Some(mut stdin) = child.stdin.take()
            {
                let pw_slot_t = Arc::clone(&pw_slot);
                let stop_t = Arc::clone(&stop_flag);
                self.pw_writer = Some(thread::spawn(move || {
                    let mut seq = 0u64;
                    while !stop_t.load(Ordering::Relaxed) {
                        if let Some((next_seq, frame)) =
                            pw_slot_t.wait_next(seq, Duration::from_millis(250))
                        {
                            seq = next_seq;
                            if stdin.write_all(&frame).is_err() {
                                break;
                            }
                        }
                    }
                }));
            }

            let interval = Duration::from_secs_f64(1.0 / (cfg.fps.max(1) as f64));
            let slot_t = Arc::clone(&slot);
            let pw_slot_t = Arc::clone(&pw_slot);
            let stop_t = Arc::clone(&stop_flag);
            let pacer = thread::spawn(move || {
                let mut next = Instant::now();
                let mut v4l2_file = v4l2_file;
                while !stop_t.load(Ordering::Relaxed) {
                    let frame = slot_t.lock().ok().map(|g| {
                        if let Some((f, ts)) = &g.live
                            && ts.elapsed() < Duration::from_secs(2)
                        {
                            f.clone()
                        } else {
                            g.standby.clone()
                        }
                    });
                    if let Some(frame) = frame {
                        if let Some(file) = v4l2_file.as_mut()
                            && file.write_all(&frame).is_err()
                        {
                            v4l2_file = None;
                        }
                        pw_slot_t.publish(frame);
                    }
                    next += interval;
                    let now = Instant::now();
                    if next > now {
                        thread::sleep(next - now);
                    } else if now.duration_since(next) > Duration::from_millis(200) {
                        next = now;
                    }
                }
            });

            self.cfg = cfg;
            self.endpoint = endpoint.clone();
            self.slot = Some(slot);
            self.pw_slot = Some(pw_slot);
            self.stop_flag = Some(stop_flag);
            self.pacer = Some(pacer);
            self.pw_child = Some(pw_child_holder);
            Ok(VirtualCameraState::Standby { endpoint })
        }
    }

    fn push_yuyv_frame(&mut self, yuyv: &[u8]) -> Result<(), PlatformError> {
        let Some(slot) = &self.slot else {
            return Err(PlatformError::Device("virtual camera not started".into()));
        };
        if let Ok(mut g) = slot.lock() {
            if yuyv.len() != g.frame_bytes {
                return Err(PlatformError::Device(format!(
                    "expected {} YUYV bytes, got {}",
                    g.frame_bytes,
                    yuyv.len()
                )));
            }
            g.live = Some((yuyv.to_vec(), Instant::now()));
            g.streaming = true;
        }
        Ok(())
    }

    fn stop(&mut self) {
        if let Some(flag) = self.stop_flag.take() {
            flag.store(true, Ordering::Relaxed);
        }
        if let Some(pw_slot) = self.pw_slot.take() {
            pw_slot.close();
        }
        if let Some(pacer) = self.pacer.take() {
            let _ = pacer.join();
        }
        if let Some(pw_child) = self.pw_child.take()
            && let Ok(mut guard) = pw_child.lock()
            && let Some(mut child) = guard.take()
        {
            let _ = child.kill();
            let _ = child.wait();
        }
        if let Some(pw_writer) = self.pw_writer.take() {
            let _ = pw_writer.join();
        }
        self.slot.take();
        self.endpoint.clear();
    }

    fn state(&self) -> VirtualCameraState {
        if self.endpoint.is_empty() {
            return VirtualCameraState::Stopped;
        }
        let streaming = self
            .slot
            .as_ref()
            .and_then(|s| s.lock().ok())
            .map(|g| g.streaming)
            .unwrap_or(false);
        if streaming {
            VirtualCameraState::Streaming {
                endpoint: self.endpoint.clone(),
            }
        } else {
            VirtualCameraState::Standby {
                endpoint: self.endpoint.clone(),
            }
        }
    }
}

impl Drop for LinuxVirtualCam {
    fn drop(&mut self) {
        self.stop();
    }
}
