/* JNI glue for dtsconv.c: org.tvshell.iptvnator.server.DtsNative */
#include <jni.h>
#include <stdlib.h>
#include <string.h>

#include "dtsconv.h"

typedef struct JniIO {
    JNIEnv *env;
    jobject in, out;
    jbyteArray arr;
    jint cap;
    jmethodID read, write;
} JniIO;

static int jni_read(void *o, uint8_t *buf, int size) {
    JniIO *io = (JniIO *)o;
    JNIEnv *env = io->env;
    if (size > io->cap) size = io->cap;
    jint n = (*env)->CallIntMethod(env, io->in, io->read, io->arr, 0, (jint)size);
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); return -1; }
    if (n < 0) return 0; /* end of the stream */
    if (n > 0) (*env)->GetByteArrayRegion(env, io->arr, 0, n, (jbyte *)buf);
    return n;
}

static int jni_write(void *o, const uint8_t *buf, int size) {
    JniIO *io = (JniIO *)o;
    JNIEnv *env = io->env;
    int done = 0;
    while (done < size) {
        int n = size - done > io->cap ? io->cap : size - done;
        (*env)->SetByteArrayRegion(env, io->arr, 0, n, (const jbyte *)(buf + done));
        (*env)->CallVoidMethod(env, io->out, io->write, io->arr, 0, (jint)n);
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); return -1; }
        done += n;
    }
    return 0;
}

static int setup(JNIEnv *env, JniIO *io, jobject in, jobject out) {
    memset(io, 0, sizeof *io);
    io->env = env;
    io->cap = 32768;
    jbyteArray arr = (*env)->NewByteArray(env, io->cap);
    if (!arr) return -1;
    io->arr = arr;
    if (in) {
        jclass c = (*env)->GetObjectClass(env, in);
        io->read = (*env)->GetMethodID(env, c, "read", "([BII)I");
        io->in = in;
    }
    if (out) {
        jclass c = (*env)->GetObjectClass(env, out);
        io->write = (*env)->GetMethodID(env, c, "write", "([BII)V");
        io->out = out;
    }
    return (*env)->ExceptionCheck(env) ? -1 : 0;
}

JNIEXPORT void JNICALL Java_org_tvshell_iptvnator_server_DtsNative_init(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    dts_init();
}

JNIEXPORT jlong JNICALL Java_org_tvshell_iptvnator_server_DtsNative_create(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return (jlong)(intptr_t)calloc(1, sizeof(DtsJob));
}

JNIEXPORT void JNICALL Java_org_tvshell_iptvnator_server_DtsNative_cancel(JNIEnv *env, jclass cls, jlong job) {
    (void)env; (void)cls;
    if (job) ((DtsJob *)(intptr_t)job)->cancel = 1;
}

JNIEXPORT void JNICALL Java_org_tvshell_iptvnator_server_DtsNative_destroy(JNIEnv *env, jclass cls, jlong job) {
    (void)env; (void)cls;
    free((void *)(intptr_t)job);
}

static jstring text(JNIEnv *env, const char *s) {
    return (*env)->NewStringUTF(env, s);
}

JNIEXPORT jstring JNICALL Java_org_tvshell_iptvnator_server_DtsNative_audio(JNIEnv *env, jclass cls, jlong job) {
    (void)cls;
    return text(env, job ? ((DtsJob *)(intptr_t)job)->audio : "");
}

JNIEXPORT jstring JNICALL Java_org_tvshell_iptvnator_server_DtsNative_summary(JNIEnv *env, jclass cls, jlong job) {
    (void)cls;
    return text(env, job ? ((DtsJob *)(intptr_t)job)->summary : "");
}

JNIEXPORT jstring JNICALL Java_org_tvshell_iptvnator_server_DtsNative_message(JNIEnv *env, jclass cls, jlong job) {
    (void)cls;
    return text(env, job ? ((DtsJob *)(intptr_t)job)->message : "");
}

JNIEXPORT jint JNICALL Java_org_tvshell_iptvnator_server_DtsNative_probe(JNIEnv *env, jclass cls, jlong job,
        jstring url, jstring ua, jobject in) {
    (void)cls;
    JniIO io;
    if (setup(env, &io, in, NULL) < 0) return -1;
    const char *u = url ? (*env)->GetStringUTFChars(env, url, NULL) : NULL;
    const char *a = ua ? (*env)->GetStringUTFChars(env, ua, NULL) : NULL;
    DtsIO rd = { jni_read, NULL, &io };
    jint r = dts_probe((DtsJob *)(intptr_t)job, u, a, &rd);
    if (u) (*env)->ReleaseStringUTFChars(env, url, u);
    if (a) (*env)->ReleaseStringUTFChars(env, ua, a);
    return r;
}

JNIEXPORT jint JNICALL Java_org_tvshell_iptvnator_server_DtsNative_convert(JNIEnv *env, jclass cls, jlong job,
        jstring url, jstring ua, jobject in, jobject out, jint channels, jlong startMs) {
    (void)cls;
    JniIO io;
    if (setup(env, &io, in, out) < 0) return -1;
    const char *u = url ? (*env)->GetStringUTFChars(env, url, NULL) : NULL;
    const char *a = ua ? (*env)->GetStringUTFChars(env, ua, NULL) : NULL;
    DtsIO rd = { jni_read, NULL, &io };
    DtsIO wr = { NULL, jni_write, &io };
    jint r = dts_convert((DtsJob *)(intptr_t)job, u, a, &rd, &wr, channels, (long long)startMs);
    if (u) (*env)->ReleaseStringUTFChars(env, url, u);
    if (a) (*env)->ReleaseStringUTFChars(env, ua, a);
    return r;
}
