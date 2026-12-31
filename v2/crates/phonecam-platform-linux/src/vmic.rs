use crate::LinuxPlatform;
use phonecam_core::platform::PlatformError;
use phonecam_core::{VirtualMicBackend, VirtualMicState};
use std::collections::VecDeque;
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

pub const VMIC_NODE_NAME: &str = "phonecam_mic";
pub const VMIC_DESCRIPTION: &str = "PhoneCam Mic";
pub const AUDIO_CHUNK_BYTES: usize = 1920; // 20 ms @ 48 kHz mono s16le
pub const AUDIO_MAX_BUFFER_BYTES: usize = AUDIO_CHUNK_BYTES * 10; // 200 ms cap

#[derive(Debug)]
struct AudioRing {
    buf: VecDeque<u8>,
    last_push: Option<Instant>,
    streaming: bool,
}

impl AudioRing {
    fn new() -> Self {
        Self {
            buf: VecDeque::with_capacity(AUDIO_MAX_BUFFER_BYTES),
            last_push: None,
            streaming: false,
        }
    }

    fn push(&mut self, pcm: &[u8]) {
        let usable = pcm.len() - (pcm.len() % 2);
        if usable == 0 {
            return;
        }
        self.buf.extend(&pcm[..usable]);
        if self.buf.len() > AUDIO_MAX_BUFFER_BYTES {
            let mut drop_n = self.buf.len() - AUDIO_MAX_BUFFER_BYTES;
            drop_n += drop_n % 2;
            self.buf.drain(..drop_n.min(self.buf.len()));
        }
        self.last_push = Some(Instant::now());
        self.streaming = true;
    }

    fn pop_chunk(&mut self, out: &mut [u8; AUDIO_CHUNK_BYTES]) {
        if self.buf.len() >= AUDIO_CHUNK_BYTES {
            for byte in out.iter_mut() {
                *byte = self.buf.pop_front().unwrap_or(0);
            }
            return;
        }
        if !self.buf.is_empty()
            && self
                .last_push
                .map(|t| t.elapsed() > Duration::from_millis(80))
                .unwrap_or(false)
        {
            out.fill(0);
            let n = self.buf.len().min(AUDIO_CHUNK_BYTES);
            for byte in out.iter_mut().take(n) {
                *byte = self.buf.pop_front().unwrap_or(0);
            }
            self.buf.clear();
            self.streaming = false;
            return;
        }
        out.fill(0);
    }

    fn clear(&mut self) {
        self.buf.clear();
        self.last_push = None;
        self.streaming = false;
    }
}

#[derive(Debug, Default)]
pub struct LinuxVirtualMic {
    ring: Option<Arc<Mutex<AudioRing>>>,
    stop_flag: Option<Arc<AtomicBool>>,
    pacer: Option<JoinHandle<()>>,
    child: Option<Arc<Mutex<Option<Child>>>>,
    active: bool,
}

impl LinuxVirtualMic {
    pub fn clear_buffer(&self) {
        if let Some(ring) = &self.ring
            && let Ok(mut g) = ring.lock()
        {
            g.clear();
        }
    }
}

impl VirtualMicBackend for LinuxVirtualMic {
    fn start(&mut self) -> Result<VirtualMicState, PlatformError> {
        if self.active {
            return Ok(self.state());
        }
        #[cfg(not(target_os = "linux"))]
        {
            return Err(PlatformError::Unsupported("LinuxVirtualMic requires Linux"));
        }
        #[cfg(target_os = "linux")]
        {
            use std::os::unix::io::AsRawFd;
            if !LinuxPlatform::has_binary("pw-cat") {
                return Err(PlatformError::Device(
                    "pw-cat not found (install pipewire-bin / pipewire-utils)".into(),
                ));
            }
            let props = format!(
                "media.class=Audio/Source node.name={VMIC_NODE_NAME} \
                 node.description=\"{VMIC_DESCRIPTION}\" \
                 device.description=\"{VMIC_DESCRIPTION}\" \
                 node.nick=\"{VMIC_DESCRIPTION}\" \
                 media.role=Communication node.virtual=true priority.session=500"
            );
            let mut command = Command::new("pw-cat");
            crate::stop_child_with_parent(&mut command);
            let mut proc = command
                .args([
                    "--playback",
                    "--raw",
                    "--rate=48000",
                    "--channels=1",
                    "--format=s16",
                    "--latency=20ms",
                    &format!("--properties={props}"),
                    "-",
                ])
                .stdin(Stdio::piped())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .spawn()
                .map_err(|e| PlatformError::Device(format!("spawn pw-cat failed: {e}")))?;

            let stdin = proc
                .stdin
                .take()
                .ok_or_else(|| PlatformError::Device("missing pw-cat stdin".into()))?;
            let fd = stdin.as_raw_fd();
            // SAFETY: `fd` is a valid pipe fd owned by `stdin` inside this scope.
            #[allow(unsafe_code)]
            unsafe {
                let _ = libc::fcntl(fd, libc::F_SETPIPE_SZ, 4096);
                let flags = libc::fcntl(fd, libc::F_GETFL);
                if flags >= 0 {
                    let _ = libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK);
                }
            }

            let ring = Arc::new(Mutex::new(AudioRing::new()));
            let stop_flag = Arc::new(AtomicBool::new(false));
            let child_holder = Arc::new(Mutex::new(Some(proc)));

            let ring_t = Arc::clone(&ring);
            let stop_t = Arc::clone(&stop_flag);
            let pacer = thread::spawn(move || {
                let _keep_stdin = stdin;
                let fd = _keep_stdin.as_raw_fd();
                let mut chunk = [0u8; AUDIO_CHUNK_BYTES];
                let mut next = Instant::now();
                let interval = Duration::from_millis(20);
                while !stop_t.load(Ordering::Relaxed) {
                    if let Ok(mut g) = ring_t.lock() {
                        g.pop_chunk(&mut chunk);
                    } else {
                        chunk.fill(0);
                    }
                    // SAFETY: `fd` is alive for the duration of `_keep_stdin` and `chunk` is a valid initialized buffer.
                    #[allow(unsafe_code)]
                    let rc = unsafe { libc::write(fd, chunk.as_ptr().cast(), chunk.len()) };
                    if rc < 0 {
                        let err = std::io::Error::last_os_error();
                        if err.raw_os_error() != Some(libc::EAGAIN)
                            && err.raw_os_error() != Some(libc::EWOULDBLOCK)
                            && err.raw_os_error() != Some(libc::EPIPE)
                        {
                            break;
                        }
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

            self.ring = Some(ring);
            self.stop_flag = Some(stop_flag);
            self.pacer = Some(pacer);
            self.child = Some(child_holder);
            self.active = true;
            Ok(VirtualMicState::Ready {
                endpoint: VMIC_NODE_NAME.to_string(),
            })
        }
    }

    fn push_pcm_s16le_mono(&mut self, pcm: &[u8]) -> Result<(), PlatformError> {
        let Some(ring) = &self.ring else {
            return Err(PlatformError::Device("virtual mic not started".into()));
        };
        if let Ok(mut g) = ring.lock() {
            g.push(pcm);
        }
        Ok(())
    }

    fn stop(&mut self) {
        self.active = false;
        if let Some(flag) = self.stop_flag.take() {
            flag.store(true, Ordering::Relaxed);
        }
        if let Some(pacer) = self.pacer.take() {
            let _ = pacer.join();
        }
        if let Some(holder) = self.child.take()
            && let Ok(mut g) = holder.lock()
            && let Some(mut child) = g.take()
        {
            let _ = child.kill();
            let _ = child.wait();
        }
        self.ring.take();
    }

    fn state(&self) -> VirtualMicState {
        if !self.active {
            return VirtualMicState::Stopped;
        }
        let streaming = self
            .ring
            .as_ref()
            .and_then(|r| r.lock().ok())
            .map(|g| g.streaming)
            .unwrap_or(false);
        if streaming {
            VirtualMicState::Streaming {
                endpoint: VMIC_NODE_NAME.to_string(),
            }
        } else {
            VirtualMicState::Ready {
                endpoint: VMIC_NODE_NAME.to_string(),
            }
        }
    }
}

impl Drop for LinuxVirtualMic {
    fn drop(&mut self) {
        self.stop();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn audio_ring_caps_latency_and_aligns_samples() {
        let mut ring = AudioRing::new();
        let big = vec![0x42u8; AUDIO_MAX_BUFFER_BYTES * 2 + 1];
        ring.push(&big);
        assert!(ring.buf.len() <= AUDIO_MAX_BUFFER_BYTES);
        assert!(ring.buf.len().is_multiple_of(2));
        let mut out = [0u8; AUDIO_CHUNK_BYTES];
        ring.pop_chunk(&mut out);
        assert_eq!(out[0], 0x42);
        ring.clear();
        ring.pop_chunk(&mut out);
        assert!(out.iter().all(|b| *b == 0));
    }
}
