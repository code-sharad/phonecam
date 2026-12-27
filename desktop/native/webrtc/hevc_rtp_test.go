package main

import (
	"bytes"
	"testing"

	"github.com/pion/rtp"
	"github.com/pion/webrtc/v4/pkg/media/samplebuilder"
)

// The M56 sends the entire Annex B access unit in WebRTC generic fragments.
// The low bits are first-fragment (2) and keyframe (1), repeated on each packet.
func TestHEVCGenericFragments(t *testing.T) {
	sb := samplebuilder.New(32, newHEVCDepacketizer(), 90000)
	push := func(seq uint16, ts uint32, end bool, payload ...byte) {
		sb.Push(&rtp.Packet{Header: rtp.Header{SequenceNumber: seq, Timestamp: ts, Marker: end}, Payload: payload})
	}
	push(1, 1000, false, 3, 0, 0, 0, 1, 0x40, 1, 12, 0, 0, 0, 1, 0x28, 1, 0xee)
	push(3, 1000, true, 1, 0xaa, 0xbb)
	push(2, 1000, false, 1, 0x80, 0x00)
	push(4, 4000, false, 2, 0, 0, 0, 1, 2, 1, 0xd0)
	push(5, 4000, true, 0, 0x43, 0x44)
	sb.Flush()
	for i, want := range [][]byte{
		{0, 0, 0, 1, 0x40, 1, 12, 0, 0, 0, 1, 0x28, 1, 0xee, 0x80, 0, 0xaa, 0xbb},
		{0, 0, 0, 1, 2, 1, 0xd0, 0x43, 0x44},
	} {
		got := sb.Pop()
		if got == nil || !bytes.Equal(got.Data, want) {
			t.Fatalf("frame %d: got %+v want %x", i, got, want)
		}
	}
	if sb.Pop() != nil {
		t.Fatal("extra frame")
	}
}

func TestHEVCStandardFragments(t *testing.T) {
	sb := samplebuilder.New(32, newHEVCDepacketizer(), 90000)
	for i, payload := range [][]byte{{0x62, 1, 0x94, 0xae}, {0x62, 1, 0x54, 0xb3}, {2, 1, 0x90}} {
		sb.Push(&rtp.Packet{Header: rtp.Header{SequenceNumber: uint16(i), Timestamp: 1000, Marker: i == 2}, Payload: payload})
	}
	sb.Flush()
	got := sb.Pop()
	want := []byte{0, 0, 0, 1, 0x28, 1, 0xae, 0xb3, 0, 0, 0, 1, 2, 1, 0x90}
	if got == nil || !bytes.Equal(got.Data, want) || sb.Pop() != nil {
		t.Fatalf("RFC 7798 frame: got %+v want %x", got, want)
	}
}
