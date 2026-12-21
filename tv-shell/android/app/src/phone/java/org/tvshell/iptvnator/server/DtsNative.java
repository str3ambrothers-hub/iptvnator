package org.tvshell.iptvnator.server;

import java.io.InputStream;
import java.io.OutputStream;

/**
 * The phone's DTS converter: FFmpeg's LGPL libraries (libavformat/libavcodec/libswresample, see ffmpeg-cli/native)
 * loaded into the app as a normal JNI library, no separate program. Plain Java apart from the library load.
 */
final class DtsNative {
    private static boolean loaded;
    private static String loadError = "";

    /** @return true when the library is there (only on 64-bit ARM phones; the emulator and 32-bit phones get none). */
    static synchronized boolean available() {
        if (!loaded && loadError.isEmpty()) {
            try {
                System.loadLibrary("dtsconv");
                init();
                loaded = true;
            } catch (Throwable t) {
                loadError = t.getClass().getSimpleName();
            }
        }
        return loaded;
    }

    static String loadError() { return loadError; }

    private static native void init();
    static native long create();
    static native void cancel(long job);
    static native void destroy(long job);
    /** Reads the film's track list from {@code url} (plain http://) or, when {@code url} is null, from {@code in}. 0 = ok. */
    static native int probe(long job, String url, String userAgent, InputStream in);
    /** Converts until the end, an error or {@link #cancel}: MKV with Dolby Digital sound is written to {@code out}. */
    static native int convert(long job, String url, String userAgent, InputStream in, OutputStream out, int channels, long startMs);
    static native String audio(long job);
    static native String summary(long job);
    static native String message(long job);
}
