/* StreamBros for iPhone: turns film sound Apple's player cannot decode (DTS, TrueHD, MP3, Opus, Vorbis, PCM) into Dolby
 * Digital (AC-3), with FFmpeg's LGPL libraries. This file, soundconv.c and FFmpeg are the separate, replaceable framework
 * StreamBrosSound; the app only uses the functions below. */
#ifndef SOUNDCONV_H
#define SOUNDCONV_H

#include <stddef.h>
#include <stdint.h>

#define SC_API __attribute__((visibility("default")))
#define SC_RATE 48000  /* what comes out: always 48 kHz ... */
#define SC_FRAME 1536  /* ... in frames of this many samples */

typedef struct SoundConv SoundConv;

/* One finished AC-3 frame; at = the number of its first sample (48 kHz). Return 0, or <0 to stop. */
typedef int (*sc_frame_fn)(void *ctx, const uint8_t *data, size_t len, int64_t at);

/* Matroska codec name ("A_DTS", "A_TRUEHD", "A_MPEG/L3", ...). 1 = this can be converted. */
SC_API int sc_supported(const char *codec, int bit_depth);
/* first = the track's first packet (tells the real channel count). NULL = cannot be converted. */
SC_API SoundConv *sc_open(const char *codec, int bit_depth, const uint8_t *setup, size_t setup_len, int rate, int channels,
                          const uint8_t *first, size_t first_len);
SC_API void sc_close(SoundConv *s);
/* A silent AC-3 frame of the kind that comes out (describes the format). */
SC_API const uint8_t *sc_sample_frame(const SoundConv *s, size_t *len);
/* The next packet comes from another place in the film. */
SC_API void sc_reset(SoundConv *s);
/* One packet, starting at ns. A damaged packet is skipped. <0 only when out() stopped or memory ran out. */
SC_API int sc_packet(SoundConv *s, const uint8_t *data, size_t len, int64_t ns, sc_frame_fn out, void *ctx);
/* The end of the film: what is left, filled up with silence. */
SC_API int sc_finish(SoundConv *s, sc_frame_fn out, void *ctx);

#endif
