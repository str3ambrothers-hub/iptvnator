/* Desktop test for dtsconv.c: test_main <file-or-http-url> <out.mkv> [channels] [start_ms] */
#include "dtsconv.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static int rd(void *o, uint8_t *b, int n) { return (int)fread(b, 1, (size_t)n, (FILE *)o); }
static int wr(void *o, const uint8_t *b, int n) { return fwrite(b, 1, (size_t)n, (FILE *)o) == (size_t)n ? 0 : -1; }

int main(int argc, char **argv) {
    if (argc < 3) return 2;
    dts_init();
    DtsJob job;
    memset(&job, 0, sizeof job);
    int http = strncmp(argv[1], "http://", 7) == 0;
    FILE *in = http ? NULL : fopen(argv[1], "rb");
    DtsIO inio = { rd, NULL, in };
    int r = dts_probe(&job, http ? argv[1] : NULL, "StreamBros-test", &inio);
    printf("probe: %d audio=%s summary=[%s] message=[%s]\n", r, job.audio, job.summary, job.message);
    if (in) rewind(in);
    FILE *out = fopen(argv[2], "wb");
    DtsIO outio = { NULL, wr, out };
    r = dts_convert(&job, http ? argv[1] : NULL, "StreamBros-test", &inio, &outio, argc > 3 ? atoi(argv[3]) : 2, argc > 4 ? atoll(argv[4]) : 0);
    fclose(out);
    printf("convert: %d summary=[%s] message=[%s]\n", r, job.summary, job.message);
    return r < 0;
}
