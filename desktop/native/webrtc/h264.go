package main

import (
	"bytes"
	"encoding/binary"
	"strings"
)

// h264State caches SPS/PPS NAL units from Annex-B samples so every IDR keyframe
// emitted to downstream decoders or muxers is self-contained even after packet loss.
type h264State struct {
	sps             []byte
	pps             []byte
	hasSeenKeyframe bool
}

// isAnnexBStart returns start code length (3 or 4) at idx, or 0.
func annexBStartLen(buf []byte, idx int) int {
	if idx+3 < len(buf) && buf[idx] == 0 && buf[idx+1] == 0 && buf[idx+2] == 0 && buf[idx+3] == 1 {
		return 4
	}
	if idx+2 < len(buf) && buf[idx] == 0 && buf[idx+1] == 0 && buf[idx+2] == 1 {
		return 3
	}
	return 0
}

// splitAnnexBNals splits an Annex-B byte slice into individual NAL payloads (without start codes).
func splitAnnexBNals(buf []byte) [][]byte {
	var nals [][]byte
	i := 0
	nalStart := -1
	for i < len(buf) {
		sl := annexBStartLen(buf, i)
		if sl > 0 {
			if nalStart >= 0 && i > nalStart {
				nals = append(nals, buf[nalStart:i])
			}
			i += sl
			nalStart = i
			continue
		}
		i++
	}
	if nalStart >= 0 && nalStart < len(buf) {
		nals = append(nals, buf[nalStart:])
	}
	return nals
}

var startCode4 = []byte{0, 0, 0, 1}

// ensureAnnexB converts AVCC length-prefixed samples to Annex-B if needed.
func ensureAnnexB(buf []byte) []byte {
	if len(buf) == 0 {
		return nil
	}
	if annexBStartLen(buf, 0) > 0 {
		return buf
	}
	// Try 4-byte length-prefixed AVCC fallback.
	if len(buf) >= 5 {
		var out bytes.Buffer
		pos := 0
		valid := true
		for pos < len(buf) {
			if pos+4 > len(buf) {
				valid = false
				break
			}
			n := int(binary.BigEndian.Uint32(buf[pos : pos+4]))
			pos += 4
			if n <= 0 || pos+n > len(buf) {
				valid = false
				break
			}
			out.Write(startCode4)
			out.Write(buf[pos : pos+n])
			pos += n
		}
		if valid && out.Len() > 0 {
			return out.Bytes()
		}
	}
	// Single raw NAL unit without start code.
	out := make([]byte, 4+len(buf))
	copy(out, startCode4)
	copy(out[4:], buf)
	return out
}

// isH264Keyframe returns true if Annex-B data contains an IDR slice (5) or SPS (7).
func isH264Keyframe(buf []byte) bool {
	for _, nal := range splitAnnexBNals(buf) {
		if len(nal) == 0 {
			continue
		}
		nalType := nal[0] & 0x1F
		if nalType == 5 || nalType == 7 {
			return true
		}
	}
	return false
}

// normalize processes an H.264 access unit, caches SPS/PPS, ensures IDR frames
// are preceded by SPS/PPS, and drops leading P-frames until the first keyframe.
// Returns (normalizedBytes, isKeyframe, emit).
func (s *h264State) normalize(raw []byte) ([]byte, bool, bool) {
	annex := ensureAnnexB(raw)
	if len(annex) == 0 {
		return nil, false, false
	}
	nals := splitAnnexBNals(annex)
	if len(nals) == 0 {
		return nil, false, false
	}

	hasSps := false
	hasPps := false
	hasIdr := false
	for _, nal := range nals {
		if len(nal) == 0 {
			continue
		}
		switch nal[0] & 0x1F {
		case 7:
			s.sps = append([]byte(nil), nal...)
			hasSps = true
		case 8:
			s.pps = append([]byte(nil), nal...)
			hasPps = true
		case 5:
			hasIdr = true
		}
	}

	if hasIdr {
		s.hasSeenKeyframe = true
	}
	if !s.hasSeenKeyframe {
		return nil, false, false
	}

	if hasIdr && (!hasSps || !hasPps) && len(s.sps) > 0 && len(s.pps) > 0 {
		var out bytes.Buffer
		out.Grow(8 + len(s.sps) + len(s.pps) + len(annex))
		if !hasSps {
			out.Write(startCode4)
			out.Write(s.sps)
		}
		if !hasPps {
			out.Write(startCode4)
			out.Write(s.pps)
		}
		out.Write(annex)
		return out.Bytes(), true, true
	}
	return annex, hasIdr || hasSps, true
}

// hevcState caches VPS/SPS/PPS NAL units from Annex-B H.265/HEVC samples so every
// IRAP keyframe (NAL types 16..21) emitted downstream is self-contained.
type hevcState struct {
	vps             []byte
	sps             []byte
	pps             []byte
	hasSeenKeyframe bool
}

func hevcNalType(nal []byte) byte {
	return (nal[0] >> 1) & 0x3F
}

func isHevcKeyframe(buf []byte) bool {
	for _, nal := range splitAnnexBNals(buf) {
		if len(nal) == 0 {
			continue
		}
		nt := hevcNalType(nal)
		if (nt >= 16 && nt <= 21) || nt == 32 {
			return true
		}
	}
	return false
}

func (s *hevcState) normalize(raw []byte) ([]byte, bool, bool) {
	annex := ensureAnnexB(raw)
	if len(annex) == 0 {
		return nil, false, false
	}
	nals := splitAnnexBNals(annex)
	if len(nals) == 0 {
		return nil, false, false
	}

	hasVps := false
	hasSps := false
	hasPps := false
	hasIrap := false
	hasSlice := false
	for _, nal := range nals {
		if len(nal) == 0 {
			continue
		}
		if hevcNalType(nal) <= 31 {
			hasSlice = true
		}
		switch hevcNalType(nal) {
		case 32:
			s.vps = append([]byte(nil), nal...)
			hasVps = true
		case 33:
			s.sps = append([]byte(nil), nal...)
			hasSps = true
		case 34:
			s.pps = append([]byte(nil), nal...)
			hasPps = true
		case 16, 17, 18, 19, 20, 21:
			hasIrap = true
		}
	}

	// Standalone codec configuration updates the cache, never the MP4 frame count.
	if !hasSlice {
		return nil, false, false
	}
	if hasIrap {
		s.hasSeenKeyframe = true
	}
	if !s.hasSeenKeyframe {
		return nil, false, false
	}

	if hasIrap && (!hasVps || !hasSps || !hasPps) && len(s.vps) > 0 && len(s.sps) > 0 && len(s.pps) > 0 {
		var out bytes.Buffer
		out.Grow(12 + len(s.vps) + len(s.sps) + len(s.pps) + len(annex))
		if !hasVps {
			out.Write(startCode4)
			out.Write(s.vps)
		}
		if !hasSps {
			out.Write(startCode4)
			out.Write(s.sps)
		}
		if !hasPps {
			out.Write(startCode4)
			out.Write(s.pps)
		}
		out.Write(annex)
		return out.Bytes(), true, true
	}
	return annex, hasIrap, true
}

// injectH264BitrateHints appends WebRTC GCC start/min/max bitrate parameters
// to H.265 and H.264 fmtp lines inside an SDP offer so the sender starts crisp immediately.
func injectH264BitrateHints(sdp string, minKbps, startKbps, maxKbps int) string {
	if maxKbps <= 0 {
		return sdp
	}
	if minKbps <= 0 || minKbps > maxKbps {
		minKbps = maxKbps / 4
		if minKbps < 300 {
			minKbps = 300
		}
		if minKbps > maxKbps {
			minKbps = maxKbps
		}
	}
	if startKbps <= 0 || startKbps > maxKbps {
		startKbps = maxKbps
	}
	if startKbps < minKbps {
		startKbps = minKbps
	}

	eol := "\r\n"
	if !strings.Contains(sdp, "\r\n") {
		eol = "\n"
	}
	lines := strings.Split(sdp, eol)
	h264Pts := make(map[string]bool)
	for _, line := range lines {
		if strings.HasPrefix(line, "a=rtpmap:") {
			upper := strings.ToUpper(line)
			if strings.Contains(upper, " H264/90000") || strings.Contains(upper, " H265/90000") || strings.Contains(upper, " HEVC/90000") {
				rest := strings.TrimPrefix(line, "a=rtpmap:")
				if sp := strings.IndexByte(rest, ' '); sp > 0 {
					h264Pts[rest[:sp]] = true
				}
			}
		}
	}
	if len(h264Pts) == 0 {
		return sdp
	}

	hint := strings.Join([]string{
		"x-google-min-bitrate=" + itoa(minKbps),
		"x-google-start-bitrate=" + itoa(startKbps),
		"x-google-max-bitrate=" + itoa(maxKbps),
	}, ";")

	for i, line := range lines {
		if !strings.HasPrefix(line, "a=fmtp:") {
			continue
		}
		rest := strings.TrimPrefix(line, "a=fmtp:")
		sp := strings.IndexByte(rest, ' ')
		if sp <= 0 {
			continue
		}
		pt := rest[:sp]
		if !h264Pts[pt] {
			continue
		}
		if strings.Contains(line, "x-google-max-bitrate=") {
			continue
		}
		params := rest[sp+1:]
		if params == "" {
			lines[i] = "a=fmtp:" + pt + " " + hint
		} else {
			lines[i] = "a=fmtp:" + pt + " " + params + ";" + hint
		}
	}

	// Also add b=AS:<kbps> on the video m-line so libwebrtc honors the requested ceiling
	// immediately instead of defaulting to a conservative ramp.
	asLine := "b=AS:" + itoa(maxKbps+128)
	out := make([]string, 0, len(lines)+1)
	inVideo := false
	addedAS := false
	for _, line := range lines {
		if strings.HasPrefix(line, "m=video ") {
			inVideo = true
			out = append(out, line)
			continue
		}
		if strings.HasPrefix(line, "m=") {
			inVideo = false
		}
		if inVideo && !addedAS && strings.HasPrefix(line, "b=AS:") {
			out = append(out, asLine)
			addedAS = true
			continue
		}
		if inVideo && !addedAS && strings.HasPrefix(line, "a=") {
			out = append(out, asLine)
			addedAS = true
		}
		out = append(out, line)
	}
	return strings.Join(out, eol)
}

func itoa(v int) string {
	if v == 0 {
		return "0"
	}
	neg := v < 0
	if neg {
		v = -v
	}
	var buf [20]byte
	i := len(buf)
	for v > 0 {
		i--
		buf[i] = byte('0' + v%10)
		v /= 10
	}
	if neg {
		i--
		buf[i] = '-'
	}
	return string(buf[i:])
}
