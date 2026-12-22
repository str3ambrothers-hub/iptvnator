#include "soundconv.h"

#include <math.h>
#include <stdlib.h>
#include <string.h>

#include <libavcodec/avcodec.h>
#include <libavutil/channel_layout.h>
#include <libavutil/log.h>
#include <libavutil/mem.h>
#include <libswresample/swresample.h>

#define MAX_JUMP (SC_RATE / 20) /* times in the file may be this far off (50 ms) before silence is added or sound dropped */

struct SoundConv {
    const AVCodec *codec;
    uint8_t *setup; int setup_len;
    int rate, channels;
    AVCodecContext *dec, *enc;
    SwrContext *swr;
    AVChannelLayout swr_in; int swr_rate, swr_fmt;
    AVFrame *frame, *out;
    AVPacket *pkt, *opkt;
    float *fifo[6]; int have, cap; /* 48 kHz samples not encoded yet */
    int64_t at;      /* number of the first sample in fifo; the output frames lie on multiples of SC_FRAME */
    int64_t in_at;   /* where the next decoded sample belongs */
    int started;
    int64_t pkt_at;  /* time of the packet being decoded, -1 = already used */
    uint8_t *silent; size_t silent_len;
};

static enum AVCodecID codec_id(const char *c, int bits) {
    if (!strncmp(c, "A_DTS", 5)) return AV_CODEC_ID_DTS;
    if (!strcmp(c, "A_TRUEHD")) return AV_CODEC_ID_TRUEHD;
    if (!strcmp(c, "A_MLP")) return AV_CODEC_ID_MLP;
    if (!strcmp(c, "A_MPEG/L3")) return AV_CODEC_ID_MP3;
    if (!strcmp(c, "A_MPEG/L2")) return AV_CODEC_ID_MP2;
    if (!strncmp(c, "A_OPUS", 6)) return AV_CODEC_ID_OPUS;
    if (!strcmp(c, "A_VORBIS")) return AV_CODEC_ID_VORBIS;
    if (!strcmp(c, "A_PCM/INT/LIT")) return bits == 16 ? AV_CODEC_ID_PCM_S16LE : bits == 24 ? AV_CODEC_ID_PCM_S24LE : AV_CODEC_ID_NONE;
    return AV_CODEC_ID_NONE;
}

int sc_supported(const char *codec, int bit_depth) {
    enum AVCodecID id = codec_id(codec, bit_depth);
    return id != AV_CODEC_ID_NONE && avcodec_find_decoder(id) != NULL && avcodec_find_encoder(AV_CODEC_ID_AC3) != NULL;
}

static int open_decoder(SoundConv *s) {
    avcodec_free_context(&s->dec);
    s->dec = avcodec_alloc_context3(s->codec);
    if (!s->dec) return -1;
    if (s->setup_len) {
        s->dec->extradata = av_mallocz((size_t)s->setup_len + AV_INPUT_BUFFER_PADDING_SIZE);
        if (!s->dec->extradata) return -1;
        memcpy(s->dec->extradata, s->setup, (size_t)s->setup_len);
        s->dec->extradata_size = s->setup_len;
    }
    s->dec->sample_rate = s->rate;
    av_channel_layout_default(&s->dec->ch_layout, s->channels > 0 ? s->channels : 2);
    return avcodec_open2(s->dec, s->codec, NULL);
}

static int open_encoder(SoundConv *s, int channels) {
    avcodec_free_context(&s->enc);
    const AVCodec *c = avcodec_find_encoder(AV_CODEC_ID_AC3);
    if (!c || !(s->enc = avcodec_alloc_context3(c))) return -1;
    av_channel_layout_default(&s->enc->ch_layout, channels);
    s->enc->sample_rate = SC_RATE;
    s->enc->sample_fmt = AV_SAMPLE_FMT_FLTP;
    s->enc->bit_rate = channels == 6 ? 448000 : 256000;
    s->enc->time_base = (AVRational){ 1, SC_RATE };
    return avcodec_open2(s->enc, c, NULL);
}

static int grow(SoundConv *s, int more) {
    if (s->have + more <= s->cap) return 0;
    int c = (s->have + more) * 2;
    for (int i = 0; i < s->enc->ch_layout.nb_channels; i++) {
        float *p = realloc(s->fifo[i], sizeof(float) * (size_t)c);
        if (!p) return -1;
        s->fifo[i] = p;
    }
    s->cap = c;
    return 0;
}

static void drop(SoundConv *s, int n) {
    if (n > s->have) n = s->have;
    for (int i = 0; i < s->enc->ch_layout.nb_channels; i++) memmove(s->fifo[i], s->fifo[i] + n, sizeof(float) * (size_t)(s->have - n));
    s->have -= n; s->at += n;
}

static int silence(SoundConv *s, int n) {
    if (grow(s, n) < 0) return -1;
    for (int i = 0; i < s->enc->ch_layout.nb_channels; i++) memset(s->fifo[i] + s->have, 0, sizeof(float) * (size_t)n);
    s->have += n; s->in_at += n;
    return 0;
}

/* Encodes every whole frame that is waiting. */
static int encode(SoundConv *s, sc_frame_fn out, void *ctx) {
    while (s->have >= SC_FRAME) {
        av_frame_unref(s->out);
        s->out->nb_samples = SC_FRAME; s->out->format = AV_SAMPLE_FMT_FLTP; s->out->sample_rate = SC_RATE; s->out->pts = s->at;
        if (av_channel_layout_copy(&s->out->ch_layout, &s->enc->ch_layout) < 0 || av_frame_get_buffer(s->out, 0) < 0) return -1;
        for (int i = 0; i < s->enc->ch_layout.nb_channels; i++) memcpy(s->out->extended_data[i], s->fifo[i], sizeof(float) * SC_FRAME);
        int64_t at = s->at;
        drop(s, SC_FRAME);
        if (avcodec_send_frame(s->enc, s->out) < 0) return -1;
        while (avcodec_receive_packet(s->enc, s->opkt) == 0) {
            /* a frame is heard 256 samples late (the format's overlap): name the time it really stands for */
            int r = out ? out(ctx, s->opkt->data, (size_t)s->opkt->size, at - s->enc->initial_padding) : 0;
            if (!out && !s->silent && (s->silent = malloc((size_t)s->opkt->size))) { memcpy(s->silent, s->opkt->data, (size_t)s->opkt->size); s->silent_len = (size_t)s->opkt->size; }
            av_packet_unref(s->opkt);
            if (r < 0) return r;
        }
    }
    return 0;
}

/* Resamples / mixes one decoded frame (NULL = what the resampler still holds) into the waiting samples. */
static int take(SoundConv *s, const AVFrame *f) {
    if (f && (!s->swr || f->sample_rate != s->swr_rate || f->format != s->swr_fmt || av_channel_layout_compare(&f->ch_layout, &s->swr_in))) {
        AVChannelLayout in = { 0 };
        if (f->ch_layout.order == AV_CHANNEL_ORDER_UNSPEC) av_channel_layout_default(&in, f->ch_layout.nb_channels);
        else if (av_channel_layout_copy(&in, &f->ch_layout) < 0) return -1;
        swr_free(&s->swr);
        int r = swr_alloc_set_opts2(&s->swr, &s->enc->ch_layout, AV_SAMPLE_FMT_FLTP, SC_RATE, &in, f->format, f->sample_rate, 0, NULL);
        av_channel_layout_uninit(&in);
        if (r < 0 || swr_init(s->swr) < 0) { swr_free(&s->swr); return 0; } /* unknown speaker layout: no sound rather than no film */
        av_channel_layout_uninit(&s->swr_in);
        if (av_channel_layout_copy(&s->swr_in, &f->ch_layout) < 0) return -1;
        s->swr_rate = f->sample_rate; s->swr_fmt = f->format;
    }
    if (!s->swr) return 0;
    int n = swr_get_out_samples(s->swr, f ? f->nb_samples : 0);
    if (n <= 0) return 0;
    if (grow(s, n) < 0) return -1;
    uint8_t *to[6] = { 0 };
    for (int i = 0; i < s->enc->ch_layout.nb_channels; i++) to[i] = (uint8_t *)(s->fifo[i] + s->have);
    n = swr_convert(s->swr, to, n, f ? (const uint8_t **)f->extended_data : NULL, f ? f->nb_samples : 0);
    if (n > 0) { s->have += n; s->in_at += n; }
    return 0;
}

static int decoded(SoundConv *s, sc_frame_fn out, void *ctx) {
    while (avcodec_receive_frame(s->dec, s->frame) == 0) {
        if (s->pkt_at >= 0) {
            int64_t want = s->pkt_at;
            s->pkt_at = -1;
            if (!s->started) { s->started = 1; s->at = s->in_at = want; s->have = 0; }
            int64_t held = s->swr ? swr_get_delay(s->swr, SC_RATE) : 0, off = want - (s->in_at + held);
            if (off > MAX_JUMP) { if (silence(s, (int)(off > 30 * SC_RATE ? 30 * SC_RATE : off)) < 0) return -1; }
            else if (off < -MAX_JUMP) { av_frame_unref(s->frame); continue; } /* heard already */
        }
        int r = take(s, s->frame);
        av_frame_unref(s->frame);
        if (r < 0) return r;
        int64_t rest = s->at % SC_FRAME; /* after a start: begin on the next multiple, so frames never overlap */
        if (rest) { int n = (int)(SC_FRAME - rest); if (s->have < n) continue; drop(s, n); }
        if ((r = encode(s, out, ctx)) < 0) return r;
    }
    return 0;
}

SoundConv *sc_open(const char *codec, int bit_depth, const uint8_t *setup, size_t setup_len, int rate, int channels,
                   const uint8_t *first, size_t first_len) {
    if (!sc_supported(codec, bit_depth) || rate <= 0 || rate > 384000 || setup_len > (1 << 20) || first_len > (16 << 20)) return NULL;
    av_log_set_level(AV_LOG_QUIET);
    SoundConv *s = calloc(1, sizeof *s);
    if (!s) return NULL;
    s->codec = avcodec_find_decoder(codec_id(codec, bit_depth));
    s->rate = rate; s->channels = channels; s->pkt_at = -1;
    s->frame = av_frame_alloc(); s->out = av_frame_alloc(); s->pkt = av_packet_alloc(); s->opkt = av_packet_alloc();
    if (setup_len && (s->setup = malloc(setup_len))) { memcpy(s->setup, setup, setup_len); s->setup_len = (int)setup_len; }
    if (!s->frame || !s->out || !s->pkt || !s->opkt || open_decoder(s) < 0) { sc_close(s); return NULL; }
    /* more than two speakers in the film: 5.1 out, otherwise stereo */
    int ch = channels;
    if (first_len && av_new_packet(s->pkt, (int)first_len) == 0) {
        memcpy(s->pkt->data, first, first_len);
        if (avcodec_send_packet(s->dec, s->pkt) == 0 && avcodec_receive_frame(s->dec, s->frame) == 0) { ch = s->frame->ch_layout.nb_channels; av_frame_unref(s->frame); }
        av_packet_unref(s->pkt);
    }
    if (open_encoder(s, ch > 2 ? 6 : 2) < 0 || silence(s, SC_FRAME) < 0 || encode(s, NULL, NULL) < 0 || !s->silent) { sc_close(s); return NULL; }
    sc_reset(s);
    return s;
}

const uint8_t *sc_sample_frame(const SoundConv *s, size_t *len) { *len = s->silent_len; return s->silent; }

void sc_reset(SoundConv *s) {
    int ch = s->enc ? s->enc->ch_layout.nb_channels : 2;
    open_decoder(s);
    open_encoder(s, ch);
    swr_free(&s->swr);
    s->have = 0; s->at = s->in_at = 0; s->started = 0; s->pkt_at = -1;
}

int sc_packet(SoundConv *s, const uint8_t *data, size_t len, int64_t ns, sc_frame_fn out, void *ctx) {
    if (!s->dec || !s->enc) return -1;
    if (!len || len > (16 << 20)) return 0;
    if (av_new_packet(s->pkt, (int)len) < 0) return -1;
    memcpy(s->pkt->data, data, len);
    s->pkt_at = (int64_t)floor((double)ns * SC_RATE / 1e9 + .5);
    if (s->pkt_at < 0) s->pkt_at = 0;
    int r = avcodec_send_packet(s->dec, s->pkt);
    av_packet_unref(s->pkt);
    if (r < 0) return 0; /* damaged, or TrueHD before its first full header */
    return decoded(s, out, ctx);
}

int sc_finish(SoundConv *s, sc_frame_fn out, void *ctx) {
    if (!s->started || !s->dec || !s->enc) return 0;
    avcodec_send_packet(s->dec, NULL);
    s->pkt_at = -1;
    int r = decoded(s, out, ctx);
    if (r < 0) return r;
    if (take(s, NULL) < 0) return -1;
    if (s->have && s->at % SC_FRAME == 0 && s->have % SC_FRAME && silence(s, SC_FRAME - s->have % SC_FRAME) < 0) return -1;
    r = s->at % SC_FRAME ? 0 : encode(s, out, ctx);
    sc_reset(s);
    return r;
}

void sc_close(SoundConv *s) {
    if (!s) return;
    avcodec_free_context(&s->dec); avcodec_free_context(&s->enc); swr_free(&s->swr);
    av_channel_layout_uninit(&s->swr_in);
    av_frame_free(&s->frame); av_frame_free(&s->out); av_packet_free(&s->pkt); av_packet_free(&s->opkt);
    for (int i = 0; i < 6; i++) free(s->fifo[i]);
    free(s->setup); free(s->silent); free(s);
}
