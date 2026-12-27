package main

import (
	"bytes"
	"encoding/json"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/pion/rtp"
	"github.com/pion/webrtc/v4"
	"github.com/pion/webrtc/v4/pkg/media"
)

func generateTestH264(t *testing.T, path string, w, h, fps, seconds int) {
	t.Helper()
	cmd := exec.Command(
		"ffmpeg", "-nostdin", "-loglevel", "error", "-y",
		"-f", "lavfi", "-i", "testsrc=size="+itoa(w)+"x"+itoa(h)+":rate="+itoa(fps),
		"-t", itoa(seconds),
		"-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency",
		"-profile:v", "baseline", "-pix_fmt", "yuv420p",
		"-g", itoa(fps),
		"-f", "h264", path,
	)
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("ffmpeg generate H264 failed: %v\n%s", err, string(out))
	}
}

func splitAccessUnits(stream []byte) [][]byte {
	nals := splitAnnexBNals(stream)
	var aus [][]byte
	var cur []byte
	for _, nal := range nals {
		if len(nal) == 0 {
			continue
		}
		nalType := nal[0] & 0x1F
		// Start a new access unit on SPS or non-IDR/IDR slice if we already have slice data.
		if (nalType == 7 || nalType == 1 || nalType == 5) && len(cur) > 0 && isH264KeyframeOrSlice(cur) {
			if nalType == 7 || nalType == 5 || nalType == 1 {
				aus = append(aus, cur)
				cur = nil
			}
		}
		cur = append(cur, 0, 0, 0, 1)
		cur = append(cur, nal...)
	}
	if len(cur) > 0 {
		aus = append(aus, cur)
	}
	return aus
}

func isH264KeyframeOrSlice(au []byte) bool {
	for _, nal := range splitAnnexBNals(au) {
		if len(nal) == 0 {
			continue
		}
		nt := nal[0] & 0x1F
		if nt == 1 || nt == 5 {
			return true
		}
	}
	return false
}

func TestLoopbackWebRTCRecordAndPreview(t *testing.T) {
	t.Run("H264", func(t *testing.T) { testLoopback(t, false) })
	t.Run("M56_HEVC", func(t *testing.T) { testLoopback(t, true) })
}

func testLoopback(t *testing.T, hevc bool) {
	if _, err := exec.LookPath("ffmpeg"); err != nil {
		t.Skip("ffmpeg not installed")
	}

	tmp := t.TempDir()
	var aus [][]byte
	codec := webrtc.RTPCodecCapability{
		MimeType: webrtc.MimeTypeH264, ClockRate: 90000,
		SDPFmtpLine: "level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42e01f",
	}
	videoOut := filepath.Join(tmp, "video.ts")
	if hevc {
		codec.MimeType = webrtc.MimeTypeH265
		codec.SDPFmtpLine = "level-id=150;profile-id=1;tier-flag=0;tx-mode=SRST"
		raw, err := exec.Command("ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=320x240:rate=30",
			"-frames:v", "60", "-c:v", "libx265", "-preset", "ultrafast", "-tune", "zerolatency",
			"-x265-params", "log-level=error:keyint=30:repeat-headers=1:aud=1:pools=2", "-f", "hevc", "-").Output()
		if err != nil {
			t.Fatal(err)
		}
		var au []byte
		for _, nal := range splitAnnexBNals(raw) {
			if hevcNalType(nal) == 35 && len(au) > 0 {
				aus = append(aus, au)
				au = nil
			}
			au = append(au, startCode4...)
			au = append(au, nal...)
		}
		aus = append(aus, au)
		if len(aus) != 60 {
			t.Fatalf("HEVC frames: %d", len(aus))
		}
	} else {
		src := filepath.Join(tmp, "src.h264")
		generateTestH264(t, src, 320, 240, 30, 2)
		raw, err := os.ReadFile(src)
		if err != nil {
			t.Fatal(err)
		}
		aus = splitAccessUnits(raw)
	}
	sessionDir := filepath.Join(tmp, "shm")
	if err := os.MkdirAll(sessionDir, 0o700); err != nil {
		t.Fatal(err)
	}

	cfg := config{
		mode:            "record",
		width:           320,
		height:          240,
		fps:             30,
		bitrateKbps:     2000,
		audio:           false,
		sessionDir:      sessionDir,
		view:            "embedded",
		monitor:         "off",
		h264Out:         videoOut,
		hwaccel:         "none",
		gatherTimeoutMs: 1500,
		includeLoopback: true,
	}

	inR, inW := io.Pipe()
	var stdoutMu sync.Mutex
	var stdoutBuf bytes.Buffer
	outR, outW := io.Pipe()
	emitter := newEmitter(outW)
	sigCh := make(chan os.Signal, 1)

	exitCh := make(chan int, 1)
	go func() {
		code := runReceiver(cfg, inR, emitter, sigCh)
		_ = outW.Close()
		exitCh <- code
	}()

	dec := json.NewDecoder(outR)
	offerCh := make(chan string, 1)
	readyCh := make(chan struct{}, 1)
	doneCh := make(chan map[string]any, 1)
	errCh := make(chan string, 1)

	go func() {
		for {
			var msg map[string]any
			if err := dec.Decode(&msg); err != nil {
				return
			}
			raw, _ := json.Marshal(msg)
			stdoutMu.Lock()
			stdoutBuf.Write(raw)
			stdoutBuf.WriteByte('\n')
			stdoutMu.Unlock()
			switch msg["type"] {
			case "offer":
				if s, ok := msg["sdp"].(string); ok {
					select {
					case offerCh <- s:
					default:
					}
				}
			case "ready":
				select {
				case readyCh <- struct{}{}:
				default:
				}
			case "done":
				select {
				case doneCh <- msg:
				default:
				}
			case "error":
				select {
				case errCh <- msg["message"].(string):
				default:
				}
			}
		}
	}()

	getStdout := func() string {
		stdoutMu.Lock()
		defer stdoutMu.Unlock()
		return stdoutBuf.String()
	}

	var offerSDP string
	select {
	case offerSDP = <-offerCh:
	case <-time.After(5 * time.Second):
		t.Fatalf("did not receive WebRTC offer; stdout=%s", getStdout())
	}
	if !strings.Contains(offerSDP, "x-google-start-bitrate=") {
		t.Fatalf("offer SDP missing bitrate hints:\n%s", offerSDP)
	}

	// Build matching loopback Pion sender.
	m := &webrtc.MediaEngine{}
	if err := m.RegisterCodec(webrtc.RTPCodecParameters{
		RTPCodecCapability: codec,
		PayloadType:        106,
	}, webrtc.RTPCodecTypeVideo); err != nil {
		t.Fatal(err)
	}
	se := webrtc.SettingEngine{}
	se.SetNetworkTypes([]webrtc.NetworkType{webrtc.NetworkTypeUDP4})
	se.SetIncludeLoopbackCandidate(true)
	senderAPI := webrtc.NewAPI(webrtc.WithMediaEngine(m), webrtc.WithSettingEngine(se))
	senderPC, err := senderAPI.NewPeerConnection(webrtc.Configuration{})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = senderPC.Close() }()

	var track webrtc.TrackLocal
	if hevc {
		track, err = webrtc.NewTrackLocalStaticRTP(codec, "video", "phonecam-test")
	} else {
		track, err = webrtc.NewTrackLocalStaticSample(codec, "video", "phonecam-test")
	}
	if err != nil {
		t.Fatal(err)
	}
	if _, err := senderPC.AddTrack(track); err != nil {
		t.Fatal(err)
	}
	if err := senderPC.SetRemoteDescription(webrtc.SessionDescription{
		Type: webrtc.SDPTypeOffer,
		SDP:  offerSDP,
	}); err != nil {
		t.Fatal(err)
	}
	answer, err := senderPC.CreateAnswer(nil)
	if err != nil {
		t.Fatal(err)
	}
	gatherDone := webrtc.GatheringCompletePromise(senderPC)
	if err := senderPC.SetLocalDescription(answer); err != nil {
		t.Fatal(err)
	}
	select {
	case <-gatherDone:
	case <-time.After(2 * time.Second):
	}

	ansJSON, _ := json.Marshal(map[string]any{
		"type": "answer",
		"sdp":  senderPC.LocalDescription().SDP,
	})
	if _, err := inW.Write(append(ansJSON, '\n')); err != nil {
		t.Fatal(err)
	}

	// ICE alone can connect before SRTP is writable and lose the first IDR.
	deadline := time.Now().Add(5 * time.Second)
	for senderPC.ConnectionState() != webrtc.PeerConnectionStateConnected {
		if time.Now().After(deadline) {
			t.Fatalf("sender did not connect; stdout=%s", getStdout())
		}
		time.Sleep(10 * time.Millisecond)
	}

	// Send full 2s clip (60 frames incl. 2 IDR keyframes) so ffmpeg pipe flushes cleanly.
	seq := uint16(100)
	for i, au := range aus {
		if hevc {
			// Mimic the M56 packetizer. Lose one packet in frame 15, then
			// require the receiver to wait for frame 30 (the next IRAP).
			flag := byte(2)
			if isHevcKeyframe(au) {
				flag |= 1
			}
			for len(au) > 0 {
				n := min(700, len(au))
				pkt := &rtp.Packet{Header: rtp.Header{Version: 2, Timestamp: uint32(i * 3000), SequenceNumber: seq, Marker: n == len(au)}, Payload: append([]byte{flag}, au[:n]...)}
				if i != 15 || flag&2 == 0 {
					if err := track.(*webrtc.TrackLocalStaticRTP).WriteRTP(pkt); err != nil {
						t.Fatal(err)
					}
				}
				seq++
				flag &= 1
				au = au[n:]
			}
		} else if err := track.(*webrtc.TrackLocalStaticSample).WriteSample(media.Sample{Data: au, Duration: 33 * time.Millisecond}); err != nil {
			t.Fatal(err)
		}
		time.Sleep(25 * time.Millisecond)
	}
	time.Sleep(500 * time.Millisecond)

	_, _ = inW.Write([]byte("{\"type\":\"stop\"}\n"))
	_ = inW.Close()

	select {
	case code := <-exitCh:
		if code != 0 {
			t.Fatalf("receiver exited with %d; stdout=%s", code, getStdout())
		}
	case <-time.After(8 * time.Second):
		t.Fatalf("receiver did not exit cleanly")
	}

	select {
	case msg := <-errCh:
		t.Fatalf("receiver error: %s", msg)
	default:
	}

	info, err := os.Stat(videoOut)
	if err != nil || info.Size() == 0 {
		t.Fatalf("expected non-empty recorded video, err=%v stdout=%s", err, getStdout())
	}
	if hevc {
		result, err := exec.Command("ffprobe", "-v", "error", "-count_frames", "-select_streams", "v:0", "-show_entries", "stream=nb_read_frames,duration", "-of", "json", videoOut).Output()
		if err != nil {
			t.Fatal(err)
		}
		var probe struct {
			Streams []struct {
				Frames   int     `json:"nb_read_frames,string"`
				Duration float64 `json:"duration,string"`
			}
		}
		if json.Unmarshal(result, &probe) != nil || len(probe.Streams) != 1 || probe.Streams[0].Frames != 45 || probe.Streams[0].Duration < 1.95 {
			t.Fatalf("expected 45 decodable frames spanning 2s, got %s", result)
		}
		if out, err := exec.Command("ffmpeg", "-nostdin", "-v", "error", "-xerror", "-i", videoOut, "-f", "null", "-").CombinedOutput(); err != nil || len(out) != 0 {
			t.Fatalf("decode failed: %s %v", out, err)
		}
	}
	frameInfo, err := os.Stat(filepath.Join(sessionDir, "frame"))
	if err != nil || frameInfo.Size() != 320*240*4 {
		t.Fatalf("expected 320x240 RGBA preview frame (%d bytes), rec_bytes=%d err=%v info=%v stdout=%s", 320*240*4, info.Size(), err, frameInfo, getStdout())
	}
	if _, err := os.Stat(filepath.Join(sessionDir, "frame_seq")); err != nil {
		t.Fatalf("expected frame_seq file, err=%v", err)
	}
}
