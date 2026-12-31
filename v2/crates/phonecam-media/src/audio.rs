use std::io::{self, Read, Write};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::mpsc::{self, SyncSender, TrySendError};
use std::thread::{self, JoinHandle};
use thiserror::Error;

#[derive(Debug, Error)]
pub enum MediaError {
    #[error("ffmpeg/ffprobe failed: {0}")]
    Ffmpeg(String),
    #[error("recording validation failed: {0}")]
    Validation(String),
    #[error("I/O error: {0}")]
    Io(#[from] io::Error),
}

/// Compute clamped peak dBFS (`-60..=0`) from mono s16le PCM bytes.
pub fn peak_dbfs_s16le(pcm: &[u8]) -> i32 {
    let mut peak: i32 = 0;
    for chunk in pcm.as_chunks::<2>().0 {
        let sample = i16::from_le_bytes([chunk[0], chunk[1]]) as i32;
        let abs = if sample == i16::MIN as i32 {
            32767
        } else {
            sample.abs()
        };
        if abs > peak {
            peak = abs;
        }
    }
    if peak <= 0 {
        return -60;
    }
    let db = 20.0 * ((peak as f64) / 32768.0).log10();
    db.round().clamp(-60.0, 0.0) as i32
}

/// Low-latency AAC-ADTS (48 kHz mono) -> s16le PCM decoder.
/// Runs stdin feeding and stdout reading on bounded threads so slow consumers never block networking.
#[derive(Debug)]
pub struct AudioDecoder {
    in_tx: Option<SyncSender<Vec<u8>>>,
    writer: Option<JoinHandle<()>>,
    reader: Option<JoinHandle<()>>,
    child: Option<Child>,
}

impl AudioDecoder {
    pub fn spawn<F>(mut on_pcm: F) -> Result<Self, MediaError>
    where
        F: FnMut(&[u8], i32) + Send + 'static,
    {
        // Verified on ffmpeg n9.1: omit -fflags nobuffer (causes 0-byte AAC pipe output).
        let mut child = Command::new("ffmpeg")
            .args([
                "-nostdin",
                "-loglevel",
                "error",
                "-flags",
                "low_delay",
                "-probesize",
                "4096",
                "-analyzeduration",
                "0",
                "-f",
                "aac",
                "-i",
                "pipe:0",
                "-flush_packets",
                "1",
                "-f",
                "s16le",
                "-ac",
                "1",
                "-ar",
                "48000",
                "pipe:1",
            ])
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()?;

        let stdin = child
            .stdin
            .take()
            .ok_or_else(|| MediaError::Ffmpeg("missing audio decoder stdin".into()))?;
        let stdout = child
            .stdout
            .take()
            .ok_or_else(|| MediaError::Ffmpeg("missing audio decoder stdout".into()))?;

        let (in_tx, in_rx) = mpsc::sync_channel::<Vec<u8>>(32);
        let writer = thread::spawn(move || {
            let mut stdin: ChildStdin = stdin;
            while let Ok(chunk) = in_rx.recv() {
                if stdin.write_all(&chunk).is_err() {
                    break;
                }
            }
            drop(stdin);
        });

        let reader = thread::spawn(move || {
            let mut stdout = stdout;
            let mut buf = vec![0u8; 3840]; // 40 ms @ 48 kHz mono s16le
            loop {
                match stdout.read(&mut buf) {
                    Ok(0) | Err(_) => break,
                    Ok(n) => {
                        let usable = n - (n % 2);
                        if usable > 0 {
                            let pcm = &buf[..usable];
                            let db = peak_dbfs_s16le(pcm);
                            on_pcm(pcm, db);
                        }
                    }
                }
            }
        });

        Ok(Self {
            in_tx: Some(in_tx),
            writer: Some(writer),
            reader: Some(reader),
            child: Some(child),
        })
    }

    pub fn push(&self, aac_adts: &[u8]) {
        if aac_adts.is_empty() {
            return;
        }
        if let Some(tx) = &self.in_tx {
            match tx.try_send(aac_adts.to_vec()) {
                Ok(()) | Err(TrySendError::Full(_)) | Err(TrySendError::Disconnected(_)) => {}
            }
        }
    }

    pub fn shutdown(&mut self) {
        self.in_tx.take();
        if let Some(w) = self.writer.take() {
            let _ = w.join();
        }
        if let Some(mut child) = self.child.take() {
            let _ = child.kill();
            let _ = child.wait();
        }
        if let Some(r) = self.reader.take() {
            let _ = r.join();
        }
    }
}

impl Drop for AudioDecoder {
    fn drop(&mut self) {
        self.shutdown();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::{Arc, Mutex};
    use std::time::{Duration, Instant};

    #[test]
    fn peak_dbfs_bounds_and_silence() {
        assert_eq!(peak_dbfs_s16le(&[0, 0, 0, 0]), -60);
        assert_eq!(peak_dbfs_s16le(&i16::MAX.to_le_bytes()), 0);
        let half = (16384i16).to_le_bytes();
        assert!((-7..=-5).contains(&peak_dbfs_s16le(&half)));
    }

    #[test]
    fn audio_decoder_decodes_aac_adts_stream() -> Result<(), Box<dyn std::error::Error>> {
        let aac = Command::new("ffmpeg")
            .args([
                "-nostdin",
                "-loglevel",
                "error",
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=440:duration=0.6:sample_rate=48000",
                "-ac",
                "1",
                "-c:a",
                "aac",
                "-b:a",
                "128k",
                "-f",
                "adts",
                "pipe:1",
            ])
            .output()?;
        assert!(aac.status.success() && !aac.stdout.is_empty());

        let got = Arc::new(Mutex::new((0usize, -60i32)));
        let got_cb = Arc::clone(&got);
        let mut dec = AudioDecoder::spawn(move |pcm, db| {
            if let Ok(mut state) = got_cb.lock() {
                state.0 += pcm.len();
                if db > state.1 {
                    state.1 = db;
                }
            }
        })?;
        for chunk in aac.stdout.chunks(512) {
            dec.push(chunk);
        }
        let deadline = Instant::now() + Duration::from_secs(3);
        while Instant::now() < deadline {
            if let Ok(state) = got.lock()
                && state.0 > 8000
            {
                break;
            }
            thread::sleep(Duration::from_millis(25));
        }
        dec.shutdown();
        let (bytes, max_db) = got.lock().map(|g| *g).unwrap_or((0, -60));
        assert!(bytes > 8000, "expected decoded PCM bytes, got {bytes}");
        assert!(max_db > -25, "expected audible sine wave peak, got {max_db} dBFS");
        Ok(())
    }
}
