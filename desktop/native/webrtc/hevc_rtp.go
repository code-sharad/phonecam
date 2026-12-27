package main

import (
	"errors"

	"github.com/pion/rtp/codecs"
)

// Some Android libwebrtc builds negotiate H265 but use WebRTC's generic
// packetizer. In that mode each RTP packet carries a one-byte descriptor
// followed by part of an already Annex-B-formatted frame. Adding a NAL start
// code per fragment corrupts the slice and can create phantom frames.
type hevcDepacketizer struct {
	standard codecs.H265Depacketizer
	generic  bool
}

func newHEVCDepacketizer() *hevcDepacketizer { return &hevcDepacketizer{} }

func (d *hevcDepacketizer) IsPartitionHead(p []byte) bool {
	// SampleBuilder calls this on the first ordered packet of each frame.
	// A valid RFC 7798 NAL header cannot have a zero second byte (TID+1).
	if len(p) > 1 && (p[0] == 2 || p[0] == 3) && annexBStartLen(p, 1) > 0 {
		d.generic = true
		return true
	}
	return !d.generic && d.standard.IsPartitionHead(p)
}

func (*hevcDepacketizer) IsPartitionTail(marker bool, _ []byte) bool {
	// An RFC 7798 FU end bit ends one NAL, not necessarily the whole picture.
	return marker
}

func (d *hevcDepacketizer) Unmarshal(p []byte) ([]byte, error) {
	if !d.generic {
		return d.standard.Unmarshal(p)
	}
	if len(p) < 2 || p[0] > 3 {
		return nil, errors.New("invalid generic HEVC fragment")
	}
	return p[1:], nil
}
