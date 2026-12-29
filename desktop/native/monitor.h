// PhoneCam's Linux frame sink for scrcpy 5.2. The private runtime directory
// lives in RAM. A slow UI misses frames instead of blocking the recorder.
#include "trait/frame_sink.h"
#include <libswscale/swscale.h>

struct pc_monitor {
    struct sc_frame_sink sink;
    struct SwsContext *scale;
    uint64_t last_video;
    uint64_t last_audio;
    uint64_t frame_seq;
    uint8_t *rgba;
    float peak;
};

static bool
pc_open(struct sc_frame_sink *sink, const AVCodecContext *ctx,
        const struct sc_stream_session *session) {
    (void) session;
    struct pc_monitor *m = (struct pc_monitor *) sink;
    if (ctx->codec_type == AVMEDIA_TYPE_VIDEO) {
        // PhoneCam requests at most 1920x1080 from the camera; publish decoded
        // frames at their native size so the embedded preview stays sharp.
        m->rgba = av_malloc(1920 * 1080 * 4 + AV_INPUT_BUFFER_PADDING_SIZE);
        return m->rgba != NULL;
    }
    return true;
}

static void
pc_close(struct sc_frame_sink *sink) {
    struct pc_monitor *m = (struct pc_monitor *) sink;
    sws_freeContext(m->scale);
    m->scale = NULL;
    av_freep(&m->rgba);
}

static void
pc_publish(const char *name, const void *data, size_t len) {
    char path[512], staging[520];
    int n = snprintf(path, sizeof(path), "%s/%s", getenv("PHONECAM_SESSION"), name);
    if (n <= 0 || (size_t) n >= sizeof(path)) return;
    snprintf(staging, sizeof(staging), "%s.tmp", path);
    FILE *f = fopen(staging, "wb");
    if (!f) return;
    bool ok = fwrite(data, 1, len, f) == len;
    if (!fclose(f) && ok) rename(staging, path);
}

static enum sc_sink_result
pc_push(struct sc_frame_sink *sink, const AVFrame *frame) {
    struct pc_monitor *m = (struct pc_monitor *) sink;
    uint64_t now = SDL_GetTicks();
    if (frame->nb_samples) {
        // FFmpeg's native AAC decoder produces planar float audio.
        if (frame->format != AV_SAMPLE_FMT_FLTP) return SC_SINK_OK;
        for (int ch = 0; ch < frame->ch_layout.nb_channels; ++ch) {
            const float *pcm = (const float *) frame->extended_data[ch];
            for (int i = 0; i < frame->nb_samples; ++i) {
                float a = pcm[i] < 0 ? -pcm[i] : pcm[i];
                if (a > m->peak && a < 8) m->peak = a;
            }
        }
        if (now - m->last_audio >= 65) {
            char text[32];
            int n = snprintf(text, sizeof(text), "%u", (unsigned) (m->peak * 32768));
            pc_publish("peak", text, n);
            m->last_audio = now;
            m->peak = 0;
        }
    } else if (now - m->last_video >= 29) {
        m->last_video = now;
        int width = frame->width;
        int height = frame->height;
        if (width <= 0 || height <= 0
                || (uint64_t) width * (uint64_t) height > 1920u * 1080u) {
            return SC_SINK_OK;
        }
        m->scale = sws_getCachedContext(m->scale, width, height, frame->format,
                                        width, height, AV_PIX_FMT_RGBA,
                                        SWS_BILINEAR, NULL, NULL, NULL);
        if (m->scale && m->rgba) {
            uint8_t *pixels[] = {m->rgba, NULL, NULL, NULL};
            int pitch[] = {width * 4, 0, 0, 0};
            if (sws_scale(m->scale, (const uint8_t *const *) frame->data,
                          frame->linesize, 0, height, pixels, pitch) == height) {
                char seq[32];
                int sn = snprintf(seq, sizeof(seq), "%" PRIu64, ++m->frame_seq);
                pc_publish("frame", m->rgba, (size_t) width * height * 4);
                if (sn > 0 && (size_t) sn < sizeof(seq)) {
                    pc_publish("frame_seq", seq, (size_t) sn);
                }
            }
        }
    }
    return SC_SINK_OK;
}

static const struct sc_frame_sink_ops pc_ops = {
    .open = pc_open, .close = pc_close, .push = pc_push,
};
