/* JNI side of cast_convert.c: org.tvshell.iptvnator.ffmpeg.CastConvert (phone app only). */
#include <jni.h>
#include <string.h>
#include "cast_convert.h"

#define CHUNK 65536

struct io {
    JNIEnv *env;
    jobject in, out;
    jbyteArray buf;
    jmethodID read, write;
};

static int jread(void *o, unsigned char *b, int len) {
    struct io *io = o;
    JNIEnv *env = io->env;
    if (len > CHUNK) len = CHUNK;
    jint n = (*env)->CallIntMethod(env, io->in, io->read, io->buf, 0, len);
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); return -1; }
    if (n <= 0) return 0;
    (*env)->GetByteArrayRegion(env, io->buf, 0, n, (jbyte *) b);
    return n;
}

static int jwrite(void *o, const unsigned char *b, int len) {
    struct io *io = o;
    JNIEnv *env = io->env;
    while (len > 0) {
        int n = len > CHUNK ? CHUNK : len;
        (*env)->SetByteArrayRegion(env, io->buf, 0, n, (const jbyte *) b);
        (*env)->CallVoidMethod(env, io->out, io->write, io->buf, 0, n);
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); return -1; }
        b += n;
        len -= n;
    }
    return 0;
}

static int setup(JNIEnv *env, struct io *io, jobject in, jobject out) {
    memset(io, 0, sizeof *io);
    io->env = env;
    io->in = in;
    io->out = out;
    io->buf = (*env)->NewByteArray(env, CHUNK);
    if (!io->buf) return -1;
    jclass ic = (*env)->FindClass(env, "java/io/InputStream");
    io->read = (*env)->GetMethodID(env, ic, "read", "([BII)I");
    if (out) {
        jclass oc = (*env)->FindClass(env, "java/io/OutputStream");
        io->write = (*env)->GetMethodID(env, oc, "write", "([BII)V");
    }
    return io->read ? 0 : -1;
}

JNIEXPORT jstring JNICALL
Java_org_tvshell_iptvnator_ffmpeg_CastConvert_nAudioCodec(JNIEnv *env, jclass cls, jobject in) {
    struct io io;
    char name[64];
    if (setup(env, &io, in, NULL) < 0) return NULL;
    int r = cc_audio_codec(jread, &io, name, sizeof name);
    return r < 0 || !name[0] ? NULL : (*env)->NewStringUTF(env, name);
}

JNIEXPORT jstring JNICALL
Java_org_tvshell_iptvnator_ffmpeg_CastConvert_nConvert(JNIEnv *env, jclass cls, jobject in, jobject out) {
    struct io io;
    char err[256];
    if (setup(env, &io, in, out) < 0) return (*env)->NewStringUTF(env, "setup failed");
    int r = cc_convert(jread, jwrite, &io, NULL, err, sizeof err);
    return r < 0 ? (*env)->NewStringUTF(env, err[0] ? err : "conversion failed") : NULL;
}
