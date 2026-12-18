/* StreamBros phone cast: turns the first sound track of a film (DTS, TrueHD) into Dolby Digital (AC3) with FFmpeg's
 * LGPL libraries, copies the picture unchanged and writes a live Matroska (MKV) stream. Plain C, no JNI, no Android. */
#ifndef DTSCONV_H
#define DTSCONV_H

#include <stddef.h>
#include <stdint.h>

typedef struct DtsIO {
    int (*read)(void *opaque, uint8_t *buf, int size);        /* >0 bytes, 0 = end, <0 = error */
    int (*write)(void *opaque, const uint8_t *buf, int size); /* 0 = ok, <0 = error */
    void *opaque;
} DtsIO;

typedef struct DtsJob {
    volatile int cancel;      /* set to 1 from another thread to stop */
    char message[512];        /* the last warning/error text, no web addresses */
    char summary[256];        /* what was found / what is sent, e.g. "video h264 1920x1080, audio dts 48000 Hz 5.1(side)" */
    char audio[32];           /* codec name of the first sound track, e.g. "dts" */
} DtsJob;

/* Call once before anything else (sets the FFmpeg log callback). */
void dts_init(void);

/* Reads the film's track list. url (plain http://) or in (custom reader, url NULL). 0 = ok, then job->audio and
 * job->summary are set; otherwise job->message says why. */
int dts_probe(DtsJob *job, const char *url, const char *user_agent, const DtsIO *in);

/* Converts until the end, an error or job->cancel. out_channels 2 (stereo, 256 kbit/s) or 6 (5.1, 448 kbit/s).
 * start_ms > 0 starts at that time in the film (only for a url FFmpeg opens itself). Returns 0 at the end of the film, otherwise a negative value and job->message. */
int dts_convert(DtsJob *job, const char *url, const char *user_agent, const DtsIO *in, const DtsIO *out,
                int out_channels, long long start_ms);

#endif
