package main

import (
	"context"
	"io"
	"sync/atomic"

	"github.com/asticode/go-astits"
	"github.com/pion/rtcp"
	"github.com/pion/rtp"
	"github.com/pion/rtp/codecs"
	"github.com/pion/webrtc/v4"
	"github.com/pion/webrtc/v4/pkg/media/samplebuilder"
)

// Keep the sender's 90 kHz timeline, including gaps while waiting for a keyframe.
// FFmpeg can stream-copy this intermediate to MP4 without guessing a constant FPS.
type videoRecording struct {
	mux     *astits.Muxer
	started bool
	last    uint32
	pts     int64
}

const videoPID = 256

func newVideoRecording(w io.Writer, hevc bool) (*videoRecording, error) {
	mux := astits.NewMuxer(context.Background(), w)
	typ := astits.StreamTypeH264Video
	if hevc {
		typ = astits.StreamTypeHEVCVideo
	}
	if err := mux.AddElementaryStream(astits.PMTElementaryStream{ElementaryPID: videoPID, StreamType: typ}); err != nil {
		return nil, err
	}
	mux.SetPCRPID(videoPID)
	return &videoRecording{mux: mux}, nil
}

func (r *videoRecording) write(data []byte, timestamp uint32, key bool) error {
	if r.started {
		// Unsigned subtraction handles RTP wraparound.
		r.pts += int64(timestamp - r.last)
	}
	r.started = true
	r.last = timestamp
	clock := &astits.ClockReference{Base: r.pts}
	_, err := r.mux.WriteData(&astits.MuxerData{
		PID:             videoPID,
		AdaptationField: &astits.PacketAdaptationField{RandomAccessIndicator: key, HasPCR: true, PCR: clock},
		PES: &astits.PESData{Data: data, Header: &astits.PESHeader{StreamID: 0xe0, OptionalHeader: &astits.PESOptionalHeader{
			MarkerBits: 2, PTSDTSIndicator: astits.PTSDTSIndicatorOnlyPTS, PTS: clock,
		}}},
	})
	return err
}

// A sender report maps one track's RTP clock onto the phone's common NTP
// clock. Use the first report so long recordings can cross RTP wraparound.
type trackClock struct {
	first  atomic.Uint64
	report atomic.Pointer[rtcp.SenderReport]
}

func (c *trackClock) readReports(receiver *webrtc.RTPReceiver, ssrc uint32) {
	for {
		packets, _, err := receiver.ReadRTCP()
		if err != nil {
			return
		}
		for _, pkt := range packets {
			if sr, ok := pkt.(*rtcp.SenderReport); ok && sr.SSRC == ssrc && sr.NTPTime != 0 {
				c.report.CompareAndSwap(nil, sr)
			}
		}
	}
}

func (c *trackClock) startMillis(rate int64) (int64, bool) {
	sr, first := c.report.Load(), c.first.Load()
	if sr == nil || first == 0 {
		return 0, false
	}
	delta := int32(uint32(first-1) - sr.RTPTime)
	ms := int64(sr.NTPTime>>32)*1000 + (int64(uint32(sr.NTPTime)) * 1000 >> 32)
	return ms + int64(delta)*1000/rate, true
}

// OggWriter advances its clock by decoded samples, ignoring RTP timestamps.
// Reorder short bursts and insert 20 ms Opus silence across any missing audio gap
// so dropped packets or encoder stalls cannot collapse the audio timeline.
type opusReceiver struct {
	sb           *samplebuilder.SampleBuilder
	started      bool
	last         uint32
	silenceCount int64
}

func newOpusReceiver() *opusReceiver {
	return &opusReceiver{sb: samplebuilder.New(6, &codecs.OpusPacket{}, 48000)}
}

func (a *opusReceiver) push(pkt *rtp.Packet, write func(*rtp.Packet) error) error {
	if pkt == nil {
		a.sb.Flush()
	} else {
		a.sb.Push(pkt)
	}
	for {
		s := a.sb.Pop()
		if s == nil {
			return nil
		}
		if a.started {
			delta := int32(s.PacketTimestamp - a.last)
			if delta <= 0 {
				continue
			}
			// Fill any gap >= 2 Opus frames (40 ms) up to 30 s, regardless of alignment.
			if delta >= 1920 && delta <= 48000*30 {
				for gap := int32(960); gap <= delta-960; gap += 960 {
					if err := write(&rtp.Packet{Payload: []byte{0xf8, 0xff, 0xfe}}); err != nil {
						return err
					}
					a.silenceCount++
				}
			}
		}
		a.last = s.PacketTimestamp
		a.started = true
		if err := write(&rtp.Packet{Header: rtp.Header{Timestamp: a.last}, Payload: s.Data}); err != nil {
			return err
		}
	}
}
