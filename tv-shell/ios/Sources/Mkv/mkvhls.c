#include "mkvhls.h"
#if __has_include(<StreamBrosSound/soundconv.h>)
#include <StreamBrosSound/soundconv.h>
#else
#include "soundconv.h"
#endif

#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define WINDOW (256 * 1024)
#define MAX_TRACKS 64
#define TIME_OFFSET_NS 1000000000LL /* everything is shifted by 1 s, so decode times are never negative */
#define DECODE_LEAD_NS 250000000LL  /* decode time = display order time - this (room for B-frames) */
#define MIN_SEGMENT_NS 5500000000LL
#define VSCALE 90000

/* ---- growing buffer, big-endian writers ---- */
typedef struct { uint8_t *p; size_t n, cap; int bad; } Buf;

static void need(Buf *b, size_t more) {
    if (b->bad || b->n + more <= b->cap) return;
    size_t c = b->cap ? b->cap : 4096;
    while (c < b->n + more) c *= 2;
    uint8_t *q = realloc(b->p, c);
    if (!q) { b->bad = 1; return; }
    b->p = q; b->cap = c;
}
static void put(Buf *b, const void *d, size_t n) { need(b, n); if (b->bad || !n) return; memcpy(b->p + b->n, d, n); b->n += n; }
static void w8(Buf *b, unsigned v) { uint8_t x = (uint8_t)v; put(b, &x, 1); }
static void w16(Buf *b, unsigned v) { w8(b, v >> 8); w8(b, v); }
static void w32(Buf *b, uint32_t v) { w16(b, v >> 16); w16(b, v & 0xffff); }
static void w64(Buf *b, uint64_t v) { w32(b, (uint32_t)(v >> 32)); w32(b, (uint32_t)v); }
static void wz(Buf *b, int n) { while (n-- > 0) w8(b, 0); }
static void set32(Buf *b, size_t at, uint32_t v) {
    if (b->bad) return;
    b->p[at] = v >> 24; b->p[at + 1] = v >> 16; b->p[at + 2] = v >> 8; b->p[at + 3] = v;
}
static size_t box(Buf *b, const char *type) { size_t at = b->n; w32(b, 0); put(b, type, 4); return at; }
static size_t fullbox(Buf *b, const char *type, int version, uint32_t flags) {
    size_t at = box(b, type); w32(b, ((uint32_t)version << 24) | flags); return at;
}
static void end(Buf *b, size_t at) { set32(b, at, (uint32_t)(b->n - at)); }

/* ---- types ---- */
enum { A_NONE, A_AAC, A_AC3, A_EAC3, A_FLAC, A_CONVERT /* anything else FFmpeg can decode: turned into AC-3 */ };

typedef struct {
    uint64_t number;
    int type; /* 1 = picture, 2 = sound */
    char codec[40], lang[16];
    uint8_t *priv; size_t privn;
    int64_t default_ns, delay_ns; /* delay: the start-up part of a sound codec, not to be heard */
    int is_default, encrypted, bad_compression;
    uint8_t strip[64]; int stripn; /* "header stripping": bytes to put back in front of every frame */
    int w, h, dw, dh, dunit;
    double rate; int channels, depth;
    int akind;
} Track;

typedef struct { int64_t ns, pos; double seconds; } Seg;

typedef struct { size_t at, len; int64_t ns; int key; } Sample; /* data at offset "at" in the data buffer */
typedef struct { Sample *s; int n, cap; } Samples;

struct MkvFile {
    mkv_read_fn read; void *ctx;
    uint8_t *win; int64_t win_at, win_n; /* the last piece read */
    int64_t seg_start, seg_end; /* the Segment element's data */
    int64_t scale; double duration_ns;
    Track tr[MAX_TRACKS]; int ntr;
    int vt, at; /* chosen tracks, at = -1: no sound */
    int64_t first_cluster, cues_pos;
    Seg *segs; int nsegs;
    /* sound format, from the track header and the first frame */
    int a_rate, a_channels, a_frame; /* samples per frame */
    uint8_t *aframe; size_t aframen;
    SoundConv *conv; /* sound that is turned into AC-3 on the way */
    int64_t a_t0_ns; int have_t0;
    /* where the next piece starts (the reader is already there when pieces are asked for in order) */
    int next_index; int64_t next_pos, next_cluster_ts;
    char summary[256], silent[40];
};

/* ---- reading ---- */
static int64_t rd(MkvFile *f, int64_t off, uint8_t *buf, int64_t len) {
    int64_t done = 0;
    if (off >= f->win_at && off < f->win_at + f->win_n) {
        int64_t n = f->win_at + f->win_n - off;
        if (n > len) n = len;
        memcpy(buf, f->win + (off - f->win_at), (size_t)n);
        done = n;
    }
    if (done == len) return done;
    if (len - done >= WINDOW) {
        int64_t n = f->read(f->ctx, off + done, buf + done, len - done);
        return n < 0 ? n : done + n;
    }
    int64_t n = f->read(f->ctx, off + done, f->win, WINDOW);
    if (n < 0) { f->win_n = 0; return n; }
    f->win_at = off + done; f->win_n = n;
    if (n > len - done) n = len - done;
    memcpy(buf + done, f->win, (size_t)n);
    return done + n;
}

/* One element header at pos: id, size (-1 = unknown), header length. 1 = ok, 0 = end of file, <0 = error/damaged. */
static int elem(MkvFile *f, int64_t pos, uint32_t *id, int64_t *size, int *hlen) {
    uint8_t h[12];
    int64_t n = rd(f, pos, h, 12);
    if (n < 0) return -1;
    if (n < 2) return 0;
    int il = h[0] & 0x80 ? 1 : h[0] & 0x40 ? 2 : h[0] & 0x20 ? 3 : h[0] & 0x10 ? 4 : 0;
    if (!il || n < il + 1) return -2;
    uint32_t v = 0;
    for (int i = 0; i < il; i++) v = v << 8 | h[i];
    uint8_t s = h[il];
    int sl = 1;
    while (sl <= 8 && !(s & (0x80 >> (sl - 1)))) sl++;
    if (sl > 8 || n < il + sl) return -2;
    uint64_t z = s & (0xff >> sl);
    int ones = z == (uint64_t)(0xff >> sl);
    for (int i = 1; i < sl; i++) { z = z << 8 | h[il + i]; if (h[il + i] != 0xff) ones = 0; }
    *id = v; *size = ones ? -1 : (int64_t)z; *hlen = il + sl;
    return 1;
}

/* The same inside a buffer; returns the header length or 0. */
static int belem(const uint8_t *p, size_t n, uint32_t *id, uint64_t *size) {
    if (n < 2) return 0;
    int il = p[0] & 0x80 ? 1 : p[0] & 0x40 ? 2 : p[0] & 0x20 ? 3 : p[0] & 0x10 ? 4 : 0;
    if (!il || n < (size_t)il + 1) return 0;
    uint32_t v = 0;
    for (int i = 0; i < il; i++) v = v << 8 | p[i];
    int sl = 1;
    while (sl <= 8 && !(p[il] & (0x80 >> (sl - 1)))) sl++;
    if (sl > 8 || n < (size_t)(il + sl)) return 0;
    uint64_t z = p[il] & (0xff >> sl);
    for (int i = 1; i < sl; i++) z = z << 8 | p[il + i];
    if (z > n - il - sl) return 0;
    *id = v; *size = z;
    return il + sl;
}
static uint64_t uintv(const uint8_t *p, uint64_t n) { uint64_t v = 0; for (uint64_t i = 0; i < n && i < 8; i++) v = v << 8 | p[i]; return v; }
static double floatv(const uint8_t *p, uint64_t n) {
    if (n == 4) { uint32_t u = (uint32_t)uintv(p, 4); float x; memcpy(&x, &u, 4); return x; }
    if (n == 8) { uint64_t u = uintv(p, 8); double x; memcpy(&x, &u, 8); return x; }
    return 0;
}
static void strv(char *out, size_t cap, const uint8_t *p, uint64_t n) {
    size_t k = n < cap - 1 ? (size_t)n : cap - 1;
    memcpy(out, p, k); out[k] = 0;
}

/* walks the children of a master element held in memory */
typedef struct { const uint8_t *p; size_t n, o; uint32_t id; const uint8_t *d; uint64_t size; } Walk;
static int next(Walk *w) {
    if (w->o >= w->n) return 0;
    int h = belem(w->p + w->o, w->n - w->o, &w->id, &w->size);
    if (!h) return 0;
    w->d = w->p + w->o + h;
    w->o += (size_t)h + (size_t)w->size;
    return 1;
}
static Walk walk(const uint8_t *p, uint64_t n) { Walk w = { p, (size_t)n, 0, 0, NULL, 0 }; return w; }

static uint8_t *load(MkvFile *f, int64_t pos, int64_t size, int64_t max) {
    if (size < 0 || size > max) return NULL;
    uint8_t *b = malloc((size_t)size + 1);
    if (!b) return NULL;
    if (rd(f, pos, b, size) != size) { free(b); return NULL; }
    return b;
}

/* ---- tracks ---- */
static void parse_encodings(Track *t, const uint8_t *p, uint64_t n) {
    Walk a = walk(p, n);
    while (next(&a)) if (a.id == 0x6240) {
        Walk b = walk(a.d, a.size);
        int compressed = 0; uint64_t algo = 0; const uint8_t *set = NULL; uint64_t setn = 0;
        while (next(&b)) {
            if (b.id == 0x5035) t->encrypted = 1;
            if (b.id == 0x5034) {
                compressed = 1;
                Walk c = walk(b.d, b.size);
                while (next(&c)) { if (c.id == 0x4254) algo = uintv(c.d, c.size); if (c.id == 0x4255) { set = c.d; setn = c.size; } }
            }
        }
        if (compressed) {
            if (algo == 3 && setn <= sizeof t->strip) { if (setn) memcpy(t->strip, set, (size_t)setn); t->stripn = (int)setn; }
            else t->bad_compression = 1;
        }
    }
}

static void parse_track(MkvFile *f, const uint8_t *p, uint64_t n) {
    if (f->ntr >= MAX_TRACKS) return;
    Track *t = &f->tr[f->ntr];
    memset(t, 0, sizeof *t);
    t->is_default = 1; t->channels = 1; t->rate = 8000;
    strcpy(t->lang, "eng"); /* Matroska's default language */
    char bcp[16] = "";
    Walk w = walk(p, n);
    while (next(&w)) switch (w.id) {
        case 0xD7: t->number = uintv(w.d, w.size); break;
        case 0x83: t->type = (int)uintv(w.d, w.size); break;
        case 0x86: strv(t->codec, sizeof t->codec, w.d, w.size); break;
        case 0x22B59C: strv(t->lang, sizeof t->lang, w.d, w.size); break;
        case 0x22B59D: strv(bcp, sizeof bcp, w.d, w.size); break;
        case 0x88: t->is_default = (int)uintv(w.d, w.size); break;
        case 0x23E383: t->default_ns = (int64_t)uintv(w.d, w.size); break;
        case 0x56AA: t->delay_ns = (int64_t)uintv(w.d, w.size); break;
        case 0x63A2: free(t->priv); t->priv = malloc((size_t)w.size + 1); if (t->priv) { memcpy(t->priv, w.d, (size_t)w.size); t->privn = (size_t)w.size; } break;
        case 0x6D80: parse_encodings(t, w.d, w.size); break;
        case 0xE0: { Walk v = walk(w.d, w.size); while (next(&v)) switch (v.id) {
            case 0xB0: t->w = (int)uintv(v.d, v.size); break;
            case 0xBA: t->h = (int)uintv(v.d, v.size); break;
            case 0x54B0: t->dw = (int)uintv(v.d, v.size); break;
            case 0x54BA: t->dh = (int)uintv(v.d, v.size); break;
            case 0x54B2: t->dunit = (int)uintv(v.d, v.size); break; } break; }
        case 0xE1: { Walk a = walk(w.d, w.size); while (next(&a)) switch (a.id) {
            case 0xB5: t->rate = floatv(a.d, a.size); break;
            case 0x9F: t->channels = (int)uintv(a.d, a.size); break;
            case 0x6264: t->depth = (int)uintv(a.d, a.size); break; } break; }
    }
    if (bcp[0]) snprintf(t->lang, sizeof t->lang, "%s", bcp);
    if (!strncmp(t->codec, "A_AAC", 5)) t->akind = A_AAC;
    else if (!strcmp(t->codec, "A_AC3") || !strncmp(t->codec, "A_AC3/", 6)) t->akind = A_AC3;
    else if (!strcmp(t->codec, "A_EAC3")) t->akind = A_EAC3;
    else if (!strcmp(t->codec, "A_FLAC") && t->privn >= 42) t->akind = A_FLAC;
    else if (sc_supported(t->codec, t->depth)) t->akind = A_CONVERT;
    if (t->encrypted || t->bad_compression) t->akind = A_NONE;
    f->ntr++;
}

static int is_english(const Track *t) { return !strncmp(t->lang, "en", 2); }

static void nice_audio(const char *codec, char *out, size_t n) {
    const char *s = codec;
    if (!strncmp(codec, "A_DTS", 5)) s = "DTS";
    else if (!strncmp(codec, "A_TRUEHD", 8)) s = "Dolby TrueHD";
    else if (!strncmp(codec, "A_MPEG", 6)) s = "MP3"; /* tried: Apple's player refuses it in this form (CoreMedia -12848) */
    else if (!strncmp(codec, "A_OPUS", 6)) s = "Opus";
    else if (!strncmp(codec, "A_VORBIS", 8)) s = "Vorbis";
    else if (!strncmp(codec, "A_PCM", 5)) s = "PCM";
    snprintf(out, n, "%s", s);
}

/* ---- blocks ---- */
static int64_t vint(const uint8_t *p, size_t n, int *len) {
    int sl = 1;
    if (!n) return -1;
    while (sl <= 8 && !(p[0] & (0x80 >> (sl - 1)))) sl++;
    if (sl > 8 || n < (size_t)sl) return -1;
    uint64_t z = p[0] & (0xff >> sl);
    for (int i = 1; i < sl; i++) z = z << 8 | p[i];
    *len = sl;
    return (int64_t)z;
}

/* The header of a (Simple)Block: track, relative time, flags; returns its length or 0. */
static int block_head(const uint8_t *p, size_t n, uint64_t *track, int *rel, int *flags) {
    int l;
    int64_t t = vint(p, n, &l);
    if (t < 0 || n < (size_t)l + 3) return 0;
    *track = (uint64_t)t; *rel = (int16_t)(p[l] << 8 | p[l + 1]); *flags = p[l + 2];
    return l + 3;
}

/* Splits a laced block into frame sizes; returns the number of frames (0 = damaged), *off = where the first frame starts. */
static int lacing(const uint8_t *p, size_t n, int flags, size_t *off, size_t sizes[256]) {
    int kind = flags >> 1 & 3;
    size_t o = *off;
    if (!kind) { if (n < o) return 0; sizes[0] = n - o; return 1; }
    if (o >= n) return 0;
    int count = p[o++] + 1;
    size_t sum = 0;
    if (kind == 1) {
        for (int i = 0; i < count - 1; i++) {
            size_t s = 0; uint8_t b;
            do { if (o >= n) return 0; b = p[o++]; s += b; } while (b == 255);
            sizes[i] = s; sum += s;
        }
    } else if (kind == 3) {
        int64_t prev = 0;
        for (int i = 0; i < count - 1; i++) {
            int l; int64_t v = vint(p + o, n - o, &l);
            if (v < 0) return 0;
            o += (size_t)l;
            if (i) v = prev + (v - ((1LL << (7 * l - 1)) - 1));
            if (v < 0) return 0;
            sizes[i] = (size_t)v; sum += (size_t)v; prev = v;
        }
    } else {
        if ((n - o) % (size_t)count) return 0;
        for (int i = 0; i < count; i++) sizes[i] = (n - o) / (size_t)count;
        *off = o;
        return count;
    }
    if (o + sum > n) return 0;
    sizes[count - 1] = n - o - sum;
    *off = o;
    return count;
}

static Track *track_by_number(MkvFile *f, uint64_t num) {
    for (int i = 0; i < f->ntr; i++) if (f->tr[i].number == num) return &f->tr[i];
    return NULL;
}

/* ---- sound formats ---- */
static const int aac_rates[13] = { 96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350 };
typedef struct { const uint8_t *p; size_t n; size_t bit; } Bits;
static unsigned bits(Bits *b, int n) {
    unsigned v = 0;
    while (n--) { size_t i = b->bit >> 3; v = v << 1 | (i < b->n ? b->p[i] >> (7 - (b->bit & 7)) & 1 : 0); b->bit++; }
    return v;
}

static void setup_aac(MkvFile *f, Track *t) {
    if (t->privn < 2) { /* old files name the profile instead of carrying the setup bytes */
        int core = (int)(t->rate + .5), idx = 3;
        if (strstr(t->codec, "SBR") && core > 24000) core /= 2;
        for (int i = 0; i < 13; i++) if (aac_rates[i] == core) idx = i;
        int obj = strstr(t->codec, "MAIN") ? 1 : strstr(t->codec, "SSR") ? 3 : strstr(t->codec, "LTP") ? 4 : 2;
        free(t->priv);
        t->priv = malloc(2); t->privn = t->priv ? 2 : 0;
        if (t->priv) { t->priv[0] = (uint8_t)(obj << 3 | idx >> 1); t->priv[1] = (uint8_t)((idx & 1) << 7 | (t->channels > 7 ? 7 : t->channels) << 3); }
    }
    Bits b = { t->priv, t->privn, 0 };
    unsigned obj = bits(&b, 5);
    if (obj == 31) bits(&b, 6);
    unsigned idx = bits(&b, 4);
    f->a_rate = idx == 15 ? (int)bits(&b, 24) : idx < 13 ? aac_rates[idx] : 48000;
    unsigned ch = bits(&b, 4);
    f->a_channels = ch == 7 ? 8 : ch ? (int)ch : t->channels;
    f->a_frame = 1024;
}

static int eac3_frame(const uint8_t *p, size_t n, int *size, int *strmtyp, int *subid, int *fscod, int *blocks, int *acmod, int *lfe, int *bsid) {
    if (n < 6 || p[0] != 0x0B || p[1] != 0x77) return 0;
    Bits b = { p + 2, n - 2, 0 };
    *strmtyp = (int)bits(&b, 2); *subid = (int)bits(&b, 3); *size = (int)(bits(&b, 11) + 1) * 2;
    *fscod = (int)bits(&b, 2);
    int nb = (int)bits(&b, 2);
    *blocks = *fscod == 3 ? 6 : nb == 0 ? 1 : nb == 1 ? 2 : nb == 2 ? 3 : 6;
    *acmod = (int)bits(&b, 3); *lfe = (int)bits(&b, 1); *bsid = (int)bits(&b, 5);
    return *bsid > 10 && *bsid <= 16;
}

static const int ac3_rates[3] = { 48000, 44100, 32000 };
static const int acmod_channels[8] = { 2, 1, 2, 3, 3, 4, 4, 5 };

/* Reads what the MP4 header needs from the first sound frame. 0 = this sound cannot be used. */
static int setup_audio(MkvFile *f) {
    Track *t = &f->tr[f->at];
    const uint8_t *p = f->aframe; size_t n = f->aframen;
    f->a_rate = (int)(t->rate + .5); f->a_channels = t->channels;
    switch (t->akind) {
    case A_AAC: setup_aac(f, t); return t->privn >= 2;
    case A_CONVERT: {
        size_t len = 0;
        sc_close(f->conv);
        f->conv = sc_open(t->codec, t->depth, t->priv, t->privn, f->a_rate, t->channels, p, n);
        const uint8_t *frame = f->conv ? sc_sample_frame(f->conv, &len) : NULL;
        uint8_t *copy = frame ? malloc(len) : NULL;
        if (!copy) return 0;
        memcpy(copy, frame, len);
        free(f->aframe);
        f->aframe = copy; f->aframen = len; /* from here on the film has AC-3 sound */
        int kind = t->akind;
        t->akind = A_AC3;
        int ok = setup_audio(f);
        t->akind = kind;
        return ok;
    }
    case A_AC3: {
        if (n < 7 || p[0] != 0x0B || p[1] != 0x77 || (p[4] >> 6) == 3 || (p[5] >> 3) > 10) return 0;
        f->a_rate = ac3_rates[p[4] >> 6];
        Bits b = { p + 5, n - 5, 8 };
        int acmod = (int)bits(&b, 3);
        if ((acmod & 1) && acmod != 1) bits(&b, 2);
        if (acmod & 4) bits(&b, 2);
        if (acmod == 2) bits(&b, 2);
        f->a_channels = acmod_channels[acmod] + (int)bits(&b, 1);
        f->a_frame = 1536;
        return 1;
    }
    case A_EAC3: {
        int sz, st, sub, fs, bl, ac, lfe, bs, total = 0;
        size_t o = 0;
        if (n > 5 && p[0] == 0x0B && p[1] == 0x77 && (p[5] >> 3) <= 10) { t->akind = A_AC3; return setup_audio(f); }
        while (o < n && eac3_frame(p + o, n - o, &sz, &st, &sub, &fs, &bl, &ac, &lfe, &bs)) {
            if (st != 1 && sub == 0) {
                total += bl * 256;
                if (fs < 3) f->a_rate = ac3_rates[fs];
                f->a_channels = acmod_channels[ac] + lfe;
            }
            o += (size_t)sz;
        }
        f->a_frame = total;
        return total > 0;
    }
    case A_FLAC: {
        const uint8_t *s = t->priv + (memcmp(t->priv, "fLaC", 4) ? 0 : 4);
        f->a_frame = s[4 + 2] << 8 | s[4 + 3]; /* largest block size */
        f->a_rate = s[4 + 10] << 12 | s[4 + 11] << 4 | s[4 + 12] >> 4;
        return f->a_frame > 0 && f->a_rate > 0;
    }
    }
    return 0;
}

/* ---- opening ---- */
static int cmp_seg(const void *a, const void *b) {
    const Seg *x = a, *y = b;
    return x->ns < y->ns ? -1 : x->ns > y->ns;
}

static int parse_cues(MkvFile *f, const uint8_t *p, uint64_t n) {
    Seg *all = NULL; int na = 0, cap = 0;
    Walk w = walk(p, n);
    while (next(&w)) if (w.id == 0xBB) {
        int64_t time = -1, pos = -1;
        Walk c = walk(w.d, w.size);
        while (next(&c)) {
            if (c.id == 0xB3) time = (int64_t)uintv(c.d, c.size);
            if (c.id == 0xB7) {
                uint64_t tn = 0; int64_t cp = -1;
                Walk q = walk(c.d, c.size);
                while (next(&q)) { if (q.id == 0xF7) tn = uintv(q.d, q.size); if (q.id == 0xF1) cp = (int64_t)uintv(q.d, q.size); }
                if (tn == f->tr[f->vt].number) pos = cp;
            }
        }
        if (time < 0 || pos < 0) continue;
        if (na == cap) { cap = cap ? cap * 2 : 1024; Seg *q = realloc(all, sizeof(Seg) * (size_t)cap); if (!q) { free(all); return 0; } all = q; }
        all[na].ns = time * f->scale; all[na].pos = f->seg_start + pos; na++;
    }
    if (!na) { free(all); return 0; }
    qsort(all, (size_t)na, sizeof(Seg), cmp_seg);
    int k = 0;
    for (int i = 0; i < na; i++)
        if (i == 0 || all[i].ns - all[k - 1].ns >= MIN_SEGMENT_NS) all[k++] = all[i];
    double endns = f->duration_ns > 0 ? f->duration_ns : (double)all[k - 1].ns + 10e9;
    /* A very short last piece goes into the one before it. */
    if (k > 1 && endns - (double)all[k - 1].ns < 1e9) k--;
    for (int i = 0; i < k; i++) {
        double e = i + 1 < k ? (double)all[i + 1].ns : endns;
        all[i].seconds = (e - (double)all[i].ns) / 1e9;
        if (all[i].seconds < .1) all[i].seconds = .1;
    }
    all[0].pos = f->first_cluster; /* include what comes before the first picture */
    f->segs = all; f->nsegs = k;
    return 1;
}

/* Finds the first frame of the chosen sound track: its bytes describe the format, its time anchors the sound clock. */
static int find_first_audio(MkvFile *f) {
    int64_t pos = f->first_cluster, ts = 0, limit = pos + 48LL * 1024 * 1024;
    uint32_t id; int64_t size; int h;
    while (pos < f->seg_end && pos < limit && elem(f, pos, &id, &size, &h) == 1) {
        int64_t d = pos + h;
        if (id == 0x1F43B675 || id == 0xA0) { pos = d; continue; }
        if (size < 0) return 0;
        if (id == 0xE7) { uint8_t b[8]; if (size > 8 || rd(f, d, b, size) != size) return 0; ts = (int64_t)uintv(b, (uint64_t)size); }
        if (id == 0xA3 || id == 0xA1) {
            uint8_t b[16]; uint64_t tn; int rel, fl;
            int64_t n = rd(f, d, b, size < 16 ? size : 16);
            if (n > 0 && block_head(b, (size_t)n, &tn, &rel, &fl) && tn == f->tr[f->at].number) {
                Track *t = &f->tr[f->at];
                uint8_t *raw = load(f, d, size, 16 << 20);
                if (!raw) return 0;
                size_t off = (size_t)block_head(raw, (size_t)size, &tn, &rel, &fl), sizes[256];
                if (lacing(raw, (size_t)size, fl, &off, sizes) < 1) { free(raw); return 0; }
                free(f->aframe);
                f->aframen = sizes[0] + (size_t)t->stripn;
                f->aframe = malloc(f->aframen + 1);
                if (f->aframe) { memcpy(f->aframe, t->strip, (size_t)t->stripn); memcpy(f->aframe + t->stripn, raw + off, sizes[0]); }
                free(raw);
                f->a_t0_ns = (ts + rel) * f->scale - t->delay_ns; f->have_t0 = 1;
                return f->aframe != NULL;
            }
        }
        pos = d + size;
    }
    return 0;
}

static MkvFile *fail(MkvFile *f, char *err, size_t n, const char *what) { snprintf(err, n, "%s", what); mkv_close(f); return NULL; }

MkvFile *mkv_open(mkv_read_fn read, void *ctx, char *err, size_t errlen) {
    err[0] = 0;
    MkvFile *f = calloc(1, sizeof *f);
    if (!f) return NULL;
    f->read = read; f->ctx = ctx; f->win = malloc(WINDOW); f->scale = 1000000; f->vt = f->at = -1;
    f->first_cluster = f->cues_pos = -1; f->next_index = -1;
    if (!f->win) return fail(f, err, errlen, "Not enough memory.");
    uint32_t id; int64_t size; int h;
    int r = elem(f, 0, &id, &size, &h);
    if (r == -1 || r == 0) return fail(f, err, errlen, "The film could not be loaded from the server.");
    if (r != 1 || id != 0x1A45DFA3 || size < 0) return fail(f, err, errlen, "The server did not send a video file.");
    int64_t pos = h + size;
    if (elem(f, pos, &id, &size, &h) != 1 || id != 0x18538067) return fail(f, err, errlen, "This .mkv file is damaged.");
    f->seg_start = pos + h;
    f->seg_end = size < 0 ? INT64_MAX : f->seg_start + size;
    pos = f->seg_start;
    int have_tracks = 0;
    uint8_t *cues = NULL; int64_t cuesn = 0;
    while (pos < f->seg_end) {
        r = elem(f, pos, &id, &size, &h);
        if (r != 1) break;
        int64_t d = pos + h;
        if (id == 0x1F43B675) { f->first_cluster = pos; break; }
        if (size < 0) break;
        if (id == 0x114D9B74) { /* SeekHead: where the index is */
            uint8_t *b = load(f, d, size, 1 << 20);
            if (b) {
                Walk w = walk(b, (uint64_t)size);
                while (next(&w)) if (w.id == 0x4DBB) {
                    uint64_t sid = 0; int64_t sp = -1;
                    Walk s = walk(w.d, w.size);
                    while (next(&s)) { if (s.id == 0x53AB) sid = uintv(s.d, s.size); if (s.id == 0x53AC) sp = (int64_t)uintv(s.d, s.size); }
                    if (sid == 0x1C53BB6B && sp >= 0) f->cues_pos = f->seg_start + sp;
                }
                free(b);
            }
        } else if (id == 0x1549A966) {
            uint8_t *b = load(f, d, size, 1 << 20);
            if (b) {
                double dur = 0;
                Walk w = walk(b, (uint64_t)size);
                while (next(&w)) { if (w.id == 0x2AD7B1 && uintv(w.d, w.size)) f->scale = (int64_t)uintv(w.d, w.size); if (w.id == 0x4489) dur = floatv(w.d, w.size); }
                f->duration_ns = dur * (double)f->scale;
                free(b);
            }
        } else if (id == 0x1654AE6B) {
            uint8_t *b = load(f, d, size, 32 << 20);
            if (!b) return fail(f, err, errlen, "The film could not be loaded from the server.");
            Walk w = walk(b, (uint64_t)size);
            while (next(&w)) if (w.id == 0xAE) parse_track(f, w.d, w.size);
            free(b);
            have_tracks = 1;
        } else if (id == 0x1C53BB6B && !cues) {
            cues = load(f, d, size, 32 << 20); cuesn = size;
        }
        pos = d + size;
    }
    if (!have_tracks || f->first_cluster < 0) { free(cues); return fail(f, err, errlen, r == -1 ? "The film could not be loaded from the server." : "This .mkv file is damaged."); }

    /* the picture */
    for (int i = 0; i < f->ntr && f->vt < 0; i++) if (f->tr[i].type == 1) f->vt = i;
    if (f->vt < 0) { free(cues); return fail(f, err, errlen, "This file has no picture."); }
    Track *v = &f->tr[f->vt];
    int avc = !strcmp(v->codec, "V_MPEG4/ISO/AVC"), hevc = !strcmp(v->codec, "V_MPEGH/ISO/HEVC");
    if ((!avc && !hevc) || v->privn < 7 || v->encrypted || v->bad_compression || v->w <= 0 || v->h <= 0) {
        char m[160];
        snprintf(m, sizeof m, "Apple's player can't show this film's picture format (%s).", v->codec);
        free(cues);
        return fail(f, err, errlen, m);
    }

    /* the sound: English first (as in the Android app), then the film's default, then any that Apple can play */
    int naudio = 0, firsta = -1;
    for (int i = 0; i < f->ntr; i++) if (f->tr[i].type == 2) { naudio++; if (firsta < 0) firsta = i; }
    int tried[MAX_TRACKS] = { 0 };
    for (;;) {
        int best = -1, score = -1;
        for (int i = 0; i < f->ntr; i++) {
            Track *t = &f->tr[i];
            if (t->type != 2 || !t->akind || tried[i]) continue;
            int s = (is_english(t) ? 2 : 0) + (t->is_default ? 1 : 0);
            if (s > score) { score = s; best = i; }
        }
        f->at = best;
        if (best < 0) break;
        if (find_first_audio(f) && setup_audio(f)) break;
        tried[best] = 1; f->have_t0 = 0;
        sc_close(f->conv); f->conv = NULL;
    }
    if (f->at < 0 && firsta >= 0) nice_audio(f->tr[firsta].codec, f->silent, sizeof f->silent);

    /* the index */
    if (!cues && f->cues_pos > 0) {
        if (elem(f, f->cues_pos, &id, &size, &h) == 1 && id == 0x1C53BB6B) { cues = load(f, f->cues_pos + h, size, 32 << 20); cuesn = size; }
    }
    int ok = cues && parse_cues(f, cues, (uint64_t)cuesn);
    free(cues);
    if (!ok) return fail(f, err, errlen, "This .mkv file has no index, or the server does not allow jumping inside it, so the iPhone can't play it yet.");

    snprintf(f->summary, sizeof f->summary, "%s %dx%d, sound %s%s %s (%d sound tracks), %d pieces", v->codec, v->w, v->h,
             f->at >= 0 ? f->tr[f->at].codec : "none usable", f->conv ? " (converted)" : "", f->at >= 0 ? f->tr[f->at].lang : f->silent, naudio, f->nsegs);
    return f;
}

void mkv_close(MkvFile *f) {
    if (!f) return;
    for (int i = 0; i < f->ntr; i++) free(f->tr[i].priv);
    sc_close(f->conv);
    free(f->segs); free(f->aframe); free(f->win); free(f);
}

int mkv_segment_count(const MkvFile *f) { return f->nsegs; }
double mkv_duration(const MkvFile *f) { double d = 0; for (int i = 0; i < f->nsegs; i++) d += f->segs[i].seconds; return d; }
const char *mkv_summary(const MkvFile *f) { return f->summary; }
const char *mkv_silent_codec(const MkvFile *f) { return f->silent; }

/* ---- playlist ---- */
int mkv_playlist(const MkvFile *f, char **out, size_t *len) {
    Buf b = { 0 };
    char l[128];
    double max = 1;
    for (int i = 0; i < f->nsegs; i++) if (f->segs[i].seconds > max) max = f->segs[i].seconds;
    snprintf(l, sizeof l, "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:%d\n", (int)ceil(max));
    put(&b, l, strlen(l));
    static const char head[] = "#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-INDEPENDENT-SEGMENTS\n#EXT-X-MAP:URI=\"init.mp4\"\n";
    put(&b, head, strlen(head));
    for (int i = 0; i < f->nsegs; i++) {
        snprintf(l, sizeof l, "#EXTINF:%.5f,\nseg-%d.m4s\n", f->segs[i].seconds, i);
        put(&b, l, strlen(l));
    }
    put(&b, "#EXT-X-ENDLIST\n", 15);
    if (b.bad) { free(b.p); return -1; }
    *out = (char *)b.p; *len = b.n;
    return 0;
}

/* ---- MP4 header ---- */
static void matrix(Buf *b) { w32(b, 0x10000); wz(b, 12); w32(b, 0x10000); wz(b, 12); w32(b, 0x40000000); }

static void trak_head(Buf *b, int id, int w, int h, int audio) {
    size_t t = fullbox(b, "tkhd", 0, 3);
    wz(b, 8); w32(b, (uint32_t)id); wz(b, 8); wz(b, 8); w16(b, 0); w16(b, audio ? 1 : 0); w16(b, audio ? 0x100 : 0); w16(b, 0);
    matrix(b); w32(b, (uint32_t)w << 16); w32(b, (uint32_t)h << 16);
    end(b, t);
}
static void mdhd(Buf *b, uint32_t scale, const char *lang) {
    size_t t = fullbox(b, "mdhd", 0, 0);
    wz(b, 8); w32(b, scale); w32(b, 0);
    unsigned l = 0x55C4; /* "und" */
    if (strlen(lang) == 3 && lang[0] >= 'a' && lang[1] >= 'a' && lang[2] >= 'a') l = (unsigned)(lang[0] - 0x60) << 10 | (unsigned)(lang[1] - 0x60) << 5 | (unsigned)(lang[2] - 0x60);
    w16(b, l); w16(b, 0);
    end(b, t);
}
static void hdlr(Buf *b, const char *type) {
    size_t t = fullbox(b, "hdlr", 0, 0);
    w32(b, 0); put(b, type, 4); wz(b, 12); put(b, "StreamBros", 11);
    end(b, t);
}
static void empty_tables(Buf *b) {
    size_t t = fullbox(b, "stts", 0, 0); w32(b, 0); end(b, t);
    t = fullbox(b, "stsc", 0, 0); w32(b, 0); end(b, t);
    t = fullbox(b, "stsz", 0, 0); w32(b, 0); w32(b, 0); end(b, t);
    t = fullbox(b, "stco", 0, 0); w32(b, 0); end(b, t);
}
static void dinf(Buf *b) {
    size_t a = box(b, "dinf"), t = fullbox(b, "dref", 0, 0);
    w32(b, 1);
    size_t u = fullbox(b, "url ", 0, 1); end(b, u);
    end(b, t); end(b, a);
}
static void esds(Buf *b, unsigned oti, const uint8_t *cfg, size_t n) {
    size_t t = fullbox(b, "esds", 0, 0);
    size_t dsi = n ? n + 2 : 0, dcd = 13 + dsi, es = 3 + dcd + 2 + 3;
    w8(b, 3); w8(b, (unsigned)es); w16(b, 0); w8(b, 0);
    w8(b, 4); w8(b, (unsigned)dcd); w8(b, oti); w8(b, 0x15); wz(b, 3); w32(b, 0); w32(b, 0);
    if (n) { w8(b, 5); w8(b, (unsigned)n); put(b, cfg, n); }
    w8(b, 6); w8(b, 1); w8(b, 2);
    end(b, t);
}

static void audio_entry(const MkvFile *f, Buf *b) {
    const Track *t = &f->tr[f->at];
    const uint8_t *p = f->aframe;
    int kind = t->akind == A_CONVERT ? A_AC3 : t->akind;
    size_t e = box(b, kind == A_AC3 ? "ac-3" : t->akind == A_EAC3 ? "ec-3" : t->akind == A_FLAC ? "fLaC" : "mp4a");
    wz(b, 6); w16(b, 1); wz(b, 8); w16(b, (unsigned)f->a_channels); w16(b, 16); w32(b, 0); w32(b, f->a_rate < 65536 ? (uint32_t)f->a_rate << 16 : 0);
    if (t->akind == A_AAC) esds(b, 0x40, t->priv, t->privn > 100 ? 100 : t->privn);
    else if (t->akind == A_FLAC) {
        const uint8_t *s = t->priv; size_t n = t->privn;
        if (!memcmp(s, "fLaC", 4)) { s += 4; n -= 4; }
        size_t d = fullbox(b, "dfLa", 0, 0);
        w8(b, 0x80); put(b, s + 1, 37 < n - 1 ? 37 : n - 1); /* only STREAMINFO, marked as the last block */
        end(b, d);
    } else if (kind == A_AC3) {
        size_t d = box(b, "dac3");
        unsigned fscod = p[4] >> 6, br = (p[4] & 0x3f) >> 1, bsid = p[5] >> 3, bsmod = p[5] & 7;
        Bits q = { p + 5, f->aframen - 5, 8 };
        unsigned acmod = bits(&q, 3);
        if ((acmod & 1) && acmod != 1) bits(&q, 2);
        if (acmod & 4) bits(&q, 2);
        if (acmod == 2) bits(&q, 2);
        unsigned lfe = bits(&q, 1);
        uint32_t v = fscod << 22 | bsid << 17 | bsmod << 14 | acmod << 11 | lfe << 10 | br << 5;
        w8(b, v >> 16); w16(b, v & 0xffff);
        end(b, d);
    } else {
        /* one independent stream (substream 0), plus its dependent ones when there are any */
        int sz, st, sub, fs, bl, ac, lfe, bs, dep = 0, total = 0, blocks = 0, F = 0, S = 0, A = 0, L = 0;
        size_t o = 0;
        while (o < f->aframen && eac3_frame(p + o, f->aframen - o, &sz, &st, &sub, &fs, &bl, &ac, &lfe, &bs)) {
            if (st != 1 && sub == 0) { if (!total) { F = fs; S = bs; A = ac; L = lfe; } blocks += bl; } else if (st == 1) dep = 1;
            total += sz; o += (size_t)sz;
        }
        unsigned kbps = blocks ? (unsigned)((double)total * 8 * f->a_rate / (blocks * 256) / 1000) : 0;
        size_t d = box(b, "dec3");
        w16(b, (kbps & 0x1fff) << 3);
        uint32_t v = (uint32_t)F << 22 | (uint32_t)S << 17 | (uint32_t)A << 9 | (uint32_t)L << 8 | (uint32_t)(dep ? 1 : 0) << 1;
        w8(b, v >> 16); w16(b, v & 0xffff);
        if (dep) w8(b, 0); /* channel locations of the extra stream: not stated */
        end(b, d);
    }
    end(b, e);
}

int mkv_init_segment(const MkvFile *f, uint8_t **out, size_t *len) {
    Buf B = { 0 }, *b = &B;
    const Track *v = &f->tr[f->vt];
    int hevc = !strcmp(v->codec, "V_MPEGH/ISO/HEVC");
    size_t t = box(b, "ftyp"); put(b, "iso6", 4); w32(b, 1); put(b, "iso6mp41hlsf", 12); end(b, t);
    size_t moov = box(b, "moov");
    t = fullbox(b, "mvhd", 0, 0); wz(b, 8); w32(b, 1000); w32(b, 0); w32(b, 0x10000); w16(b, 0x100); wz(b, 10); matrix(b); wz(b, 24); w32(b, 3); end(b, t);

    /* shape of the picture: wide-screen films stored with non-square pixels */
    uint64_t sarw = 1, sarh = 1;
    if (v->dw > 0 && v->dh > 0 && v->dunit != 4) {
        sarw = (uint64_t)v->dw * (uint64_t)v->h; sarh = (uint64_t)v->dh * (uint64_t)v->w;
        double ratio = (double)sarw / (double)sarh;
        if (ratio > .995 && ratio < 1.005) sarw = sarh = 1;
        uint64_t x = sarw, y = sarh; while (y) { uint64_t m = x % y; x = y; y = m; }
        sarw /= x; sarh /= x;
    }
    size_t trak = box(b, "trak");
    trak_head(b, 1, (int)((uint64_t)v->w * sarw / sarh), v->h, 0);
    size_t mdia = box(b, "mdia"); mdhd(b, VSCALE, "und"); hdlr(b, "vide");
    size_t minf = box(b, "minf"); t = fullbox(b, "vmhd", 0, 1); wz(b, 8); end(b, t); dinf(b);
    size_t stbl = box(b, "stbl"); size_t stsd = fullbox(b, "stsd", 0, 0); w32(b, 1);
    size_t e = box(b, hevc ? "hvc1" : "avc1");
    wz(b, 6); w16(b, 1); wz(b, 16); w16(b, (unsigned)v->w); w16(b, (unsigned)v->h); w32(b, 0x480000); w32(b, 0x480000); w32(b, 0); w16(b, 1); wz(b, 32); w16(b, 24); w16(b, 0xffff);
    t = box(b, hevc ? "hvcC" : "avcC"); put(b, v->priv, v->privn); end(b, t);
    if (sarw != sarh) { t = box(b, "pasp"); w32(b, (uint32_t)sarw); w32(b, (uint32_t)sarh); end(b, t); }
    end(b, e); end(b, stsd); empty_tables(b); end(b, stbl); end(b, minf); end(b, mdia); end(b, trak);

    if (f->at >= 0) {
        trak = box(b, "trak");
        trak_head(b, 2, 0, 0, 1);
        mdia = box(b, "mdia"); mdhd(b, (uint32_t)f->a_rate, f->tr[f->at].lang); hdlr(b, "soun");
        minf = box(b, "minf"); t = fullbox(b, "smhd", 0, 0); wz(b, 4); end(b, t); dinf(b);
        stbl = box(b, "stbl"); stsd = fullbox(b, "stsd", 0, 0); w32(b, 1);
        audio_entry(f, b);
        end(b, stsd); empty_tables(b); end(b, stbl); end(b, minf); end(b, mdia); end(b, trak);
    }
    size_t mvex = box(b, "mvex");
    for (int i = 1; i <= (f->at >= 0 ? 2 : 1); i++) { t = fullbox(b, "trex", 0, 0); w32(b, (uint32_t)i); w32(b, 1); wz(b, 12); end(b, t); }
    end(b, mvex); end(b, moov);
    if (B.bad) { free(B.p); return -1; }
    *out = B.p; *len = B.n;
    return 0;
}

/* ---- pieces ---- */
static int add_sample(Samples *s, size_t at, size_t len, int64_t ns, int key) {
    if (s->n == s->cap) { int c = s->cap ? s->cap * 2 : 512; Sample *q = realloc(s->s, sizeof(Sample) * (size_t)c); if (!q) return 0; s->s = q; s->cap = c; }
    Sample x = { at, len, ns, key };
    s->s[s->n++] = x;
    return 1;
}
static int cmp_i64(const void *a, const void *b) { int64_t x = *(const int64_t *)a, y = *(const int64_t *)b; return x < y ? -1 : x > y; }
static int64_t to_scale(int64_t ns, int64_t scale) { return (int64_t)floor((double)ns * (double)scale / 1e9 + .5); }

typedef struct { Buf *b; Samples *s; } SoundOut;
static int converted(void *ctx, const uint8_t *data, size_t len, int64_t at) {
    SoundOut *o = ctx;
    size_t a0 = o->b->n;
    put(o->b, data, len);
    return !o->b->bad && add_sample(o->s, a0, len, at, 1) ? 0 : -1; /* the time is already a sample number here */
}

int mkv_segment(MkvFile *f, int index, uint8_t **out, size_t *len) {
    if (index < 0 || index >= f->nsegs) return -1;
    int64_t stop_ns = index + 1 < f->nsegs ? f->segs[index + 1].ns : INT64_MAX;
    int64_t pos, ts = 0, half = f->scale / 2;
    int started;
    if (f->next_index == index) { pos = f->next_pos; ts = f->next_cluster_ts; started = 1; }
    else { pos = f->segs[index].pos; started = index == 0; if (f->conv) sc_reset(f->conv); }
    f->next_index = -1;
    Track *vt = &f->tr[f->vt], *at = f->at >= 0 ? &f->tr[f->at] : NULL;
    Buf vd = { 0 }, ad = { 0 };
    Samples vs = { 0 }, as = { 0 };
    SoundOut conv_out = { &ad, &as };
    int rc = 0, group_key = 1;
    int64_t group_pos = 0;
    uint32_t id; int64_t size; int h;
    while (pos < f->seg_end) {
        int r = elem(f, pos, &id, &size, &h);
        if (r == 0) break;
        if (r < 0) { rc = r == -1 || !vs.n ? -1 : 0; break; }
        int64_t d = pos + h;
        if (id == 0x1F43B675) { pos = d; continue; }
        if (size < 0) { rc = vs.n ? 0 : -1; break; }
        if (id == 0xE7) {
            uint8_t b[8];
            if (size > 8 || rd(f, d, b, size) != size) { rc = -1; break; }
            ts = (int64_t)uintv(b, (uint64_t)size);
        } else if (id == 0xA0) { /* BlockGroup: a picture that refers to no other one is a starting point */
            group_key = 1; group_pos = pos;
            for (int64_t q = d; q < d + size;) {
                uint32_t i2; int64_t s2; int h2;
                if (elem(f, q, &i2, &s2, &h2) != 1 || s2 < 0) break;
                if (i2 == 0xFB) { group_key = 0; break; }
                q += h2 + s2;
                if (i2 == 0xA1 && s2 > WINDOW / 2) { /* do not run past a big picture just to look */
                    if (q < d + size && elem(f, q, &i2, &s2, &h2) == 1 && i2 == 0xFB) group_key = 0;
                    break;
                }
            }
            pos = d; continue;
        } else if (id == 0xA3 || id == 0xA1) {
            uint8_t hb[16]; uint64_t tn; int rel, fl;
            int64_t hn = rd(f, d, hb, size < 16 ? size : 16);
            int bh = hn > 0 ? block_head(hb, (size_t)hn, &tn, &rel, &fl) : 0;
            if (hn < 0) { rc = -1; break; }
            Track *t = bh ? track_by_number(f, tn) : NULL;
            if (t && (t == vt || t == at)) {
                int64_t ns = (ts + rel) * f->scale;
                int key = id == 0xA3 ? fl >> 7 & 1 : group_key;
                /* A frame the index points at is a starting point even when the file does not flag it as one: without this a
                   piece of such a film had no end and the whole film was read (2026-12-22). */
                if (t == vt && !key && (llabs(ns - stop_ns) <= half || (!started && llabs(ns - f->segs[index].ns) <= half))) key = 1;
                if (t == vt && !key && stop_ns != INT64_MAX && ns > stop_ns + 20000000000LL) key = 1; /* the index is wrong: cut anyway */
                if (t == vt && key) {
                    if (ns >= stop_ns - half) { f->next_index = index + 1; f->next_pos = id == 0xA3 ? pos : group_pos; f->next_cluster_ts = ts; break; }
                    if (!started && ns >= f->segs[index].ns - half) started = 1;
                }
                if (t == at) ns -= t->delay_ns;
                if (started && t == at && f->conv) {
                    size_t off = (size_t)bh, sizes[256];
                    uint8_t *raw = load(f, d, size, 64 << 20);
                    if (!raw) { rc = -1; break; }
                    int n = lacing(raw, (size_t)size, fl, &off, sizes);
                    int64_t step = n > 1 ? t->default_ns : 0;
                    for (int i = 0; i < n && !rc; i++) {
                        const uint8_t *p = raw + off;
                        uint8_t *whole = NULL;
                        if (t->stripn && (whole = malloc(sizes[i] + (size_t)t->stripn))) { memcpy(whole, t->strip, (size_t)t->stripn); memcpy(whole + t->stripn, p, sizes[i]); p = whole; }
                        if (sc_packet(f->conv, p, sizes[i] + (whole ? (size_t)t->stripn : 0), ns + i * step + TIME_OFFSET_NS, converted, &conv_out) < 0) rc = -1;
                        off += sizes[i];
                        free(whole);
                    }
                    free(raw);
                    if (rc) break;
                } else if (started) {
                    Buf *o = t == vt ? &vd : &ad;
                    size_t off = (size_t)bh, sizes[256];
                    int64_t body = size - bh;
                    if (!(fl & 6)) { /* one frame: straight into the piece */
                        size_t a0 = o->n;
                        put(o, t->strip, (size_t)t->stripn);
                        need(o, (size_t)body);
                        if (o->bad || rd(f, d + bh, o->p + o->n, body) != body) { rc = -1; break; }
                        o->n += (size_t)body;
                        if (!add_sample(t == vt ? &vs : &as, a0, o->n - a0, ns, key)) { rc = -1; break; }
                    } else {
                        uint8_t *raw = load(f, d, size, 64 << 20);
                        int n = raw ? lacing(raw, (size_t)size, fl, &off, sizes) : 0;
                        if (!raw) { rc = -1; break; }
                        int64_t step = t->default_ns ? t->default_ns : t == at && f->a_rate ? (int64_t)f->a_frame * 1000000000LL / f->a_rate : 0;
                        for (int i = 0; i < n; i++) {
                            size_t a0 = o->n;
                            put(o, t->strip, (size_t)t->stripn); put(o, raw + off, sizes[i]); off += sizes[i];
                            if (!add_sample(t == vt ? &vs : &as, a0, o->n - a0, ns + i * step, key)) { rc = -1; break; }
                        }
                        free(raw);
                        if (rc) break;
                    }
                }
            }
        } else if (id == 0x1C53BB6B && index == f->nsegs - 1) break; /* the index after the last piece */
        pos = d + size;
    }
    if (rc >= 0 && f->conv && index == f->nsegs - 1 && sc_finish(f->conv, converted, &conv_out) < 0) rc = -1;
    if (rc < 0 || vd.bad || ad.bad || !vs.n) { free(vd.p); free(ad.p); free(vs.s); free(as.s); return -1; }

    /* picture: decode times are the display times in order, a fixed lead earlier */
    int64_t *order = malloc(sizeof(int64_t) * (size_t)vs.n);
    Buf B = { 0 }, *b = &B;
    if (!order) { free(vd.p); free(ad.p); free(vs.s); free(as.s); return -1; }
    for (int i = 0; i < vs.n; i++) order[i] = to_scale(vs.s[i].ns + TIME_OFFSET_NS, VSCALE);
    qsort(order, (size_t)vs.n, sizeof(int64_t), cmp_i64);
    int64_t lead = to_scale(DECODE_LEAD_NS, VSCALE);
    int64_t vlast = vt->default_ns ? to_scale(vt->default_ns, VSCALE) : vs.n > 1 ? order[vs.n - 1] - order[vs.n - 2] : 3600;
    if (vlast <= 0 || vlast > 10 * VSCALE) vlast = 3600;

    size_t t = box(b, "styp"); put(b, "msdh", 4); w32(b, 0); put(b, "msdhmsix", 8); end(b, t);
    size_t moof_at = b->n, moof = box(b, "moof");
    t = fullbox(b, "mfhd", 0, 0); w32(b, (uint32_t)index + 1); end(b, t);
    size_t traf = box(b, "traf");
    t = fullbox(b, "tfhd", 0, 0x20000); w32(b, 1); end(b, t);
    t = fullbox(b, "tfdt", 1, 0); w64(b, (uint64_t)(order[0] - lead)); end(b, t);
    t = fullbox(b, "trun", 1, 0xF01); w32(b, (uint32_t)vs.n);
    size_t voff = b->n; w32(b, 0);
    for (int i = 0; i < vs.n; i++) {
        int64_t dur = i + 1 < vs.n ? order[i + 1] - order[i] : vlast;
        w32(b, (uint32_t)dur); w32(b, (uint32_t)vs.s[i].len); w32(b, vs.s[i].key ? 0x02000000 : 0x01010000);
        w32(b, (uint32_t)(int32_t)(to_scale(vs.s[i].ns + TIME_OFFSET_NS, VSCALE) - (order[i] - lead)));
    }
    end(b, t); end(b, traf);
    free(order);

    size_t aoff = 0;
    if (as.n) {
        /* sound: Matroska rounds times to 1 ms; the exact sample number is worked out from the frame length */
        int64_t rate = f->a_rate, fl = f->a_frame;
        int64_t *at_s = malloc(sizeof(int64_t) * (size_t)as.n);
        if (!at_s) { free(B.p); free(vd.p); free(ad.p); free(vs.s); free(as.s); return -1; }
        int64_t t0 = to_scale(f->a_t0_ns + TIME_OFFSET_NS, rate), tol = rate * 3 / 1000 + to_scale(f->scale, rate);
        for (int i = 0; i < as.n; i++) {
            if (f->conv) { at_s[i] = as.s[i].ns; continue; }
            int64_t raw = to_scale(as.s[i].ns + TIME_OFFSET_NS, rate);
            int64_t k = (int64_t)floor((double)(raw - t0) / (double)fl + .5), snapped = t0 + k * fl;
            int64_t x = llabs(snapped - raw) <= tol ? snapped : raw;
            if (i && x <= at_s[i - 1]) x = at_s[i - 1] + fl; /* laced or doubled times */
            at_s[i] = x;
        }
        traf = box(b, "traf");
        t = fullbox(b, "tfhd", 0, 0x20000); w32(b, 2); end(b, t);
        t = fullbox(b, "tfdt", 1, 0); w64(b, (uint64_t)at_s[0]); end(b, t);
        t = fullbox(b, "trun", 0, 0x701); w32(b, (uint32_t)as.n);
        aoff = b->n; w32(b, 0);
        for (int i = 0; i < as.n; i++) {
            w32(b, (uint32_t)(i + 1 < as.n ? at_s[i + 1] - at_s[i] : fl)); w32(b, (uint32_t)as.s[i].len); w32(b, 0x02000000);
        }
        end(b, t); end(b, traf);
        free(at_s);
    }
    end(b, moof);
    size_t mdat = box(b, "mdat");
    set32(b, voff, (uint32_t)(b->n - moof_at));
    if (aoff) set32(b, aoff, (uint32_t)(b->n - moof_at + vd.n));
    put(b, vd.p, vd.n); free(vd.p);
    put(b, ad.p, ad.n); free(ad.p);
    end(b, mdat);
    free(vs.s); free(as.s);
    if (B.bad) { free(B.p); return -1; }
    *out = B.p; *len = B.n;
    return 0;
}
