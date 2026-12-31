package main

import (
	"bytes"
	"strings"
	"testing"
)

func TestH264NormalizeCachesSpsPpsAndDropsLeadingPFrames(t *testing.T) {
	var st h264State

	// Leading P-frame before any IDR must be dropped.
	pFrame := []byte{0, 0, 0, 1, 0x41, 0x9A, 0x01, 0x02}
	if _, _, emit := st.normalize(pFrame); emit {
		t.Fatalf("expected leading P-frame to be dropped")
	}

	// SPS + PPS alone cache CSD without emitting before IDR.
	sps := []byte{0, 0, 0, 1, 0x67, 0x42, 0xE0, 0x1F}
	pps := []byte{0, 0, 0, 1, 0x68, 0xCE, 0x3C, 0x80}
	if _, _, emit := st.normalize(append(append([]byte(nil), sps...), pps...)); emit {
		t.Fatalf("expected CSD-only packet before first IDR not to emit")
	}

	// Bare IDR must have cached SPS + PPS prepended.
	idr := []byte{0, 0, 0, 1, 0x65, 0x88, 0x84}
	out, isKey, emit := st.normalize(idr)
	if !emit || !isKey {
		t.Fatalf("expected IDR to emit as keyframe (emit=%v key=%v)", emit, isKey)
	}
	want := append(append(append([]byte(nil), sps...), pps...), idr...)
	if !bytes.Equal(out, want) {
		t.Fatalf("IDR missing prepended SPS/PPS: got %x want %x", out, want)
	}

	// Subsequent P-frame must emit unchanged as non-keyframe.
	outP, isKeyP, emitP := st.normalize(pFrame)
	if !emitP || isKeyP || !bytes.Equal(outP, pFrame) {
		t.Fatalf("unexpected P-frame result: emit=%v key=%v out=%x", emitP, isKeyP, outP)
	}
}

func TestEnsureAnnexBConvertsAvcc(t *testing.T) {
	avcc := []byte{
		0, 0, 0, 3, 0x67, 0x42, 0xE0,
		0, 0, 0, 2, 0x68, 0xCE,
	}
	got := ensureAnnexB(avcc)
	want := []byte{0, 0, 0, 1, 0x67, 0x42, 0xE0, 0, 0, 0, 1, 0x68, 0xCE}
	if !bytes.Equal(got, want) {
		t.Fatalf("got %x want %x", got, want)
	}
}

func TestInjectH264BitrateHints(t *testing.T) {
	sdp := strings.Join([]string{
		"v=0",
		"m=video 9 UDP/TLS/RTP/SAVPF 102 96",
		"a=rtpmap:102 H264/90000",
		"a=fmtp:102 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42e01f",
		"a=rtpmap:96 VP8/90000",
		"a=fmtp:96 max-fs=12288",
		"",
	}, "\r\n")
	out := injectH264BitrateHints(sdp, 500, 4000, 8000)
	if !strings.Contains(out, "a=fmtp:102 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42e01f;x-google-min-bitrate=500;x-google-start-bitrate=4000;x-google-max-bitrate=8000") {
		t.Fatalf("missing bitrate hints on H264 fmtp:\n%s", out)
	}
	if !strings.Contains(out, "b=AS:8128") {
		t.Fatalf("missing b=AS cap in video section:\n%s", out)
	}
	if strings.Contains(out, "a=fmtp:96 max-fs=12288;x-google") {
		t.Fatalf("should not modify non-H264 fmtp:\n%s", out)
	}
}

func TestHevcNormalizeAndBitrateHints(t *testing.T) {
	var st hevcState
	pFrame := []byte{0, 0, 0, 1, 0x02, 0x01, 0xAA}
	if _, _, emit := st.normalize(pFrame); emit {
		t.Fatalf("expected leading HEVC P-frame to be dropped")
	}

	vps := []byte{0, 0, 0, 1, 0x40, 0x01, 0x0C}
	sps := []byte{0, 0, 0, 1, 0x42, 0x01, 0x01}
	pps := []byte{0, 0, 0, 1, 0x44, 0x01, 0xC0}
	csd := append(append(append([]byte(nil), vps...), sps...), pps...)
	if _, _, emit := st.normalize(csd); emit {
		t.Fatalf("expected CSD-only packet before first IRAP not to emit")
	}

	idr := []byte{0, 0, 0, 1, 0x26, 0x01, 0x88}
	out, isKey, emit := st.normalize(idr)
	if !emit || !isKey {
		t.Fatalf("expected HEVC IRAP to emit as keyframe (emit=%v key=%v)", emit, isKey)
	}
	want := append(append([]byte(nil), csd...), idr...)
	if !bytes.Equal(out, want) {
		t.Fatalf("HEVC IDR missing prepended VPS/SPS/PPS: got %x want %x", out, want)
	}
	if _, _, emit := st.normalize(csd); emit {
		t.Fatal("codec headers alone must not count as a picture")
	}

	sdp := strings.Join([]string{
		"v=0",
		"m=video 9 UDP/TLS/RTP/SAVPF 96 102",
		"a=rtpmap:96 H265/90000",
		"a=fmtp:96 level-id=120;profile-id=1;tier-flag=0;tx-mode=SRST",
		"a=rtpmap:102 H264/90000",
		"a=fmtp:102 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42e01f",
		"",
	}, "\r\n")
	tuned := injectH264BitrateHints(sdp, 1000, 8000, 8000)
	if !strings.Contains(tuned, "a=fmtp:96 level-id=120;profile-id=1;tier-flag=0;tx-mode=SRST;x-google-min-bitrate=1000;x-google-start-bitrate=8000;x-google-max-bitrate=8000") {
		t.Fatalf("missing bitrate hints on H265 fmtp:\n%s", tuned)
	}
}

func TestV4L2ArgsValidation(t *testing.T) {
	if !validV4L2Device("/dev/video2") || !validV4L2Device("/dev/video10") {
		t.Fatalf("expected valid /dev/videoN paths")
	}
	if validV4L2Device("/dev/video") || validV4L2Device("/tmp/video2") || validV4L2Device("/dev/video2;id") {
		t.Fatalf("expected invalid v4l2 paths to be rejected")
	}
	previewArgs := buildPreviewFFmpegArgs("hevc", "none", 1920, 1080)
	if len(previewArgs) < 2 || previewArgs[len(previewArgs)-1] != "pipe:1" {
		t.Fatalf("unexpected preview-only args: %v", previewArgs)
	}
	for _, a := range previewArgs {
		if a == "v4l2" {
			t.Fatalf("preview args must not couple v4l2 output: %v", previewArgs)
		}
	}
	vcamArgs := buildV4L2FFmpegArgs("hevc", "none", 1920, 1080, "/dev/video2")
	if len(vcamArgs) < 5 || vcamArgs[len(vcamArgs)-1] != "/dev/video2" || vcamArgs[len(vcamArgs)-4] != "v4l2" || vcamArgs[len(vcamArgs)-2] != "yuyv422" {
		t.Fatalf("unexpected v4l2 args: %v", vcamArgs)
	}
	if !validVdevDir("/dev/shm/phonecam-vdev-abc123") || validVdevDir("/tmp/bad") || validVdevDir("/dev/shm/phonecam-vdev-../x") {
		t.Fatalf("unexpected validVdevDir validation result")
	}
	sockArgs := buildVcamSockFFmpegArgs("hevc", "none", 1920, 1080)
	if len(sockArgs) < 3 || sockArgs[len(sockArgs)-1] != "pipe:1" || sockArgs[len(sockArgs)-2] != "yuyv422" {
		t.Fatalf("unexpected vcam sock args: %v", sockArgs)
	}
}
