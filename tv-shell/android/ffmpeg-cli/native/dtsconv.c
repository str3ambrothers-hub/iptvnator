#include "dtsconv.h"

#include <pthread.h>
#include <stdio.h>
#include <string.h>

#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/audio_fifo.h>
#include <libavutil/channel_layout.h>
#include <libavutil/error.h>
#include <libavutil/log.h>
#include <libavutil/mathematics.h>
#include <libavutil/opt.h>
#include <libavutil/samplefmt.h>
#include <libswresample/swresample.h>

/* ---- log: keep the last warning/error line, no web addresses (they hold the login) ---- */
static pthread_mutex_t log_lock = PTHREAD_MUTEX_INITIALIZER;
static char last_log[512];

static void scrub(char *s) {
    char *p;
    while ((p = strstr(s, "http://")) != NULL || (p = strstr(s, "https://")) != NULL) {
        size_t n = 0;
        while (p[n] && p[n] != ' ' && p[n] != '\n' && p[n] != '\'' && p[n] != '"') n++;
        const char *rep = "<address>";
        size_t rl = strlen(rep);
        memmove(p + rl, p + n, strlen(p + n) + 1);
        memcpy(p, rep, rl);
    }
}

static void log_cb(void *avcl, int level, const char *fmt, va_list vl) {
    if (level > AV_LOG_WARNING) return;
    char line[512];
    int prefix = 1;
    av_log_format_line(avcl, level, fmt, vl, line, sizeof line, &prefix);
    size_t n = strlen(line);
    while (n > 0 && (line[n - 1] == '\n' || line[n - 1] == '\r')) line[--n] = 0;
    if (n == 0) return;
    scrub(line);
    pthread_mutex_lock(&log_lock);
    snprintf(last_log, sizeof last_log, "%s", line);
    pthread_mutex_unlock(&log_lock);
}

void dts_init(void) {
    av_log_set_callback(log_cb);
}

static void set_message(DtsJob *job, const char *what, int err) {
    char e[128] = "";
    if (err < 0) av_strerror(err, e, sizeof e);
    char l[512];
    pthread_mutex_lock(&log_lock);
    snprintf(l, sizeof l, "%s", last_log);
    last_log[0] = 0;
    pthread_mutex_unlock(&log_lock);
    snprintf(job->message, sizeof job->message, "%s%s%s%s%s", what, e[0] ? ": " : "", e, l[0] ? " | " : "", l);
}

/* ---- input ---- */
static int interrupt_cb(void *p) {
    return ((DtsJob *)p)->cancel;
}

static int avio_read_cb(void *o, uint8_t *buf, int size) {
    const DtsIO *io = (const DtsIO *)o;
    int n = io->read(io->opaque, buf, size);
    if (n == 0) return AVERROR_EOF;
    if (n < 0) return AVERROR(EIO);
    return n;
}

static int avio_write_cb(void *o, uint8_t *buf, int size) {
    const DtsIO *io = (const DtsIO *)o;
    return io->write(io->opaque, buf, size) < 0 ? AVERROR(EIO) : size;
}

static int open_input(DtsJob *job, AVFormatContext **pic, const char *url, const char *ua, const DtsIO *in) {
    AVFormatContext *ic = avformat_alloc_context();
    if (!ic) return AVERROR(ENOMEM);
    ic->interrupt_callback.callback = interrupt_cb;
    ic->interrupt_callback.opaque = job;
    ic->probesize = 2000000;
    ic->max_analyze_duration = 1500000;
    AVDictionary *opts = NULL;
    if (url) {
        av_dict_set(&opts, "user_agent", ua ? ua : "StreamBros", 0);
        av_dict_set(&opts, "reconnect", "1", 0);
        av_dict_set(&opts, "reconnect_streamed", "1", 0);
        av_dict_set(&opts, "reconnect_delay_max", "5", 0);
        av_dict_set(&opts, "rw_timeout", "15000000", 0);
    } else {
        unsigned char *buf = av_malloc(32768);
        if (!buf) { avformat_free_context(ic); return AVERROR(ENOMEM); }
        ic->pb = avio_alloc_context(buf, 32768, 0, (void *)in, avio_read_cb, NULL, NULL);
        if (!ic->pb) { av_free(buf); avformat_free_context(ic); return AVERROR(ENOMEM); }
        ic->flags |= AVFMT_FLAG_CUSTOM_IO;
    }
    int ret = avformat_open_input(&ic, url, NULL, &opts); /* frees ic on failure */
    av_dict_free(&opts);
    if (ret < 0) return ret;
    ret = avformat_find_stream_info(ic, NULL);
    if (ret < 0) {
        if (ic->pb && (ic->flags & AVFMT_FLAG_CUSTOM_IO)) { av_freep(&ic->pb->buffer); avio_context_free(&ic->pb); }
        avformat_close_input(&ic);
        return ret;
    }
    *pic = ic;
    return 0;
}

static void close_input(AVFormatContext **pic) {
    AVFormatContext *ic = *pic;
    if (!ic) return;
    if (ic->flags & AVFMT_FLAG_CUSTOM_IO) {
        AVIOContext *pb = ic->pb;
        avformat_close_input(pic);
        if (pb) { av_freep(&pb->buffer); avio_context_free(&pb); }
    } else {
        avformat_close_input(pic);
    }
}

static int first_stream(AVFormatContext *ic, enum AVMediaType type) {
    for (unsigned i = 0; i < ic->nb_streams; i++)
        if (ic->streams[i]->codecpar->codec_type == type) return (int)i;
    return -1;
}

static void describe(const AVCodecParameters *v, const AVCodecParameters *a, char *out, size_t n) {
    char layout[64] = "";
    char vtxt[96] = "no video";
    char atxt[128] = "no sound";
    if (v) snprintf(vtxt, sizeof vtxt, "video %s %dx%d", avcodec_get_name(v->codec_id), v->width, v->height);
    if (a) {
        if (a->ch_layout.nb_channels > 0) av_channel_layout_describe(&a->ch_layout, layout, sizeof layout);
        snprintf(atxt, sizeof atxt, "audio %s %d Hz %s", avcodec_get_name(a->codec_id), a->sample_rate, layout);
    }
    snprintf(out, n, "%s, %s", vtxt, atxt);
}

int dts_probe(DtsJob *job, const char *url, const char *ua, const DtsIO *in) {
    AVFormatContext *ic = NULL;
    job->message[0] = job->summary[0] = job->audio[0] = 0;
    int ret = open_input(job, &ic, url, ua, in);
    if (ret < 0) {
        set_message(job, "could not read the track list", ret);
        return ret;
    }
    int vi = first_stream(ic, AVMEDIA_TYPE_VIDEO), ai = first_stream(ic, AVMEDIA_TYPE_AUDIO);
    describe(vi >= 0 ? ic->streams[vi]->codecpar : NULL, ai >= 0 ? ic->streams[ai]->codecpar : NULL,
             job->summary, sizeof job->summary);
    if (ai >= 0) snprintf(job->audio, sizeof job->audio, "%s", avcodec_get_name(ic->streams[ai]->codecpar->codec_id));
    close_input(&ic);
    return 0;
}

/* ---- conversion ---- */
#define VQ 32

typedef struct Conv {
    AVFormatContext *ic, *oc;
    AVIOContext *opb;
    AVCodecContext *dec, *enc;
    SwrContext *swr;
    AVAudioFifo *fifo;
    AVFrame *dframe, *eframe;
    AVPacket *pkt, *opkt;
    int vi, ai, ovi, oai;
    int64_t next_pts;       /* next audio sample number in the encoder's 1/rate domain */
    int64_t audio_start;    /* first decoded audio frame, same domain */
    int have_audio_start;
    int64_t vstart;         /* start offset of the film in the video stream's time base */
    int64_t astart_enc;     /* start offset of the film in the encoder's time base */
    /* picture decode times: MKV has none for films with B-frames, so they are worked out here */
    AVPacket *vq[VQ];       /* the first VQ picture packets, held back until the reordering depth is known */
    int nvq;
    int vstarted;
    int64_t a_floor;        /* after a jump: sound before the first picture (in the sound stream's time base) is dropped */
    int force_compute;      /* 1 = never trust the film's decode times (after a jump FFmpeg guesses them wrongly) */
    int vcompute;           /* 1 = decode times are computed, 0 = the film's own are used */
    int vdelay;             /* reordering depth */
    int64_t heap[16];       /* pts values not yet used as a decode time, ascending */
    int nheap;
    DtsJob *job;
} Conv;

static int write_packet(Conv *c, AVPacket *pkt) {
    int ret = av_interleaved_write_frame(c->oc, pkt);
    return ret;
}

static int encode_and_write(Conv *c, AVFrame *frame) {
    int ret = avcodec_send_frame(c->enc, frame);
    if (ret < 0) return ret;
    while (1) {
        ret = avcodec_receive_packet(c->enc, c->opkt);
        if (ret == AVERROR(EAGAIN) || ret == AVERROR_EOF) return 0;
        if (ret < 0) return ret;
        c->opkt->stream_index = c->oai;
        av_packet_rescale_ts(c->opkt, c->enc->time_base, c->oc->streams[c->oai]->time_base);
        ret = write_packet(c, c->opkt);
        if (ret < 0) return ret;
    }
}

/* Takes whole encoder frames out of the FIFO (all of them when flushing, padded with silence). */
static int drain_fifo(Conv *c, int flush) {
    int fs = c->enc->frame_size;
    while (av_audio_fifo_size(c->fifo) >= fs || (flush && av_audio_fifo_size(c->fifo) > 0)) {
        int n = FFMIN(av_audio_fifo_size(c->fifo), fs);
        av_frame_unref(c->eframe);
        c->eframe->nb_samples = fs;
        c->eframe->format = c->enc->sample_fmt;
        c->eframe->sample_rate = c->enc->sample_rate;
        int ret = av_channel_layout_copy(&c->eframe->ch_layout, &c->enc->ch_layout);
        if (ret < 0) return ret;
        ret = av_frame_get_buffer(c->eframe, 0);
        if (ret < 0) return ret;
        ret = av_frame_make_writable(c->eframe);
        if (ret < 0) return ret;
        if (n < fs) av_samples_set_silence(c->eframe->data, 0, fs, c->enc->ch_layout.nb_channels, c->enc->sample_fmt);
        if (av_audio_fifo_read(c->fifo, (void **)c->eframe->data, n) < n) return AVERROR(EIO);
        c->eframe->pts = c->next_pts;
        c->next_pts += fs;
        ret = encode_and_write(c, c->eframe);
        if (ret < 0) return ret;
    }
    return 0;
}

static int push_converted(Conv *c, const AVFrame *in /* NULL = flush the resampler */) {
    int ch = c->enc->ch_layout.nb_channels;
    int cap = swr_get_out_samples(c->swr, in ? in->nb_samples : 0) + 1024;
    uint8_t **buf = NULL;
    int linesize;
    int ret = av_samples_alloc_array_and_samples(&buf, &linesize, ch, cap, c->enc->sample_fmt, 0);
    if (ret < 0) return ret;
    int got = swr_convert(c->swr, buf, cap, in ? (const uint8_t **)in->extended_data : NULL, in ? in->nb_samples : 0);
    if (got < 0) ret = got;
    else if (got > 0) ret = av_audio_fifo_write(c->fifo, (void **)buf, got) < got ? AVERROR(EIO) : 0;
    if (buf) { av_freep(&buf[0]); av_freep(&buf); }
    return ret;
}

static int handle_decoded(Conv *c) {
    while (1) {
        int ret = avcodec_receive_frame(c->dec, c->dframe);
        if (ret == AVERROR(EAGAIN) || ret == AVERROR_EOF) return 0;
        if (ret < 0) return ret;
        if (!c->have_audio_start) {
            int64_t p = c->dframe->pts == AV_NOPTS_VALUE ? 0
                    : av_rescale_q(c->dframe->pts, c->ic->streams[c->ai]->time_base, c->enc->time_base) - c->astart_enc;
            c->audio_start = p < 0 ? 0 : p;
            c->next_pts = c->audio_start;
            c->have_audio_start = 1;
        }
        ret = push_converted(c, c->dframe);
        av_frame_unref(c->dframe);
        if (ret < 0) return ret;
        ret = drain_fifo(c, 0);
        if (ret < 0) return ret;
    }
}

static int video_write(Conv *c, AVPacket *pkt) {
    AVStream *iv = c->ic->streams[c->vi];
    pkt->stream_index = c->ovi;
    av_packet_rescale_ts(pkt, iv->time_base, c->oc->streams[c->ovi]->time_base);
    return write_packet(c, pkt);
}

static int cmp64(const void *a, const void *b) {
    int64_t x = *(const int64_t *)a, y = *(const int64_t *)b;
    return x < y ? -1 : x > y;
}

/* Decides how the held picture packets get their decode times, writes them, and switches to the streaming mode. */
static int video_start(Conv *c) {
    int n = c->nvq, ret = 0;
    int all_dts = 1;
    int64_t pts[VQ], sorted[VQ];
    for (int i = 0; i < n; i++) {
        AVPacket *p = c->vq[i];
        if (p->pts == AV_NOPTS_VALUE) p->pts = p->dts;
        if (p->dts == AV_NOPTS_VALUE) all_dts = 0;
        pts[i] = p->pts;
    }
    if (all_dts) {
        for (int i = 1; i < n; i++) if (c->vq[i]->dts <= c->vq[i - 1]->dts) all_dts = 0;
    }
    if (c->force_compute) all_dts = 0;
    c->vcompute = !all_dts;
    if (c->vcompute && n > 0 && pts[0] != AV_NOPTS_VALUE) {
        /* reordering depth: the most earlier-decoded packets that are shown later than a packet */
        int d = 0;
        for (int i = 0; i < n; i++) {
            int later = 0;
            for (int j = 0; j < i; j++) if (pts[j] > pts[i]) later++;
            if (later > d) d = later;
        }
        d += 2; /* margin: a deeper picture order further on must not break the decode times */
        if (d > 15) d = 15;
        memcpy(sorted, pts, sizeof(int64_t) * n);
        qsort(sorted, n, sizeof(int64_t), cmp64);
        int64_t dur = n > 1 ? sorted[1] - sorted[0] : 1;
        if (dur <= 0) dur = 1;
        c->vdelay = d;
        for (int i = 0; i < n; i++)
            c->vq[i]->dts = i >= d ? sorted[i - d] : sorted[0] - (int64_t)(d - i) * dur;
        c->nheap = 0;
        for (int i = n - d; i < n; i++) if (i >= 0) c->heap[c->nheap++] = sorted[i];
    }
    c->vstarted = 1;
    for (int i = 0; i < n && ret >= 0; i++) ret = video_write(c, c->vq[i]);
    for (int i = 0; i < n; i++) av_packet_free(&c->vq[i]);
    c->nvq = 0;
    return ret;
}

/* One picture packet in decode order (times already shifted to start at 0). Takes the packet's data. */
static int video_submit(Conv *c, AVPacket *pkt) {
    if (!c->vstarted) {
        AVPacket *copy = av_packet_clone(pkt);
        if (!copy) return AVERROR(ENOMEM);
        c->vq[c->nvq++] = copy;
        return c->nvq >= VQ ? video_start(c) : 0;
    }
    if (c->vcompute) {
        if (pkt->pts == AV_NOPTS_VALUE) pkt->pts = pkt->dts;
        /* insert the packet's pts in order, then the smallest is this packet's decode time */
        int64_t v = pkt->pts;
        int i = c->nheap;
        if (i < 16) c->nheap++;
        else i = 15;
        while (i > 0 && c->heap[i - 1] > v) { c->heap[i] = c->heap[i - 1]; i--; }
        c->heap[i] = v;
        if (c->vdelay > 0 || c->nheap > 0) {
            pkt->dts = c->heap[0];
            memmove(c->heap, c->heap + 1, sizeof(int64_t) * (size_t)(c->nheap - 1));
            c->nheap--;
        }
        if (pkt->dts > pkt->pts) pkt->dts = pkt->pts;
    }
    return video_write(c, pkt);
}

static void free_conv(Conv *c) {
    for (int i = 0; i < c->nvq; i++) av_packet_free(&c->vq[i]);
    c->nvq = 0;
    if (c->oc) {
        if (c->opb) { av_freep(&c->opb->buffer); avio_context_free(&c->opb); c->oc->pb = NULL; }
        avformat_free_context(c->oc);
    }
    close_input(&c->ic);
    avcodec_free_context(&c->dec);
    avcodec_free_context(&c->enc);
    swr_free(&c->swr);
    if (c->fifo) av_audio_fifo_free(c->fifo);
    av_frame_free(&c->dframe);
    av_frame_free(&c->eframe);
    av_packet_free(&c->pkt);
    av_packet_free(&c->opkt);
}

int dts_convert(DtsJob *job, const char *url, const char *ua, const DtsIO *in, const DtsIO *out, int out_channels,
                long long start_ms) {
    Conv c;
    memset(&c, 0, sizeof c);
    c.job = job;
    c.vi = c.ai = -1;
    job->message[0] = job->summary[0] = job->audio[0] = 0;
    int ret = open_input(job, &c.ic, url, ua, in);
    if (ret < 0) { set_message(job, "could not read the film", ret); return ret; }

    c.vi = first_stream(c.ic, AVMEDIA_TYPE_VIDEO);
    c.ai = first_stream(c.ic, AVMEDIA_TYPE_AUDIO);
    if (c.vi < 0 || c.ai < 0) {
        snprintf(job->message, sizeof job->message, "the film has no %s", c.vi < 0 ? "picture" : "sound track");
        free_conv(&c);
        return AVERROR_STREAM_NOT_FOUND;
    }
    for (unsigned i = 0; i < c.ic->nb_streams; i++)
        if ((int)i != c.vi && (int)i != c.ai) c.ic->streams[i]->discard = AVDISCARD_ALL;

    AVStream *iv = c.ic->streams[c.vi], *ia = c.ic->streams[c.ai];
    int64_t start = c.ic->start_time == AV_NOPTS_VALUE ? 0 : c.ic->start_time;
    int based = 1;
    if (start_ms > 0) {
        /* Start inside the film (resume, skip): jump to the picture before that time. Only for films FFmpeg opened
         * itself over http (a piped stream cannot be jumped into). The output then starts at its first picture. */
        ret = av_seek_frame(c.ic, -1, start + start_ms * 1000, AVSEEK_FLAG_BACKWARD);
        if (ret < 0) {
            set_message(job, "could not jump to that time in the film", ret);
            free_conv(&c);
            return ret;
        }
        based = 0;
        c.force_compute = 1;
    }
    c.vstart = av_rescale_q(start, AV_TIME_BASE_Q, iv->time_base);

    /* decoder */
    const AVCodec *dcodec = avcodec_find_decoder(ia->codecpar->codec_id);
    if (!dcodec) { snprintf(job->message, sizeof job->message, "no decoder for %s", avcodec_get_name(ia->codecpar->codec_id)); free_conv(&c); return AVERROR_DECODER_NOT_FOUND; }
    c.dec = avcodec_alloc_context3(dcodec);
    if (!c.dec) { ret = AVERROR(ENOMEM); goto fail; }
    if ((ret = avcodec_parameters_to_context(c.dec, ia->codecpar)) < 0) goto fail;
    c.dec->pkt_timebase = ia->time_base;
    if ((ret = avcodec_open2(c.dec, dcodec, NULL)) < 0) goto fail;
    if (c.dec->ch_layout.order == AV_CHANNEL_ORDER_UNSPEC && c.dec->ch_layout.nb_channels > 0)
        av_channel_layout_default(&c.dec->ch_layout, c.dec->ch_layout.nb_channels);

    /* encoder: Dolby Digital, 48 kHz */
    const AVCodec *ecodec = avcodec_find_encoder(AV_CODEC_ID_AC3);
    if (!ecodec) { snprintf(job->message, sizeof job->message, "no AC3 encoder"); ret = AVERROR_ENCODER_NOT_FOUND; goto fail; }
    c.enc = avcodec_alloc_context3(ecodec);
    if (!c.enc) { ret = AVERROR(ENOMEM); goto fail; }
    av_channel_layout_default(&c.enc->ch_layout, out_channels == 6 ? 6 : 2);
    c.enc->sample_rate = 48000;
    c.enc->sample_fmt = AV_SAMPLE_FMT_FLTP;
    c.enc->bit_rate = out_channels == 6 ? 448000 : 256000;
    c.enc->time_base = (AVRational){1, 48000};
    if ((ret = avcodec_open2(c.enc, ecodec, NULL)) < 0) goto fail;
    c.astart_enc = av_rescale_q(start, AV_TIME_BASE_Q, c.enc->time_base);

    /* resampler / downmix */
    AVChannelLayout in_layout = c.dec->ch_layout;
    if (swr_alloc_set_opts2(&c.swr, &c.enc->ch_layout, c.enc->sample_fmt, c.enc->sample_rate, &in_layout,
                            c.dec->sample_fmt, c.dec->sample_rate, 0, NULL) < 0 || !c.swr) { ret = AVERROR(ENOMEM); goto fail; }
    if ((ret = swr_init(c.swr)) < 0) goto fail;
    c.fifo = av_audio_fifo_alloc(c.enc->sample_fmt, c.enc->ch_layout.nb_channels, 1);
    c.dframe = av_frame_alloc();
    c.eframe = av_frame_alloc();
    c.pkt = av_packet_alloc();
    c.opkt = av_packet_alloc();
    if (!c.fifo || !c.dframe || !c.eframe || !c.pkt || !c.opkt) { ret = AVERROR(ENOMEM); goto fail; }

    /* output: live Matroska into the caller's writer */
    if ((ret = avformat_alloc_output_context2(&c.oc, NULL, "matroska", NULL)) < 0) goto fail;
    unsigned char *obuf = av_malloc(32768);
    if (!obuf) { ret = AVERROR(ENOMEM); goto fail; }
    c.opb = avio_alloc_context(obuf, 32768, 1, (void *)out, NULL, avio_write_cb, NULL);
    if (!c.opb) { av_free(obuf); ret = AVERROR(ENOMEM); goto fail; }
    c.oc->pb = c.opb;
    c.oc->flags |= AVFMT_FLAG_CUSTOM_IO | AVFMT_FLAG_FLUSH_PACKETS;
    c.oc->interrupt_callback.callback = interrupt_cb;
    c.oc->interrupt_callback.opaque = job;

    AVStream *ov = avformat_new_stream(c.oc, NULL), *oa = avformat_new_stream(c.oc, NULL);
    if (!ov || !oa) { ret = AVERROR(ENOMEM); goto fail; }
    if ((ret = avcodec_parameters_copy(ov->codecpar, iv->codecpar)) < 0) goto fail;
    ov->codecpar->codec_tag = 0;
    ov->time_base = iv->time_base;
    ov->avg_frame_rate = iv->avg_frame_rate;
    ov->sample_aspect_ratio = iv->sample_aspect_ratio;
    if ((ret = avcodec_parameters_from_context(oa->codecpar, c.enc)) < 0) goto fail;
    oa->time_base = c.enc->time_base;
    c.ovi = ov->index;
    c.oai = oa->index;

    AVDictionary *mopts = NULL;
    av_dict_set(&mopts, "live", "1", 0);
    ret = avformat_write_header(c.oc, &mopts);
    av_dict_free(&mopts);
    if (ret < 0) goto fail;

    {
        char l[64] = "";
        av_channel_layout_describe(&c.enc->ch_layout, l, sizeof l);
        char txt[192];
        snprintf(txt, sizeof txt, "video %s %dx%d, audio ac3 48000 Hz %s", avcodec_get_name(iv->codecpar->codec_id),
                 iv->codecpar->width, iv->codecpar->height, l);
        snprintf(job->summary, sizeof job->summary, "%s", txt);
    }

    while (!job->cancel) {
        ret = av_read_frame(c.ic, c.pkt);
        if (ret < 0) break; /* end of the film or an error: handled below */
        if (!based) {
            /* after a jump: the first picture sets time zero (1 s earlier, for pictures shown before it); sound
             * before it is dropped */
            if (c.pkt->stream_index != c.vi) { av_packet_unref(c.pkt); continue; }
            int64_t p = c.pkt->pts != AV_NOPTS_VALUE ? c.pkt->pts : c.pkt->dts;
            if (p == AV_NOPTS_VALUE) { av_packet_unref(c.pkt); continue; }
            int64_t base_us = av_rescale_q(p, iv->time_base, AV_TIME_BASE_Q) - 1000000;
            c.vstart = av_rescale_q(base_us, AV_TIME_BASE_Q, iv->time_base);
            c.astart_enc = av_rescale_q(base_us, AV_TIME_BASE_Q, c.enc->time_base);
            c.a_floor = av_rescale_q(base_us + 1000000, AV_TIME_BASE_Q, ia->time_base);
            based = 1;
        }
        if (c.pkt->stream_index == c.vi) {
            if (c.pkt->pts != AV_NOPTS_VALUE) c.pkt->pts -= c.vstart;
            if (c.pkt->dts != AV_NOPTS_VALUE) c.pkt->dts -= c.vstart;
            ret = video_submit(&c, c.pkt);
            av_packet_unref(c.pkt);
            if (ret < 0) goto fail;
        } else if (c.pkt->stream_index == c.ai) {
            if (c.a_floor && c.pkt->pts != AV_NOPTS_VALUE && c.pkt->pts < c.a_floor) { av_packet_unref(c.pkt); continue; }
            ret = avcodec_send_packet(c.dec, c.pkt);
            av_packet_unref(c.pkt);
            if (ret < 0 && ret != AVERROR(EAGAIN)) {
                /* a damaged sound packet: skip it, the stream goes on */
                continue;
            }
            ret = handle_decoded(&c);
            if (ret < 0) goto fail;
        } else {
            av_packet_unref(c.pkt);
        }
    }
    if (job->cancel) { free_conv(&c); return 0; }
    int read_end = ret; /* AVERROR_EOF at the end of the film */
    if (!c.vstarted && c.nvq > 0 && (ret = video_start(&c)) < 0) goto fail;

    /* flush: decoder, resampler, the last partial frame, the encoder */
    avcodec_send_packet(c.dec, NULL);
    if ((ret = handle_decoded(&c)) < 0) goto fail;
    if ((ret = push_converted(&c, NULL)) < 0) goto fail;
    if ((ret = drain_fifo(&c, 1)) < 0) goto fail;
    if ((ret = encode_and_write(&c, NULL)) < 0) goto fail;
    av_write_trailer(c.oc);
    free_conv(&c);
    if (read_end != AVERROR_EOF && read_end < 0) { set_message(job, "the film stopped early", read_end); return read_end; }
    return 0;

fail:
    if (job->cancel) { free_conv(&c); return 0; }
    set_message(job, "conversion failed", ret);
    free_conv(&c);
    return ret < 0 ? ret : -1;
}
