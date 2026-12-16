/*
 * StreamBros phone app: rewrites a movie for casting to a TV that cannot play its sound (DTS, TrueHD).
 * The video is copied untouched; the sound is decoded and re-encoded as AAC stereo; the result is an
 * MPEG transport stream written as it is made, so the TV can start playing at once.
 * Uses FFmpeg's LGPL libraries only (see ../../../build-ffmpeg.sh). No JNI here: cast_convert_jni.c wraps it.
 */
#include "cast_convert.h"

#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/audio_fifo.h>
#include <libavutil/channel_layout.h>
#include <libavutil/opt.h>
#include <libswresample/swresample.h>
#include <stdio.h>
#include <string.h>

#define IO_BUF 65536
#define OUT_RATE 48000
#define OUT_BITRATE 192000

struct cc_job {
    cc_read_fn read;
    cc_write_fn write;
    void *opaque;
    volatile int *cancel;
    AVFormatContext *in, *out;
    AVCodecContext *dec, *enc;
    SwrContext *swr;
    AVAudioFifo *fifo;
    int vin, ain, vout, aout;
    int64_t next_apts;  /* next AAC frame's pts, in samples at OUT_RATE */
    int64_t a_start;    /* first decoded sound pts, in OUT_RATE samples */
    int have_start;
    int64_t last_vdts;  /* last video decode time written (input time base) */
    int64_t next_vdts;  /* the decode time a packet without one gets */
    int rebuild_dts;
    int receiver_gone;  /* the TV closed the stream: stop quietly */    /* input is Matroska: make every video decode time ourselves */
};

static int read_cb(void *o, uint8_t *buf, int size) {
    struct cc_job *j = o;
    if (j->cancel && *j->cancel) return AVERROR_EXIT;
    int n = j->read(j->opaque, buf, size);
    if (n == 0) return AVERROR_EOF;
    return n < 0 ? AVERROR(EIO) : n;
}

#if LIBAVFORMAT_VERSION_MAJOR < 61
static int write_cb(void *o, uint8_t *buf, int size) {
#else
static int write_cb(void *o, const uint8_t *buf, int size) {
#endif
    struct cc_job *j = o;
    if (j->receiver_gone || (j->cancel && *j->cancel)) return AVERROR_EXIT;
    if (j->write(j->opaque, buf, size) < 0) {
        j->receiver_gone = 1;
        return AVERROR(EPIPE);
    }
    return size;
}

static int interrupt_cb(void *o) {
    struct cc_job *j = o;
    return j->receiver_gone || (j->cancel && *j->cancel);
}

static void err_text(char *out, int out_len, const char *what, int code) {
    char e[128] = {0};
    av_strerror(code, e, sizeof e);
    snprintf(out, out_len, "%s: %s", what, e);
}

static int open_input(struct cc_job *j, int probe_bytes) {
    unsigned char *iobuf = av_malloc(IO_BUF);
    if (!iobuf) return AVERROR(ENOMEM);
    AVIOContext *pb = avio_alloc_context(iobuf, IO_BUF, 0, j, read_cb, NULL, NULL);
    if (!pb) { av_free(iobuf); return AVERROR(ENOMEM); }
    pb->seekable = 0;
    j->in = avformat_alloc_context();
    if (!j->in) { avio_context_free(&pb); return AVERROR(ENOMEM); }
    j->in->pb = pb;
    j->in->flags |= AVFMT_FLAG_CUSTOM_IO;
    j->in->interrupt_callback.callback = interrupt_cb;
    j->in->interrupt_callback.opaque = j;
    j->in->probesize = probe_bytes;
    j->in->max_analyze_duration = 5 * AV_TIME_BASE;
    int r = avformat_open_input(&j->in, NULL, NULL, NULL);
    if (r < 0) return r;
    return avformat_find_stream_info(j->in, NULL);
}

static void close_input(struct cc_job *j) {
    if (!j->in) return;
    AVIOContext *pb = j->in->pb;
    avformat_close_input(&j->in);
    if (pb) { av_freep(&pb->buffer); avio_context_free(&pb); }
}

int cc_audio_codec(cc_read_fn read, void *opaque, char *name_out, int name_len) {
    struct cc_job j;
    memset(&j, 0, sizeof j);
    j.read = read;
    j.opaque = opaque;
    name_out[0] = 0;
    int r = open_input(&j, 4 * 1024 * 1024);
    if (r >= 0) {
        int a = av_find_best_stream(j.in, AVMEDIA_TYPE_AUDIO, -1, -1, NULL, 0);
        if (a >= 0) snprintf(name_out, name_len, "%s", avcodec_get_name(j.in->streams[a]->codecpar->codec_id));
    }
    close_input(&j);
    return r < 0 ? r : 0;
}

int cc_needs_conversion(const char *codec) {
    return codec && (!strcmp(codec, "dts") || !strcmp(codec, "truehd") || !strcmp(codec, "mlp"));
}

static int setup_audio(struct cc_job *j, char *err, int err_len) {
    AVStream *as = j->in->streams[j->ain];
    const AVCodec *dc = avcodec_find_decoder(as->codecpar->codec_id);
    if (!dc) { snprintf(err, err_len, "no decoder for %s", avcodec_get_name(as->codecpar->codec_id)); return -1; }
    j->dec = avcodec_alloc_context3(dc);
    avcodec_parameters_to_context(j->dec, as->codecpar);
    j->dec->pkt_timebase = as->time_base;
    int r = avcodec_open2(j->dec, dc, NULL);
    if (r < 0) { err_text(err, err_len, "sound decoder", r); return r; }

    const AVCodec *ec = avcodec_find_encoder(AV_CODEC_ID_AAC);
    if (!ec) { snprintf(err, err_len, "no AAC encoder"); return -1; }
    j->enc = avcodec_alloc_context3(ec);
    av_channel_layout_default(&j->enc->ch_layout, 2);
    j->enc->sample_rate = OUT_RATE;
    j->enc->sample_fmt = AV_SAMPLE_FMT_FLTP;
    j->enc->bit_rate = OUT_BITRATE;
    j->enc->time_base = (AVRational){1, OUT_RATE};
    r = avcodec_open2(j->enc, ec, NULL);
    if (r < 0) { err_text(err, err_len, "AAC encoder", r); return r; }

    AVStream *os = avformat_new_stream(j->out, NULL);
    j->aout = os->index;
    os->time_base = (AVRational){1, OUT_RATE};
    avcodec_parameters_from_context(os->codecpar, j->enc);
    j->fifo = av_audio_fifo_alloc(AV_SAMPLE_FMT_FLTP, 2, 4096);
    return 0;
}

/* Converter from the decoder's layout/rate/format to stereo float planar 48 kHz; made at the first frame. */
static int ensure_swr(struct cc_job *j, const AVFrame *f) {
    if (j->swr) return 0;
    int r = swr_alloc_set_opts2(&j->swr, &j->enc->ch_layout, AV_SAMPLE_FMT_FLTP, OUT_RATE,
                                &f->ch_layout, f->format, f->sample_rate, 0, NULL);
    if (r < 0) return r;
    return swr_init(j->swr);
}

static int write_aac(struct cc_job *j, AVFrame *frame) {
    int r = avcodec_send_frame(j->enc, frame);
    if (r < 0 && r != AVERROR_EOF) return r;
    AVPacket *p = av_packet_alloc();
    while ((r = avcodec_receive_packet(j->enc, p)) >= 0) {
        p->stream_index = j->aout;
        av_packet_rescale_ts(p, j->enc->time_base, j->out->streams[j->aout]->time_base);
        r = av_interleaved_write_frame(j->out, p);
        if (r < 0) break;
    }
    av_packet_free(&p);
    return (r == AVERROR(EAGAIN) || r == AVERROR_EOF) ? 0 : r;
}

static int drain_fifo(struct cc_job *j, int flush) {
    int fs = j->enc->frame_size;
    while (av_audio_fifo_size(j->fifo) >= fs || (flush && av_audio_fifo_size(j->fifo) > 0)) {
        int n = FFMIN(fs, av_audio_fifo_size(j->fifo));
        AVFrame *o = av_frame_alloc();
        o->nb_samples = n;
        av_channel_layout_copy(&o->ch_layout, &j->enc->ch_layout);
        o->format = AV_SAMPLE_FMT_FLTP;
        o->sample_rate = OUT_RATE;
        av_frame_get_buffer(o, 0);
        av_audio_fifo_read(j->fifo, (void **) o->data, n);
        o->pts = j->a_start + j->next_apts;
        j->next_apts += n;
        int r = write_aac(j, o);
        av_frame_free(&o);
        if (r < 0) return r;
    }
    return 0;
}

static int push_audio_frame(struct cc_job *j, AVFrame *f) {
    int r = ensure_swr(j, f);
    if (r < 0) return r;
    if (!j->have_start) {
        AVRational tb = j->in->streams[j->ain]->time_base;
        int64_t pts = f->best_effort_timestamp != AV_NOPTS_VALUE ? f->best_effort_timestamp : 0;
        j->a_start = av_rescale_q(pts, tb, (AVRational){1, OUT_RATE});
        j->have_start = 1;
    }
    int max_out = swr_get_out_samples(j->swr, f->nb_samples);
    uint8_t *tmp[2] = {0};
    r = av_samples_alloc(tmp, NULL, 2, max_out, AV_SAMPLE_FMT_FLTP, 0);
    if (r < 0) return r;
    int got = swr_convert(j->swr, tmp, max_out, (const uint8_t **) f->extended_data, f->nb_samples);
    if (got > 0) av_audio_fifo_write(j->fifo, (void **) tmp, got);
    av_freep(&tmp[0]);
    if (got < 0) return got;
    return drain_fifo(j, 0);
}

static int decode_audio(struct cc_job *j, AVPacket *p) {
    int r = avcodec_send_packet(j->dec, p);
    if (r < 0 && r != AVERROR_INVALIDDATA) return r == AVERROR_EOF ? 0 : r;
    AVFrame *f = av_frame_alloc();
    while ((r = avcodec_receive_frame(j->dec, f)) >= 0) {
        r = push_audio_frame(j, f);
        av_frame_unref(f);
        if (r < 0) break;
    }
    av_frame_free(&f);
    return (r == AVERROR(EAGAIN) || r == AVERROR_EOF) ? 0 : r;
}

/* Matroska stores only picture times: the transport stream also needs decode times. Rebuild them as a steady
 * one-frame-per-step sequence that starts "B-frame delay" frames early (never after a picture time, always
 * increasing). Other containers' packets keep their own decode times. */
static void fix_video_dts(struct cc_job *j, AVPacket *p, AVStream *is) {
    int64_t step = p->duration > 0 ? p->duration : 1;
    /* Matroska's few decode times are guesses (often wrong after a key frame): rebuild them all there. */
    if (j->rebuild_dts) p->dts = AV_NOPTS_VALUE;
    if (p->dts == AV_NOPTS_VALUE) {
        if (j->next_vdts == AV_NOPTS_VALUE) {
            int delay = is->codecpar->video_delay > 2 ? is->codecpar->video_delay : 2;
            if (delay > 4) delay = 4;
            j->next_vdts = (p->pts == AV_NOPTS_VALUE ? 0 : p->pts) - delay * step;
        }
        p->dts = j->next_vdts;
        if (p->pts != AV_NOPTS_VALUE && p->dts > p->pts) p->dts = p->pts;
    }
    if (j->last_vdts != AV_NOPTS_VALUE && p->dts <= j->last_vdts) p->dts = j->last_vdts + 1;
    if (p->pts != AV_NOPTS_VALUE && p->pts < p->dts) p->pts = p->dts;
    j->last_vdts = p->dts;
    j->next_vdts = p->dts + step;
}

int cc_convert(cc_read_fn read, cc_write_fn write, void *opaque, volatile int *cancel, char *err, int err_len) {
    struct cc_job j;
    memset(&j, 0, sizeof j);
    j.read = read;
    j.write = write;
    j.opaque = opaque;
    j.cancel = cancel;
    j.vout = j.aout = -1;
    j.last_vdts = j.next_vdts = AV_NOPTS_VALUE;
    err[0] = 0;
    AVPacket *p = NULL;
    int r = open_input(&j, 4 * 1024 * 1024);
    if (r < 0) { err_text(err, err_len, "could not read the movie", r); goto done; }
    j.rebuild_dts = strstr(j.in->iformat->name, "matroska") != NULL;
    j.vin = av_find_best_stream(j.in, AVMEDIA_TYPE_VIDEO, -1, -1, NULL, 0);
    j.ain = av_find_best_stream(j.in, AVMEDIA_TYPE_AUDIO, -1, j.vin, NULL, 0);
    if (j.ain < 0) { snprintf(err, err_len, "the movie has no sound track"); r = -1; goto done; }

    r = avformat_alloc_output_context2(&j.out, NULL, "mpegts", NULL);
    if (r < 0) { err_text(err, err_len, "output", r); goto done; }
    if (j.vin >= 0) {
        AVStream *vs = avformat_new_stream(j.out, NULL);
        avcodec_parameters_copy(vs->codecpar, j.in->streams[j.vin]->codecpar);
        vs->codecpar->codec_tag = 0;
        vs->time_base = j.in->streams[j.vin]->time_base;
        j.vout = vs->index;
    }
    if ((r = setup_audio(&j, err, err_len)) < 0) goto done;

    unsigned char *obuf = av_malloc(IO_BUF);
    j.out->pb = avio_alloc_context(obuf, IO_BUF, 1, &j, NULL, write_cb, NULL);
    j.out->pb->seekable = 0;
    j.out->flags |= AVFMT_FLAG_CUSTOM_IO;
    r = avformat_write_header(j.out, NULL);
    if (r < 0) { err_text(err, err_len, "could not start the stream", r); goto done; }

    p = av_packet_alloc();
    while ((r = av_read_frame(j.in, p)) >= 0) {
        if (p->stream_index == j.vin && j.vout >= 0) {
#ifdef CC_DEBUG
            fprintf(stderr, "v pts=%lld dts=%lld dur=%lld\n", (long long) p->pts, (long long) p->dts, (long long) p->duration);
#endif
            AVStream *is = j.in->streams[j.vin], *os = j.out->streams[j.vout];
            fix_video_dts(&j, p, is);
            av_packet_rescale_ts(p, is->time_base, os->time_base);
            p->stream_index = j.vout;
            p->pos = -1;
            r = av_interleaved_write_frame(j.out, p);
        } else if (p->stream_index == j.ain) {
            r = decode_audio(&j, p);
        } else {
            r = 0;
        }
        av_packet_unref(p);
        if (r < 0 || j.receiver_gone) break;
    }
    if (j.receiver_gone || (cancel && *cancel)) {
        r = 0; /* the TV closed the stream: not an error */
        goto done;
    }
    if (r == AVERROR_EOF) {
        decode_audio(&j, NULL);
        drain_fifo(&j, 1);
        write_aac(&j, NULL);
        r = 0;
    } else {
        err_text(err, err_len, "stopped", r);
    }
    av_write_trailer(j.out);
    avio_flush(j.out->pb);

done:
    av_packet_free(&p);
    if (j.out) {
        if (j.out->pb) { av_freep(&j.out->pb->buffer); avio_context_free(&j.out->pb); }
        avformat_free_context(j.out);
    }
    avcodec_free_context(&j.dec);
    avcodec_free_context(&j.enc);
    swr_free(&j.swr);
    if (j.fifo) av_audio_fifo_free(j.fifo);
    close_input(&j);
    return r < 0 ? r : 0;
}
