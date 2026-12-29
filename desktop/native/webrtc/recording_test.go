package main

import (
	"bytes"
	"testing"

	"github.com/pion/rtcp"
	"github.com/pion/rtp"
)

func TestSenderClockWrap(t *testing.T) {
	var c trackClock
	c.first.Store(uint64(0xffffffff-44999) + 1)
	c.report.Store(&rtcp.SenderReport{NTPTime: 11 << 32, RTPTime: 45000})
	if ms, ok := c.startMillis(90000); !ok || ms != 10000 {
		t.Fatalf("expected 10s, got %d ms", ms)
	}
}

func TestVideoRecordingPreservesGapAndWrap(t *testing.T) {
	var out bytes.Buffer
	r, err := newVideoRecording(&out, true)
	if err != nil {
		t.Fatal(err)
	}
	for _, ts := range []uint32{0xffffffff - 2999, 0, 45000} {
		if err := r.write([]byte{0, 0, 0, 1, 0x28, 1, 0xaa}, ts, true); err != nil {
			t.Fatal(err)
		}
	}
	if r.pts != 48000 || out.Len() == 0 {
		t.Fatalf("expected 48000 ticks, got %d", r.pts)
	}
}

func TestOpusLossAndReordering(t *testing.T) {
	var got []byte
	a := newOpusReceiver()
	write := func(p *rtp.Packet) error { got = append(got, p.Payload[0]); return nil }
	for _, seq := range []uint16{1, 3, 2, 6, 7, 8, 9, 10, 11, 12} {
		p := &rtp.Packet{Header: rtp.Header{SequenceNumber: seq, Timestamp: uint32(seq) * 960}, Payload: []byte{byte(seq)}}
		if err := a.push(p, write); err != nil {
			t.Fatal(err)
		}
	}
	if err := a.push(nil, write); err != nil {
		t.Fatal(err)
	}
	want := []byte{1, 2, 3, 0xf8, 0xf8, 6, 7, 8, 9, 10, 11, 12}
	if !bytes.Equal(got, want) {
		t.Fatalf("audio timeline %x want %x", got, want)
	}
}

func TestOpusUnalignedAndDiscontinuityGapFilled(t *testing.T) {
	var got []byte
	a := newOpusReceiver()
	write := func(p *rtp.Packet) error { got = append(got, p.Payload[0]); return nil }
	// Sequential sequence numbers (no PrevDroppedPackets) with a non-multiple-of-960 jump (+3360 = 70 ms).
	seq := uint16(1)
	for _, ts := range []uint32{0, 960, 4320, 5280} {
		p := &rtp.Packet{Header: rtp.Header{SequenceNumber: seq, Timestamp: ts}, Payload: []byte{byte(seq)}}
		seq++
		if err := a.push(p, write); err != nil {
			t.Fatal(err)
		}
	}
	if err := a.push(nil, write); err != nil {
		t.Fatal(err)
	}
	// Expect 2 inserted 20 ms silence frames (40 ms) across the 70 ms jump (remaining 30 ms is the frame delta).
	want := []byte{1, 2, 0xf8, 0xf8, 3, 4}
	if !bytes.Equal(got, want) {
		t.Fatalf("unaligned gap timeline %x want %x", got, want)
	}
	if a.silenceCount != 2 {
		t.Fatalf("expected silenceCount=2, got %d", a.silenceCount)
	}
}
