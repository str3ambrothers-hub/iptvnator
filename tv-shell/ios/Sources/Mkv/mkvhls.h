/* StreamBros for iPhone: repackages a Matroska (.mkv) film as fragmented MP4 pieces for Apple's player (HLS).
 * Nothing is decoded or re-encoded: the picture and sound data are copied as they are. Own code, plain C, no libraries. */
#ifndef MKVHLS_H
#define MKVHLS_H

#include <stddef.h>
#include <stdint.h>

/* Reads up to len bytes at offset off. Returns the number of bytes (fewer than len only at the end of the file), <0 = error. */
typedef int64_t (*mkv_read_fn)(void *ctx, int64_t off, uint8_t *buf, int64_t len);

typedef struct MkvFile MkvFile;

/* Reads the track list and the index. NULL on failure, then err says why (plain English, for the viewer). */
MkvFile *mkv_open(mkv_read_fn read, void *ctx, char *err, size_t errlen);
void mkv_close(MkvFile *f);

int mkv_segment_count(const MkvFile *f);
double mkv_duration(const MkvFile *f);                 /* seconds */
const char *mkv_summary(const MkvFile *f);             /* e.g. "V_MPEG4/ISO/AVC 1920x1080, sound A_AC3 eng (2 sound tracks)" */
const char *mkv_silent_codec(const MkvFile *f);        /* "" or the sound format Apple cannot play when the film has no other */

/* Results are malloc'ed; the caller frees them. 0 = ok, <0 = read error or damaged file. */
int mkv_playlist(const MkvFile *f, char **out, size_t *len);
int mkv_init_segment(const MkvFile *f, uint8_t **out, size_t *len);
int mkv_segment(MkvFile *f, int index, uint8_t **out, size_t *len);

#endif
