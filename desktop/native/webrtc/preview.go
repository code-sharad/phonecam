package main

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"math"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

func publishAtomic(dir, name string, data []byte) bool {
	if dir == "" {
		return false
	}
	target := filepath.Join(dir, name)
	staging := filepath.Join(dir, name+".tmp")
	f, err := os.OpenFile(staging, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0o600)
	if err != nil {
		return false
	}
	if _, err := f.Write(data); err != nil {
		_ = f.Close()
		_ = os.Remove(staging)
		return false
	}
	if err := f.Close(); err != nil {
		_ = os.Remove(staging)
		return false
	}
	if err := os.Rename(staging, target); err != nil {
		_ = os.Remove(staging)
		return false
	}
	return true
}

func probeVAAPI() bool {
	if _, err := os.Stat("/dev/dri/renderD128"); err != nil {
		return false
	}
	// Quick 1-frame check avoids failing mid-stream on unsupported drivers/profiles.
	cmd := exec.Command(
		"ffmpeg", "-nostdin", "-loglevel", "error",
		"-hwaccel", "vaapi",
		"-hwaccel_device", "/dev/dri/renderD128",
		"-f", "lavfi", "-i", "color=c=black:s=64x64:d=0.05",
		"-frames:v", "1",
		"-f", "null", "-",
	)
	return cmd.Run() == nil
}

func validV4L2Device(dev string) bool {
	if !strings.HasPrefix(dev, "/dev/video") || len(dev) <= len("/dev/video") {
		return false
	}
	for i := len("/dev/video"); i < len(dev); i++ {
		if dev[i] < '0' || dev[i] > '9' {
			return false
		}
	}
	return true
}

func validVdevDir(dir string) bool {
	if !strings.HasPrefix(dir, "/dev/shm/phonecam-vdev-") || len(dir) <= len("/dev/shm/phonecam-vdev-") {
		return false
	}
	for i := len("/dev/shm/phonecam-vdev-"); i < len(dir); i++ {
		c := dir[i]
		if !((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_') {
			return false
		}
	}
	return true
}

func loadVdevMeta(dir string) (int, int) {
	raw, err := os.ReadFile(filepath.Join(dir, "meta.json"))
	if err != nil {
		return 1920, 1080
	}
	var m struct {
		Width  int `json:"width"`
		Height int `json:"height"`
	}
	if err := json.Unmarshal(raw, &m); err != nil {
		return 1920, 1080
	}
	if m.Width >= 160 && m.Width <= 3840 && m.Height >= 120 && m.Height <= 2160 && m.Width%2 == 0 && m.Height%2 == 0 {
		return m.Width, m.Height
	}
	return 1920, 1080
}

func buildV4L2FFmpegArgs(codec, hwaccel string, width, height int, v4l2Dev string) []string {
	if codec != "hevc" {
		codec = "h264"
	}
	scaleFilter := fmt.Sprintf("scale=%d:%d:flags=fast_bilinear", width, height)
	args := []string{
		"-nostdin", "-loglevel", "error",
		"-flags", "low_delay",
		"-probesize", "32768",
		"-analyzeduration", "0",
		"-avioflags", "direct",
	}
	if hwaccel == "vaapi" {
		args = append(args, "-hwaccel", "vaapi", "-hwaccel_device", "/dev/dri/renderD128")
	} else {
		args = append(args, "-threads", "2")
	}
	args = append(args,
		"-f", codec, "-i", "pipe:0",
		"-vf", scaleFilter,
		"-fps_mode", "passthrough",
		"-f", "v4l2", "-pix_fmt", "yuyv422", v4l2Dev,
	)
	return args
}

func buildVcamSockFFmpegArgs(codec, hwaccel string, dstW, dstH int) []string {
	if codec != "hevc" {
		codec = "h264"
	}
	vf := fmt.Sprintf("scale=%d:%d:force_original_aspect_ratio=decrease:flags=fast_bilinear,pad=%d:%d:(ow-iw)/2:(oh-ih)/2:color=0x111110", dstW, dstH, dstW, dstH)
	args := []string{
		"-nostdin", "-loglevel", "error",
		"-flags", "low_delay",
		"-probesize", "32768",
		"-analyzeduration", "0",
		"-avioflags", "direct",
	}
	if hwaccel == "vaapi" {
		args = append(args, "-hwaccel", "vaapi", "-hwaccel_device", "/dev/dri/renderD128")
	} else {
		args = append(args, "-threads", "2")
	}
	args = append(args,
		"-f", codec, "-i", "pipe:0",
		"-vf", vf,
		"-fps_mode", "passthrough",
		"-flush_packets", "1",
		"-f", "rawvideo", "-pix_fmt", "yuyv422", "pipe:1",
	)
	return args
}

type unixSockWriter struct {
	path   string
	ch     chan []byte
	done   chan struct{}
	mu     sync.Mutex
	closed bool
}

func newUnixSockWriter(path string, cap int) *unixSockWriter {
	w := &unixSockWriter{
		path: path,
		ch:   make(chan []byte, cap),
		done: make(chan struct{}),
	}
	go w.run()
	return w
}

func (w *unixSockWriter) send(data []byte) {
	if w == nil || len(data) == 0 {
		return
	}
	w.mu.Lock()
	if w.closed {
		w.mu.Unlock()
		return
	}
	cp := make([]byte, len(data))
	copy(cp, data)
	select {
	case w.ch <- cp:
	default:
		select {
		case <-w.ch:
		default:
		}
		select {
		case w.ch <- cp:
		default:
		}
	}
	w.mu.Unlock()
}

func (w *unixSockWriter) run() {
	defer close(w.done)
	var conn net.Conn
	defer func() {
		if conn != nil {
			_ = conn.Close()
		}
	}()
	for data := range w.ch {
		if conn == nil {
			c, err := net.DialTimeout("unix", w.path, 300*time.Millisecond)
			if err != nil {
				continue
			}
			conn = c
		}
		_ = conn.SetWriteDeadline(time.Now().Add(500 * time.Millisecond))
		if _, err := conn.Write(data); err != nil {
			_ = conn.Close()
			conn = nil
		}
	}
}

func (w *unixSockWriter) close() {
	if w == nil {
		return
	}
	w.mu.Lock()
	if w.closed {
		w.mu.Unlock()
		return
	}
	w.closed = true
	close(w.ch)
	w.mu.Unlock()
	select {
	case <-w.done:
	case <-time.After(1 * time.Second):
	}
}

func buildPreviewFFmpegArgs(codec, hwaccel string, width, height int) []string {
	if codec != "hevc" {
		codec = "h264"
	}
	// Always scale to exact output dimensions so dynamic WebRTC resolution shifts
	// can never pack mismatched-size frames into the fixed width*height*4 RGBA buffer.
	scaleFilter := fmt.Sprintf("scale=%d:%d:flags=fast_bilinear", width, height)
	// Verified on ffmpeg n9.1: omit -fflags nobuffer (causes raw pipe probe drops).
	if hwaccel == "vaapi" {
		return []string{
			"-nostdin", "-loglevel", "error",
			"-flags", "low_delay",
			"-probesize", "32768",
			"-analyzeduration", "0",
			"-avioflags", "direct",
			"-hwaccel", "vaapi",
			"-hwaccel_device", "/dev/dri/renderD128",
			"-f", codec, "-i", "pipe:0",
			"-vf", scaleFilter,
			"-fps_mode", "passthrough",
			"-flush_packets", "1",
			"-f", "rawvideo", "-pix_fmt", "rgba", "pipe:1",
		}
	}
	return []string{
		"-nostdin", "-loglevel", "error",
		"-flags", "low_delay",
		"-probesize", "32768",
		"-analyzeduration", "0",
		"-avioflags", "direct",
		"-threads", "2",
		"-f", codec, "-i", "pipe:0",
		"-vf", scaleFilter,
		"-fps_mode", "passthrough",
		"-flush_packets", "1",
		"-f", "rawvideo", "-pix_fmt", "rgba", "pipe:1",
	}
}

func buildSeparateFFplayArgs(codec, title string) []string {
	if codec != "hevc" {
		codec = "h264"
	}
	return []string{
		"-loglevel", "error",
		"-probesize", "131072",
		"-analyzeduration", "0",
		"-flags", "low_delay",
		"-framedrop",
		"-sync", "ext",
		"-window_title", title,
		"-f", codec, "-i", "pipe:0",
	}
}

func buildAudioFFmpegArgs() []string {
	return []string{
		"-nostdin", "-loglevel", "error",
		"-flags", "low_delay",
		"-probesize", "4096",
		"-analyzeduration", "0",
		"-f", "ogg", "-i", "pipe:0",
		"-flush_packets", "1",
		"-f", "s16le", "-ac", "1", "-ar", "48000", "pipe:1",
	}
}

// videoPreviewPipe decouples real-time RTP reception from ffmpeg preview decoding
// and runs an optional v4l2loopback writer in its own isolated subprocess/goroutine.
// Bounded to 8 frames; on backlog, drops locally until the next keyframe without
// spamming RTCP PLI onto the Wi-Fi link.
type videoPreviewPipe struct {
	ch                     chan []byte
	vcamCh                 chan []byte
	cmd                    *exec.Cmd
	stdin                  io.WriteCloser
	stdout                 io.ReadCloser
	vcamCmd                *exec.Cmd
	vcamStdin              io.WriteCloser
	vcamStdout             io.ReadCloser
	vcamSock               *unixSockWriter
	vcamFrameBytes         int
	done                   chan struct{}
	writerDone             chan struct{}
	vcamDone               chan struct{}
	vcamReaderDone         chan struct{}
	mu                     sync.Mutex
	closed                 bool
	waitingForKeyframe     bool
	vcamWaitingForKeyframe bool
	vcamFailed             atomic.Bool
	previewFailed          atomic.Bool
	dropped                atomic.Int64
	vcamDropped            atomic.Int64
	onNeedKeyframe         func()
	onError                func(component, message string)
	frameBytes             int
	sessionDir             string
	maxFPS                 float64
}

func startV4L2Process(codec, useHW string, width, height int, v4l2Dev string) (*exec.Cmd, io.WriteCloser, error) {
	vcamCmd := exec.Command("ffmpeg", buildV4L2FFmpegArgs(codec, useHW, width, height, v4l2Dev)...)
	vcamStdin, err := vcamCmd.StdinPipe()
	if err != nil {
		return nil, nil, err
	}
	if err := vcamCmd.Start(); err != nil {
		_ = vcamStdin.Close()
		return nil, nil, err
	}
	return vcamCmd, vcamStdin, nil
}

func (p *videoPreviewPipe) reportError(component, message string) {
	if p.onError != nil {
		p.onError(component, message)
	}
}

func (p *videoPreviewPipe) attachV4L2(codec, useHW string, width, height int, v4l2Dev string) {
	if v4l2Dev == "" {
		return
	}
	vcamCmd, vcamStdin, err := startV4L2Process(codec, useHW, width, height, v4l2Dev)
	if err != nil {
		p.vcamFailed.Store(true)
		p.reportError("vcam", "Unable to start virtual camera: "+err.Error())
		return
	}
	p.vcamCmd = vcamCmd
	p.vcamStdin = vcamStdin
	p.vcamCh = make(chan []byte, 8)
	p.vcamDone = make(chan struct{})
	go p.runVcamWriter()
}

func (p *videoPreviewPipe) attachVcamSock(codec, useHW, vdevDir string) {
	if vdevDir == "" || !validVdevDir(vdevDir) {
		return
	}
	dstW, dstH := loadVdevMeta(vdevDir)
	cmd := exec.Command("ffmpeg", buildVcamSockFFmpegArgs(codec, useHW, dstW, dstH)...)
	stdin, err := cmd.StdinPipe()
	if err != nil {
		return
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		_ = stdin.Close()
		return
	}
	if err := cmd.Start(); err != nil {
		_ = stdin.Close()
		_ = stdout.Close()
		p.vcamFailed.Store(true)
		p.reportError("vcam", "Unable to start virtual camera feed: "+err.Error())
		return
	}
	p.vcamCmd = cmd
	p.vcamStdin = stdin
	p.vcamStdout = stdout
	p.vcamFrameBytes = dstW * dstH * 2
	p.vcamSock = newUnixSockWriter(filepath.Join(vdevDir, "video.sock"), 2)
	p.vcamCh = make(chan []byte, 8)
	p.vcamDone = make(chan struct{})
	p.vcamReaderDone = make(chan struct{})
	go p.runVcamWriter()
	go p.runVcamSockReader()
}

func (p *videoPreviewPipe) runVcamSockReader() {
	defer close(p.vcamReaderDone)
	defer func() {
		if p.vcamStdout != nil {
			_ = p.vcamStdout.Close()
		}
	}()
	buf := make([]byte, p.vcamFrameBytes)
	for {
		if _, err := io.ReadFull(p.vcamStdout, buf); err != nil {
			return
		}
		if p.vcamSock != nil {
			p.vcamSock.send(buf)
		}
	}
}

func startVideoPreviewPipe(
	codec string,
	view string,
	mode string,
	width, height int,
	sessionDir string,
	hwaccel string,
	v4l2Dev string,
	vdevDir string,
	onNeedKeyframe func(),
	onError func(component, message string),
) (*videoPreviewPipe, error) {
	if v4l2Dev != "" && !validV4L2Device(v4l2Dev) {
		return nil, fmt.Errorf("invalid v4l2 device: %s", v4l2Dev)
	}
	if vdevDir != "" && !validVdevDir(vdevDir) {
		return nil, fmt.Errorf("invalid vdev dir: %s", vdevDir)
	}
	useHW := "none"
	if hwaccel == "vaapi" && probeVAAPI() {
		useHW = "vaapi"
	}

	if view == "separate" {
		title := "PhoneCam Preview"
		if mode == "record" {
			title = "PhoneCam Recording"
		}
		cmd := exec.Command("ffplay", buildSeparateFFplayArgs(codec, title)...)
		stdin, err := cmd.StdinPipe()
		if err != nil {
			return nil, err
		}
		if err := cmd.Start(); err != nil {
			_ = stdin.Close()
			return nil, err
		}
		p := &videoPreviewPipe{
			ch:             make(chan []byte, 8),
			cmd:            cmd,
			stdin:          stdin,
			done:           make(chan struct{}),
			writerDone:     make(chan struct{}),
			onNeedKeyframe: onNeedKeyframe,
			onError:        onError,
		}
		close(p.done)
		go p.runWriter()
		if vdevDir != "" {
			p.attachVcamSock(codec, useHW, vdevDir)
		} else {
			p.attachV4L2(codec, useHW, width, height, v4l2Dev)
		}
		return p, nil
	}

	if (sessionDir == "" && v4l2Dev == "") || width <= 0 || height <= 0 {
		return nil, nil
	}

	if sessionDir == "" && v4l2Dev != "" {
		cmd, stdin, err := startV4L2Process(codec, useHW, width, height, v4l2Dev)
		if err != nil {
			return nil, err
		}
		p := &videoPreviewPipe{
			ch:             make(chan []byte, 8),
			cmd:            cmd,
			stdin:          stdin,
			done:           make(chan struct{}),
			writerDone:     make(chan struct{}),
			onNeedKeyframe: onNeedKeyframe,
			onError:        onError,
		}
		close(p.done)
		go p.runWriter()
		return p, nil
	}

	cmd := exec.Command("ffmpeg", buildPreviewFFmpegArgs(codec, useHW, width, height)...)
	stdin, err := cmd.StdinPipe()
	if err != nil {
		return nil, err
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		_ = stdin.Close()
		return nil, err
	}
	if err := cmd.Start(); err != nil {
		_ = stdin.Close()
		_ = stdout.Close()
		return nil, err
	}

	p := &videoPreviewPipe{
		ch:             make(chan []byte, 8),
		cmd:            cmd,
		stdin:          stdin,
		stdout:         stdout,
		done:           make(chan struct{}),
		writerDone:     make(chan struct{}),
		onNeedKeyframe: onNeedKeyframe,
		onError:        onError,
		frameBytes:     width * height * 4,
		sessionDir:     sessionDir,
		maxFPS:         30.0,
	}
	go p.runWriter()
	go p.runReader()
	if vdevDir == "" {
		p.attachV4L2(codec, useHW, width, height, v4l2Dev)
	}
	return p, nil
}

func (p *videoPreviewPipe) runWriter() {
	defer close(p.writerDone)
	defer func() { _ = p.stdin.Close() }()
	for data := range p.ch {
		if _, err := p.stdin.Write(data); err != nil {
			if p.previewFailed.CompareAndSwap(false, true) && !p.isClosed() {
				p.reportError("preview", "Preview decoder stopped: "+err.Error())
			}
			return
		}
	}
}

func (p *videoPreviewPipe) isClosed() bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.closed
}

func (p *videoPreviewPipe) runVcamWriter() {
	defer close(p.vcamDone)
	defer func() {
		if p.vcamStdin != nil {
			_ = p.vcamStdin.Close()
		}
	}()
	for data := range p.vcamCh {
		if p.vcamFailed.Load() {
			continue
		}
		if _, err := p.vcamStdin.Write(data); err != nil {
			if p.vcamFailed.CompareAndSwap(false, true) && !p.isClosed() {
				p.reportError("vcam", "Virtual camera writer failed: "+err.Error())
			}
			_ = p.vcamStdin.Close()
		}
	}
}

func (p *videoPreviewPipe) runReader() {
	defer close(p.done)
	defer func() { _ = p.stdout.Close() }()
	buf := make([]byte, p.frameBytes)
	var seq int64
	var lastPublish time.Time
	minInterval := time.Duration(float64(time.Second) * 0.9 / p.maxFPS)
	for {
		if _, err := io.ReadFull(p.stdout, buf); err != nil {
			return
		}
		now := time.Now()
		if !lastPublish.IsZero() && now.Sub(lastPublish) < minInterval {
			continue
		}
		if publishAtomic(p.sessionDir, "frame", buf) {
			seq++
			publishAtomic(p.sessionDir, "frame_seq", []byte(fmt.Sprintf("%d", seq)))
			lastPublish = now
		}
	}
}

func (p *videoPreviewPipe) push(data []byte, isKeyframe bool) bool {
	if p == nil || len(data) == 0 {
		return false
	}
	ok := false
	p.mu.Lock()
	if p.closed {
		p.mu.Unlock()
		return false
	}
	// Make one immutable copy shared across preview and optional v4l2 writers.
	cp := make([]byte, len(data))
	copy(cp, data)

	if !p.waitingForKeyframe || isKeyframe {
		select {
		case p.ch <- cp:
			p.waitingForKeyframe = false
			ok = true
		default:
			p.waitingForKeyframe = true
			p.dropped.Add(1)
		}
	} else {
		p.dropped.Add(1)
	}

	if p.vcamCh != nil && !p.vcamFailed.Load() {
		if !p.vcamWaitingForKeyframe || isKeyframe {
			select {
			case p.vcamCh <- cp:
				p.vcamWaitingForKeyframe = false
			default:
				p.vcamWaitingForKeyframe = true
				p.vcamDropped.Add(1)
			}
		} else {
			p.vcamDropped.Add(1)
		}
	}
	p.mu.Unlock()
	return ok
}

func (p *videoPreviewPipe) close() {
	if p == nil {
		return
	}
	p.mu.Lock()
	if p.closed {
		p.mu.Unlock()
		return
	}
	p.closed = true
	close(p.ch)
	hasVcam := p.vcamCh != nil
	if hasVcam {
		close(p.vcamCh)
	}
	p.mu.Unlock()

	select {
	case <-p.writerDone:
	case <-time.After(1 * time.Second):
	}
	if hasVcam {
		select {
		case <-p.vcamDone:
		case <-time.After(1 * time.Second):
		}
	}
	if p.vcamCmd != nil && p.vcamCmd.Process != nil {
		_ = p.vcamCmd.Process.Signal(os.Interrupt)
		vWait := make(chan error, 1)
		go func() { vWait <- p.vcamCmd.Wait() }()
		select {
		case <-vWait:
		case <-time.After(1000 * time.Millisecond):
			_ = p.vcamCmd.Process.Kill()
			<-vWait
		}
	}
	if p.vcamReaderDone != nil {
		select {
		case <-p.vcamReaderDone:
		case <-time.After(1 * time.Second):
		}
	}
	if p.vcamSock != nil {
		p.vcamSock.close()
	}
	// Allow ffmpeg to drain/flush decoded preview frames on EOF before interrupting.
	select {
	case <-p.done:
		if p.cmd != nil && p.cmd.Process != nil {
			_ = p.cmd.Wait()
		}
		return
	case <-time.After(400 * time.Millisecond):
	}
	if p.cmd != nil && p.cmd.Process != nil {
		_ = p.cmd.Process.Signal(os.Interrupt)
		waitCh := make(chan error, 1)
		go func() { waitCh <- p.cmd.Wait() }()
		select {
		case <-waitCh:
		case <-time.After(1500 * time.Millisecond):
			_ = p.cmd.Process.Kill()
			<-waitCh
		}
	}
	select {
	case <-p.done:
	case <-time.After(1 * time.Second):
	}
}

// audioMonitorPipe decodes Ogg/Opus frames via ffmpeg into s16le 48 kHz mono PCM,
// publishing peak levels to sessionDir/peak and optionally piping to pacat.
type audioMonitorPipe struct {
	ch         chan []byte
	cmd        *exec.Cmd
	stdin      io.WriteCloser
	stdout     io.ReadCloser
	pacatCmd   *exec.Cmd
	pacatStdin io.WriteCloser
	vmicSock   *unixSockWriter
	done       chan struct{}
	writerDone chan struct{}
	mu         sync.Mutex
	closed     bool
	sessionDir string
}

func startAudioMonitorPipe(sessionDir string, listen bool, vdevDir string) (*audioMonitorPipe, error) {
	if sessionDir == "" && !listen && vdevDir == "" {
		return nil, nil
	}
	var pacatCmd *exec.Cmd
	var pacatStdin io.WriteCloser
	if listen {
		pacatCmd = exec.Command(
			"pacat", "--raw", "--rate=48000", "--channels=1", "--format=s16le",
			"--latency-msec=25", "--client-name=PhoneCam",
		)
		var err error
		pacatStdin, err = pacatCmd.StdinPipe()
		if err != nil {
			return nil, err
		}
		if err := pacatCmd.Start(); err != nil {
			_ = pacatStdin.Close()
			return nil, err
		}
	}

	cmd := exec.Command("ffmpeg", buildAudioFFmpegArgs()...)
	stdin, err := cmd.StdinPipe()
	if err != nil {
		if pacatStdin != nil {
			_ = pacatStdin.Close()
		}
		if pacatCmd != nil && pacatCmd.Process != nil {
			_ = pacatCmd.Process.Kill()
			_ = pacatCmd.Wait()
		}
		return nil, err
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		_ = stdin.Close()
		if pacatStdin != nil {
			_ = pacatStdin.Close()
		}
		if pacatCmd != nil && pacatCmd.Process != nil {
			_ = pacatCmd.Process.Kill()
			_ = pacatCmd.Wait()
		}
		return nil, err
	}
	if err := cmd.Start(); err != nil {
		_ = stdin.Close()
		_ = stdout.Close()
		if pacatStdin != nil {
			_ = pacatStdin.Close()
		}
		if pacatCmd != nil && pacatCmd.Process != nil {
			_ = pacatCmd.Process.Kill()
			_ = pacatCmd.Wait()
		}
		return nil, err
	}

	var vmicSock *unixSockWriter
	if vdevDir != "" && validVdevDir(vdevDir) {
		vmicSock = newUnixSockWriter(filepath.Join(vdevDir, "audio.sock"), 12)
	}
	p := &audioMonitorPipe{
		ch:         make(chan []byte, 64),
		cmd:        cmd,
		stdin:      stdin,
		stdout:     stdout,
		pacatCmd:   pacatCmd,
		pacatStdin: pacatStdin,
		vmicSock:   vmicSock,
		done:       make(chan struct{}),
		writerDone: make(chan struct{}),
		sessionDir: sessionDir,
	}
	go p.runWriter()
	go p.runReader()
	return p, nil
}

func (p *audioMonitorPipe) Write(b []byte) (int, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.closed {
		return len(b), nil
	}
	cp := make([]byte, len(b))
	copy(cp, b)
	select {
	case p.ch <- cp:
	default:
	}
	return len(b), nil
}

func (p *audioMonitorPipe) runWriter() {
	defer close(p.writerDone)
	defer func() { _ = p.stdin.Close() }()
	for chunk := range p.ch {
		if _, err := p.stdin.Write(chunk); err != nil {
			return
		}
	}
}

func (p *audioMonitorPipe) runReader() {
	defer close(p.done)
	defer func() { _ = p.stdout.Close() }()
	buf := make([]byte, 6144) // 64 ms at 48 kHz mono s16le
	var lastPublish time.Time
	pendingPeak := 0
	for {
		n, err := p.stdout.Read(buf)
		if n > 0 {
			usable := n - (n % 2)
			for i := 0; i < usable; i += 2 {
				sample := int(int16(binary.LittleEndian.Uint16(buf[i : i+2])))
				if sample == math.MinInt16 {
					sample = 32767
				} else if sample < 0 {
					sample = -sample
				}
				if sample > pendingPeak {
					pendingPeak = sample
				}
			}
			now := time.Now()
			if p.sessionDir != "" && (lastPublish.IsZero() || now.Sub(lastPublish) >= 65*time.Millisecond) {
				publishAtomic(p.sessionDir, "peak", []byte(fmt.Sprintf("%d", pendingPeak)))
				pendingPeak = 0
				lastPublish = now
			}
			if p.pacatStdin != nil {
				_, _ = p.pacatStdin.Write(buf[:usable])
			}
			if p.vmicSock != nil && usable > 0 {
				p.vmicSock.send(buf[:usable])
			}
		}
		if err != nil {
			return
		}
	}
}

func (p *audioMonitorPipe) Close() error {
	p.close()
	return nil
}

func (p *audioMonitorPipe) close() {
	if p == nil {
		return
	}
	p.mu.Lock()
	if p.closed {
		p.mu.Unlock()
		return
	}
	p.closed = true
	close(p.ch)
	p.mu.Unlock()

	select {
	case <-p.writerDone:
	case <-time.After(1 * time.Second):
	}
	if p.cmd != nil && p.cmd.Process != nil {
		_ = p.cmd.Process.Signal(os.Interrupt)
		waitCh := make(chan error, 1)
		go func() { waitCh <- p.cmd.Wait() }()
		select {
		case <-waitCh:
		case <-time.After(1 * time.Second):
			_ = p.cmd.Process.Kill()
			<-waitCh
		}
	}
	select {
	case <-p.done:
	case <-time.After(1 * time.Second):
	}
	if p.pacatStdin != nil {
		_ = p.pacatStdin.Close()
	}
	if p.pacatCmd != nil && p.pacatCmd.Process != nil {
		_ = p.pacatCmd.Process.Kill()
		_ = p.pacatCmd.Wait()
	}
	if p.vmicSock != nil {
		p.vmicSock.close()
	}
}

// fanoutWriter writes the exact same bytes (e.g., Ogg stream) to multiple writers
// without letting a slow preview pipe fail a disk recording write.
type fanoutWriter struct {
	file    io.WriteCloser
	monitor *audioMonitorPipe
}

func (f *fanoutWriter) Write(p []byte) (int, error) {
	if f.monitor != nil {
		_, _ = f.monitor.Write(p)
	}
	if f.file != nil {
		return f.file.Write(p)
	}
	return len(p), nil
}

func (f *fanoutWriter) Close() error {
	if f.monitor != nil {
		f.monitor.close()
	}
	if f.file != nil {
		return f.file.Close()
	}
	return nil
}

var _ = bytes.NewBuffer
