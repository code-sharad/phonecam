package main

import (
	"bufio"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/pion/interceptor"
	"github.com/pion/interceptor/pkg/twcc"
	"github.com/pion/rtcp"
	"github.com/pion/rtp/codecs"
	"github.com/pion/webrtc/v4"
	"github.com/pion/webrtc/v4/pkg/media/oggwriter"
	"github.com/pion/webrtc/v4/pkg/media/samplebuilder"
)

type config struct {
	mode            string
	width           int
	height          int
	fps             int
	bitrateKbps     int
	audio           bool
	sessionDir      string
	view            string
	monitor         string
	h264Out         string
	opusOut         string
	v4l2Dev         string
	vdevDir         string
	hwaccel         string
	gatherTimeoutMs int
	icePortMin      int
	icePortMax      int
	includeLoopback bool
}

type stdinMsg struct {
	Type string `json:"type"`
	SDP  string `json:"sdp"`
}

type emitter struct {
	mu  sync.Mutex
	enc *json.Encoder
}

func newEmitter(w io.Writer) *emitter {
	return &emitter{enc: json.NewEncoder(w)}
}

func (e *emitter) send(v any) {
	e.mu.Lock()
	defer e.mu.Unlock()
	_ = e.enc.Encode(v)
}

func (e *emitter) sendErr(msg string) {
	e.send(map[string]any{"type": "error", "message": msg})
}

func newConfiguredAPI(cfg config) (*webrtc.API, *net.UDPConn, error) {
	m := &webrtc.MediaEngine{}

	videoFeedback := []webrtc.RTCPFeedback{
		{Type: "goog-remb", Parameter: ""},
		{Type: "transport-cc", Parameter: ""},
		{Type: "ccm", Parameter: "fir"},
		{Type: "nack", Parameter: ""},
		{Type: "nack", Parameter: "pli"},
	}
	// Prefer H.265/HEVC (~50% lower bitrate & faster decode); keep H.264 right behind as fallback.
	hevcProfiles := []struct {
		pt   webrtc.PayloadType
		fmtp string
	}{
		{96, "level-id=150;profile-id=1;tier-flag=0;tx-mode=SRST"},
		{98, "level-id=120;profile-id=1;tier-flag=0;tx-mode=SRST"},
		{100, "level-id=93;profile-id=1;tier-flag=0;tx-mode=SRST"},
	}
	for _, p := range hevcProfiles {
		if err := m.RegisterCodec(webrtc.RTPCodecParameters{
			RTPCodecCapability: webrtc.RTPCodecCapability{
				MimeType:     webrtc.MimeTypeH265,
				ClockRate:    90000,
				SDPFmtpLine:  p.fmtp,
				RTCPFeedback: videoFeedback,
			},
			PayloadType: p.pt,
		}, webrtc.RTPCodecTypeVideo); err != nil {
			return nil, nil, err
		}
	}
	h264Profiles := []struct {
		pt   webrtc.PayloadType
		fmtp string
	}{
		{102, "level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=640032"},
		{104, "level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=640c2a"},
		{106, "level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42e01f"},
		{108, "level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42001f"},
	}
	for _, p := range h264Profiles {
		if err := m.RegisterCodec(webrtc.RTPCodecParameters{
			RTPCodecCapability: webrtc.RTPCodecCapability{
				MimeType:     webrtc.MimeTypeH264,
				ClockRate:    90000,
				SDPFmtpLine:  p.fmtp,
				RTCPFeedback: videoFeedback,
			},
			PayloadType: p.pt,
		}, webrtc.RTPCodecTypeVideo); err != nil {
			return nil, nil, err
		}
	}

	// Offer retransmission payloads for each video codec so NACKs can be repaired.
	for _, pt := range []webrtc.PayloadType{96, 98, 100, 102, 104, 106, 108} {
		if err := m.RegisterCodec(webrtc.RTPCodecParameters{
			RTPCodecCapability: webrtc.RTPCodecCapability{MimeType: webrtc.MimeTypeRTX, ClockRate: 90000, SDPFmtpLine: "apt=" + itoa(int(pt))},
			PayloadType:        pt + 1,
		}, webrtc.RTPCodecTypeVideo); err != nil {
			return nil, nil, err
		}
	}
	if cfg.audio {
		if err := m.RegisterCodec(webrtc.RTPCodecParameters{
			RTPCodecCapability: webrtc.RTPCodecCapability{
				MimeType:     webrtc.MimeTypeOpus,
				ClockRate:    48000,
				Channels:     2,
				SDPFmtpLine:  "minptime=10;useinbandfec=1;stereo=0;sprop-stereo=0;maxaveragebitrate=96000",
				RTCPFeedback: []webrtc.RTCPFeedback{{Type: "transport-cc", Parameter: ""}},
			},
			PayloadType: 111,
		}, webrtc.RTPCodecTypeAudio); err != nil {
			return nil, nil, err
		}
	}

	i := &interceptor.Registry{}
	// Shorter feedback intervals helped the M56 recover following Wi-Fi stalls.
	if err := webrtc.RegisterDefaultInterceptorsWithOptions(m, i,
		webrtc.WithTWCCOptions(twcc.SendInterval(25*time.Millisecond))); err != nil {
		return nil, nil, err
	}

	se := webrtc.SettingEngine{}
	se.SetNetworkTypes([]webrtc.NetworkType{webrtc.NetworkTypeUDP4})
	se.SetIncludeLoopbackCandidate(cfg.includeLoopback)
	se.SetICETimeouts(3*time.Second, 6*time.Second, 1*time.Second)
	se.SetReceiveMTU(2048)

	// Bind a large-buffer UDP4 socket (4 MiB recv / 2 MiB send) so 1080p IDR bursts
	// never drop in the Linux kernel default 212 KiB buffer and collapse WebRTC GCC.
	var udpConn *net.UDPConn
	bindPort := 0
	if cfg.icePortMin > 0 && cfg.icePortMax >= cfg.icePortMin && cfg.icePortMax <= 65535 {
		bindPort = cfg.icePortMin
	}
	if !cfg.includeLoopback {
		conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4zero, Port: bindPort})
		if err == nil {
			_ = conn.SetReadBuffer(4 * 1024 * 1024)
			_ = conn.SetWriteBuffer(2 * 1024 * 1024)
			se.SetICEUDPMux(webrtc.NewICEUDPMux(nil, conn))
			udpConn = conn
		}
	}
	if udpConn == nil && cfg.icePortMin > 0 && cfg.icePortMax >= cfg.icePortMin && cfg.icePortMax <= 65535 {
		if err := se.SetEphemeralUDPPortRange(uint16(cfg.icePortMin), uint16(cfg.icePortMax)); err != nil {
			return nil, nil, err
		}
	}

	return webrtc.NewAPI(
		webrtc.WithMediaEngine(m),
		webrtc.WithInterceptorRegistry(i),
		webrtc.WithSettingEngine(se),
	), udpConn, nil
}

type sessionStats struct {
	videoFrames  atomic.Int64
	audioFrames  atomic.Int64
	videoBytes   atomic.Int64
	opusBytes    atomic.Int64
	dropped      atomic.Int64
	nacks        atomic.Int64
	plis         atomic.Int64
	packetsLost  atomic.Int64
	firstVideoNs atomic.Int64
	lastVideoNs  atomic.Int64
	firstAudioNs atomic.Int64
	lastAudioNs  atomic.Int64
	lastSeqInit  atomic.Bool
	lastVideoSeq uint16
	lastPliNs    atomic.Int64
}

func (s *sessionStats) recordVideoTime() {
	now := time.Now().UnixNano()
	s.firstVideoNs.CompareAndSwap(0, now)
	s.lastVideoNs.Store(now)
}

func (s *sessionStats) recordAudioTime() {
	now := time.Now().UnixNano()
	s.firstAudioNs.CompareAndSwap(0, now)
	s.lastAudioNs.Store(now)
}

func (s *sessionStats) canSendPLI() bool {
	now := time.Now().UnixNano()
	prev := s.lastPliNs.Load()
	// Avoid back-to-back 150-250 KB IDR storms while a congested Wi-Fi queue drains.
	if now-prev < int64(1000*time.Millisecond) {
		return false
	}
	return s.lastPliNs.CompareAndSwap(prev, now)
}

func runReceiver(cfg config, stdin io.Reader, out *emitter, sigCh <-chan os.Signal) int {
	api, udpConn, err := newConfiguredAPI(cfg)
	if err != nil {
		out.sendErr("WebRTC init failed: " + err.Error())
		return 1
	}
	if udpConn != nil {
		defer func() { _ = udpConn.Close() }()
	}

	pc, err := api.NewPeerConnection(webrtc.Configuration{
		ICEServers:    nil,
		BundlePolicy:  webrtc.BundlePolicyMaxBundle,
		RTCPMuxPolicy: webrtc.RTCPMuxPolicyRequire,
		SDPSemantics:  webrtc.SDPSemanticsUnifiedPlan,
	})
	if err != nil {
		out.sendErr("PeerConnection create failed: " + err.Error())
		return 1
	}
	defer func() { _ = pc.Close() }()

	if _, err := pc.AddTransceiverFromKind(
		webrtc.RTPCodecTypeVideo,
		webrtc.RTPTransceiverInit{Direction: webrtc.RTPTransceiverDirectionRecvonly},
	); err != nil {
		out.sendErr("Video transceiver failed: " + err.Error())
		return 1
	}
	if cfg.audio {
		if _, err := pc.AddTransceiverFromKind(
			webrtc.RTPCodecTypeAudio,
			webrtc.RTPTransceiverInit{Direction: webrtc.RTPTransceiverDirectionRecvonly},
		); err != nil {
			out.sendErr("Audio transceiver failed: " + err.Error())
			return 1
		}
	}

	var (
		h264File    *os.File
		h264Mu      sync.Mutex
		opusFile    *os.File
		oggOut      *oggwriter.OggWriter
		oggMu       sync.Mutex
		previewPipe *videoPreviewPipe
		previewMu   sync.Mutex
		codecName   atomic.Value
		audioPipe   *audioMonitorPipe
		stats       sessionStats
		readyOnce   sync.Once
		stopCh      = make(chan struct{})
		stopOnce    sync.Once
		wg          sync.WaitGroup
		failedMsg   atomic.Value
	)

	requestStop := func() {
		stopOnce.Do(func() { close(stopCh) })
	}

	sendPLI := func(ssrc webrtc.SSRC) {
		if ssrc == 0 || !stats.canSendPLI() {
			return
		}
		stats.plis.Add(1)
		_ = pc.WriteRTCP([]rtcp.Packet{
			&rtcp.PictureLossIndication{MediaSSRC: uint32(ssrc)},
		})
	}

	if cfg.h264Out != "" {
		if err := os.MkdirAll(filepath.Dir(cfg.h264Out), 0o700); err != nil {
			out.sendErr("Unable to create video output directory.")
			return 1
		}
		f, err := os.OpenFile(cfg.h264Out, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
		if err != nil {
			out.sendErr("Unable to open video output file.")
			return 1
		}
		h264File = f
	}

	if cfg.opusOut != "" && cfg.audio {
		if err := os.MkdirAll(filepath.Dir(cfg.opusOut), 0o700); err != nil {
			if h264File != nil {
				_ = h264File.Close()
			}
			out.sendErr("Unable to create audio output directory.")
			return 1
		}
		f, err := os.OpenFile(cfg.opusOut, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
		if err != nil {
			if h264File != nil {
				_ = h264File.Close()
			}
			out.sendErr("Unable to open audio output file.")
			return 1
		}
		opusFile = f
	}

	codecName.Store("h264")
	var videoClock, audioClock trackClock
	var videoTicks atomic.Int64

	needAudioMonitor := cfg.audio && (cfg.mode == "record" || cfg.monitor == "meter" || cfg.monitor == "listen" || cfg.vdevDir != "")
	if needAudioMonitor {
		listen := cfg.mode == "preview" && cfg.monitor == "listen"
		ap, err := startAudioMonitorPipe(cfg.sessionDir, listen, cfg.vdevDir)
		if err != nil {
			if previewPipe != nil {
				previewPipe.close()
			}
			if h264File != nil {
				_ = h264File.Close()
			}
			if opusFile != nil {
				_ = opusFile.Close()
			}
			out.sendErr("Unable to start audio monitor: " + err.Error())
			return 1
		}
		audioPipe = ap
	}

	if cfg.audio && (opusFile != nil || audioPipe != nil) {
		var w io.WriteCloser
		if opusFile != nil && audioPipe != nil {
			w = &fanoutWriter{file: opusFile, monitor: audioPipe}
		} else if opusFile != nil {
			w = opusFile
		} else {
			w = audioPipe
		}
		ow, err := oggwriter.NewWith(w, 48000, 1)
		if err != nil {
			if previewPipe != nil {
				previewPipe.close()
			}
			_ = w.Close()
			if h264File != nil {
				_ = h264File.Close()
			}
			out.sendErr("Unable to initialize Ogg Opus writer: " + err.Error())
			return 1
		}
		oggOut = ow
	}

	cleanupMedia := func() {
		previewMu.Lock()
		pp := previewPipe
		previewPipe = nil
		previewMu.Unlock()
		if pp != nil {
			pp.close()
		}
		oggMu.Lock()
		if oggOut != nil {
			_ = oggOut.Close()
			oggOut = nil
		}
		oggMu.Unlock()
		if audioPipe != nil {
			audioPipe.close()
			audioPipe = nil
		}
		if opusFile != nil {
			_ = opusFile.Close()
			opusFile = nil
		}
		h264Mu.Lock()
		if h264File != nil {
			_ = h264File.Sync()
			_ = h264File.Close()
			h264File = nil
		}
		h264Mu.Unlock()
	}

	pc.OnICEConnectionStateChange(func(state webrtc.ICEConnectionState) {
		out.send(map[string]any{"type": "ice_state", "state": state.String()})
		switch state {
		case webrtc.ICEConnectionStateFailed:
			failedMsg.Store("WebRTC ICE connection failed.")
			requestStop()
		case webrtc.ICEConnectionStateClosed:
			requestStop()
		}
	})

	pc.OnTrack(func(track *webrtc.TrackRemote, receiver *webrtc.RTPReceiver) {
		switch track.Kind() {
		case webrtc.RTPCodecTypeVideo:
			ssrc := track.SSRC()
			go videoClock.readReports(receiver, uint32(ssrc))
			isHEVC := strings.EqualFold(track.Codec().MimeType, webrtc.MimeTypeH265)
			activeCodec := "h264"
			if isHEVC {
				activeCodec = "hevc"
			}
			codecName.Store(activeCodec)

			// Start preview/vcam decoder lazily with the actual negotiated codec (hevc or h264).
			if (cfg.view == "embedded" && (cfg.sessionDir != "" || cfg.v4l2Dev != "")) || cfg.view == "separate" {
				pp, ppErr := startVideoPreviewPipe(
					activeCodec, cfg.view, cfg.mode, cfg.width, cfg.height, cfg.sessionDir, cfg.hwaccel, cfg.v4l2Dev, cfg.vdevDir,
					func() { sendPLI(ssrc) },
					func(component, message string) {
						out.send(map[string]any{"type": "warn", "component": component, "message": message})
					},
				)
				if ppErr != nil {
					out.send(map[string]any{"type": "warn", "component": "preview", "message": "Unable to start preview decoder: " + ppErr.Error()})
				} else {
					previewMu.Lock()
					previewPipe = pp
					previewMu.Unlock()
				}
			}

			readyOnce.Do(func() {
				out.send(map[string]any{
					"type":        "ready",
					"transport":   "webrtc",
					"codec_video": activeCodec,
				})
			})
			// The first picture is already a keyframe. Request another only on loss.
			wg.Add(1)
			go func() {
				defer wg.Done()
				// 256-packet reorder window holds full 1080p keyframe bursts without false drops;
				// WithMaxTimeDelay still bounds live preview latency tightly.
				maxLate := uint16(256)
				maxDelay := 80 * time.Millisecond
				if cfg.mode == "record" {
					maxLate = 512
					maxDelay = 400 * time.Millisecond
				}
				var sb *samplebuilder.SampleBuilder
				if isHEVC {
					sb = samplebuilder.New(
						maxLate,
						newHEVCDepacketizer(),
						track.Codec().ClockRate,
						samplebuilder.WithMaxTimeDelay(maxDelay),
					)
				} else {
					sb = samplebuilder.New(
						maxLate,
						&codecs.H264Packet{},
						track.Codec().ClockRate,
						samplebuilder.WithMaxTimeDelay(maxDelay),
					)
				}
				var h264 h264State
				var hevc hevcState
				var rec *videoRecording
				var buf *bufio.Writer
				if strings.HasSuffix(cfg.h264Out, ".ts") {
					buf = bufio.NewWriterSize(h264File, 64*1024)
					var err error
					rec, err = newVideoRecording(buf, isHEVC)
					if err != nil {
						failedMsg.Store(err.Error())
						requestStop()
						return
					}
					defer func() {
						if err := buf.Flush(); err != nil {
							failedMsg.Store(err.Error())
						}
					}()
				}
				for {
					pkt, _, readErr := track.ReadRTP()
					if readErr != nil {
						if !errors.Is(readErr, io.EOF) {
							select {
							case <-stopCh:
							default:
								sendPLI(ssrc)
							}
						}
						sb.Flush()
					} else {
						if !stats.lastSeqInit.Load() || int16(pkt.SequenceNumber-stats.lastVideoSeq) > 0 {
							if stats.lastSeqInit.Load() && pkt.SequenceNumber-stats.lastVideoSeq > 1 {
								stats.nacks.Add(1)
							}
							stats.lastSeqInit.Store(true)
							stats.lastVideoSeq = pkt.SequenceNumber
						}
						sb.Push(pkt)
					}
					for {
						sample := sb.Pop()
						if sample == nil {
							if readErr != nil {
								return
							}
							break
						}
						if sample.PrevDroppedPackets > 0 {
							stats.packetsLost.Add(int64(sample.PrevDroppedPackets))
							// Never feed inter frames whose references were lost.
							hevc.hasSeenKeyframe = false
							h264.hasSeenKeyframe = false
						}
						var normalized []byte
						var isKey, emit bool
						if isHEVC {
							normalized, isKey, emit = hevc.normalize(sample.Data)
						} else {
							normalized, isKey, emit = h264.normalize(sample.Data)
						}
						if !emit {
							stats.dropped.Add(1)
							sendPLI(ssrc)
							continue
						}
						if rec != nil && rec.started && int32(sample.PacketTimestamp-rec.last) <= 0 {
							// Ignore a duplicate or late repair before counting the picture.
							continue
						}
						videoClock.first.CompareAndSwap(0, uint64(sample.PacketTimestamp)+1)
						stats.recordVideoTime()
						stats.videoFrames.Add(1)
						stats.videoBytes.Add(int64(len(normalized)))

						if cfg.h264Out != "" {
							h264Mu.Lock()
							var err error
							if h264File != nil {
								if rec != nil {
									err = rec.write(normalized, sample.PacketTimestamp, isKey)
									videoTicks.Store(rec.pts)
								} else {
									_, err = h264File.Write(normalized)
								}
							}
							h264Mu.Unlock()
							if err != nil {
								failedMsg.Store(err.Error())
								requestStop()
								return
							}
						}
						previewMu.Lock()
						pp := previewPipe
						previewMu.Unlock()
						if pp != nil {
							pp.push(normalized, isKey)
						}
					}
				}
			}()

		case webrtc.RTPCodecTypeAudio:
			go audioClock.readReports(receiver, uint32(track.SSRC()))
			wg.Add(1)
			go func() {
				defer wg.Done()
				audio := newOpusReceiver()
				for {
					pkt, _, readErr := track.ReadRTP()
					if readErr != nil {
						pkt = nil
					}
					if pkt != nil && len(pkt.Payload) > 0 {
						audioClock.first.CompareAndSwap(0, uint64(pkt.Timestamp)+1)
						stats.recordAudioTime()
						stats.audioFrames.Add(1)
						stats.opusBytes.Add(int64(len(pkt.Payload)))
					}
					oggMu.Lock()
					var err error
					if oggOut != nil {
						err = audio.push(pkt, oggOut.WriteRTP)
					}
					oggMu.Unlock()
					if err != nil {
						failedMsg.Store(err.Error())
						requestStop()
						return
					}
					if readErr != nil {
						return
					}
				}
			}()
		}
	})

	offer, err := pc.CreateOffer(nil)
	if err != nil {
		cleanupMedia()
		out.sendErr("WebRTC offer creation failed: " + err.Error())
		return 1
	}

	gatherComplete := webrtc.GatheringCompletePromise(pc)
	if err := pc.SetLocalDescription(offer); err != nil {
		cleanupMedia()
		out.sendErr("WebRTC SetLocalDescription failed: " + err.Error())
		return 1
	}

	gatherTimeout := time.Duration(cfg.gatherTimeoutMs) * time.Millisecond
	if gatherTimeout <= 0 {
		gatherTimeout = 2 * time.Second
	}
	select {
	case <-gatherComplete:
	case <-time.After(gatherTimeout):
	}

	localDesc := pc.LocalDescription()
	if localDesc == nil || localDesc.SDP == "" {
		cleanupMedia()
		out.sendErr("WebRTC failed to gather local SDP offer.")
		return 1
	}

	minKbps := 500
	if cfg.width >= 1920 || cfg.height >= 1920 {
		minKbps = 1000
	}
	if minKbps > cfg.bitrateKbps {
		minKbps = cfg.bitrateKbps
	}
	// Give congestion control time to measure the link before sending at the ceiling.
	tunedOffer := injectH264BitrateHints(localDesc.SDP, minKbps, min(3000, cfg.bitrateKbps), cfg.bitrateKbps)
	out.send(map[string]any{"type": "offer", "sdp": tunedOffer})

	// Stdin command reader (expects answer, then optional stop / EOF).
	answerCh := make(chan string, 1)
	go func() {
		scanner := bufio.NewScanner(stdin)
		scanner.Buffer(make([]byte, 64*1024), 1024*1024)
		for scanner.Scan() {
			var msg stdinMsg
			if err := json.Unmarshal(scanner.Bytes(), &msg); err != nil {
				continue
			}
			switch msg.Type {
			case "answer":
				if msg.SDP != "" {
					select {
					case answerCh <- msg.SDP:
					default:
					}
				}
			case "stop":
				requestStop()
				return
			}
		}
		requestStop()
	}()

	select {
	case answerSDP := <-answerCh:
		if err := pc.SetRemoteDescription(webrtc.SessionDescription{
			Type: webrtc.SDPTypeAnswer,
			SDP:  answerSDP,
		}); err != nil {
			cleanupMedia()
			out.sendErr("WebRTC SetRemoteDescription failed: " + err.Error())
			return 1
		}
	case <-stopCh:
		cleanupMedia()
		return 0
	case <-sigCh:
		cleanupMedia()
		return 0
	}

	// Periodic telemetry emitter (1 Hz).
	startedAt := time.Now()
	statsTicker := time.NewTicker(1 * time.Second)
	defer statsTicker.Stop()
	var prevFrames int64
	var prevBytes int64

	prevTime := startedAt

loop:
	for {
		select {
		case <-stopCh:
			break loop
		case <-sigCh:
			break loop
		case now := <-statsTicker.C:
			dt := now.Sub(prevTime).Seconds()
			if dt <= 0 {
				dt = 1
			}
			vf := stats.videoFrames.Load()
			vb := stats.videoBytes.Load()
			lost := stats.packetsLost.Load()

			fps := float64(vf-prevFrames) / dt
			kbps := float64(vb-prevBytes) * 8.0 / dt / 1000.0
			prevFrames = vf
			prevBytes = vb

			prevTime = now

			var previewDrops, vcamDrops int64
			var vcamFailed bool
			previewMu.Lock()
			if previewPipe != nil {
				previewDrops = previewPipe.dropped.Load()
				vcamDrops = previewPipe.vcamDropped.Load()
				vcamFailed = previewPipe.vcamFailed.Load()
			}
			previewMu.Unlock()
			out.send(map[string]any{
				"type":            "stats",
				"transport":       "webrtc",
				"codec_video":     codecName.Load().(string),
				"fps":             float64(int(fps*10+0.5)) / 10.0,
				"bitrate_kbps":    int(kbps + 0.5),
				"video_frames":    vf,
				"audio_frames":    stats.audioFrames.Load(),
				"dropped":         stats.dropped.Load(),
				"preview_dropped": previewDrops,
				"vcam_dropped":    vcamDrops,
				"vcam_failed":     vcamFailed,
				"nacks":           stats.nacks.Load(),
				"plis":            stats.plis.Load(),
				"packets_lost":    lost,
			})
		}
	}

	_ = pc.Close()
	waitDone := make(chan struct{})
	go func() {
		wg.Wait()
		close(waitDone)
	}()
	select {
	case <-waitDone:
	case <-time.After(1500 * time.Millisecond):
	}
	cleanupMedia()

	fv := stats.firstVideoNs.Load()
	lv := stats.lastVideoNs.Load()
	fa := stats.firstAudioNs.Load()
	avOffsetMs := int64(0)
	if fv > 0 && fa > 0 {
		avOffsetMs = (fa - fv) / 1e6
	}
	vms, vok := videoClock.startMillis(90000)
	ams, aok := audioClock.startMillis(48000)
	if vok && aok && ams-vms >= -3000 && ams-vms <= 3000 {
		avOffsetMs = ams - vms
	}
	vf := stats.videoFrames.Load()
	// Measure effective FPS strictly across actual video arrival span (first->last frame)
	// so ICE/startup delay never stretches video duration past audio duration.
	effectiveFPS := float64(cfg.fps)
	videoSpanSec := 0.0
	if fv > 0 && lv > fv {
		videoSpanSec = float64(lv-fv) / 1e9
	}
	if vf >= 10 && videoSpanSec >= 0.5 {
		cand := float64(vf-1) / videoSpanSec
		if cand >= 1.0 && cand <= 120.0 {
			effectiveFPS = float64(int(cand*100+0.5)) / 100.0
		}
	}

	if v := failedMsg.Load(); v != nil {
		out.sendErr(v.(string))
		return 1
	}

	out.send(map[string]any{
		"type":           "done",
		"transport":      "webrtc",
		"codec_video":    codecName.Load().(string),
		"video_frames":   vf,
		"audio_frames":   stats.audioFrames.Load(),
		"video_bytes":    stats.videoBytes.Load(),
		"opus_bytes":     stats.opusBytes.Load(),
		"av_offset_ms":   avOffsetMs,
		"effective_fps":  effectiveFPS,
		"video_duration": float64(videoTicks.Load())/90000 + 1/float64(cfg.fps),
		"dropped":        stats.dropped.Load(),
		"nacks":          stats.nacks.Load(),
		"plis":           stats.plis.Load(),
		"packets_lost":   stats.packetsLost.Load(),
	})
	return 0
}

func main() {
	var cfg config
	flag.StringVar(&cfg.mode, "mode", "preview", "preview or record")
	flag.IntVar(&cfg.width, "width", 1920, "video width")
	flag.IntVar(&cfg.height, "height", 1080, "video height")
	flag.IntVar(&cfg.fps, "fps", 30, "video fps")
	flag.IntVar(&cfg.bitrateKbps, "bitrate-kbps", 8000, "target video bitrate in kbps")
	flag.BoolVar(&cfg.audio, "audio", false, "receive opus audio track")
	flag.StringVar(&cfg.sessionDir, "session-dir", "", "shared memory preview dir")
	flag.StringVar(&cfg.view, "view", "embedded", "embedded or separate")
	flag.StringVar(&cfg.monitor, "monitor", "off", "off, meter, or listen")
	flag.StringVar(&cfg.h264Out, "h264-out", "", "video output (.ts for timestamped MPEG-TS, otherwise raw Annex B)")
	flag.StringVar(&cfg.opusOut, "opus-out", "", "path to write Ogg Opus stream")
	flag.StringVar(&cfg.v4l2Dev, "v4l2-dev", "", "optional v4l2loopback device path (e.g. /dev/video2)")
	flag.StringVar(&cfg.vdevDir, "vdev-dir", "", "optional virtual devices hub dir")
	flag.StringVar(&cfg.hwaccel, "hwaccel", "auto", "auto, vaapi, or none")
	flag.IntVar(&cfg.gatherTimeoutMs, "gather-timeout-ms", 2000, "ICE gather timeout ms")
	flag.IntVar(&cfg.icePortMin, "ice-port-min", 0, "optional min UDP port")
	flag.IntVar(&cfg.icePortMax, "ice-port-max", 0, "optional max UDP port")
	flag.BoolVar(&cfg.includeLoopback, "include-loopback", false, "include 127.0.0.1 ICE candidates")
	flag.Parse()

	out := newEmitter(os.Stdout)
	if cfg.mode != "preview" && cfg.mode != "record" {
		out.sendErr("Invalid mode.")
		os.Exit(1)
	}
	if cfg.width <= 0 || cfg.height <= 0 || cfg.fps <= 0 {
		out.sendErr("Invalid video dimensions or fps.")
		os.Exit(1)
	}
	if cfg.view != "embedded" && cfg.view != "separate" {
		out.sendErr("Invalid view mode.")
		os.Exit(1)
	}
	if cfg.monitor != "off" && cfg.monitor != "meter" && cfg.monitor != "listen" {
		out.sendErr("Invalid monitor mode.")
		os.Exit(1)
	}

	sigCh := make(chan os.Signal, 2)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	exitCode := runReceiver(cfg, os.Stdin, out, sigCh)
	if exitCode != 0 {
		os.Exit(exitCode)
	}
	_ = fmt.Sprintf("")
}
