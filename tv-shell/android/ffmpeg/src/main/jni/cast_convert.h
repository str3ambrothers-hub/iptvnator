/* StreamBros phone app: sound conversion for casting (see cast_convert.c). */
#ifndef CAST_CONVERT_H
#define CAST_CONVERT_H

/* Reads up to len bytes; returns the count, 0 at the end, negative on error. */
typedef int (*cc_read_fn)(void *opaque, unsigned char *buf, int len);
/* Writes len bytes; returns 0, or negative when the receiver has gone. */
typedef int (*cc_write_fn)(void *opaque, const unsigned char *buf, int len);

/* Name of the main sound track's codec ("dts", "aac", ...) in name_out; returns 0 or a negative error. */
int cc_audio_codec(cc_read_fn read, void *opaque, char *name_out, int name_len);

/* 1 when TVs commonly cannot play this codec, so casting should convert it. */
int cc_needs_conversion(const char *codec);

/* Copies the video, converts the main sound track to AAC stereo, writes MPEG-TS. Blocks until the end,
 * an error, or *cancel becoming non-zero. Returns 0 or a negative error (reason in err). */
int cc_convert(cc_read_fn read, cc_write_fn write, void *opaque, volatile int *cancel, char *err, int err_len);

#endif
