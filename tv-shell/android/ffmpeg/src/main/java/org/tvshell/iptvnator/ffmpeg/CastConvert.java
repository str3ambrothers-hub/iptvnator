package org.tvshell.iptvnator.ffmpeg;

import androidx.media3.decoder.ffmpeg.FfmpegLibrary;

import java.io.InputStream;
import java.io.OutputStream;

/**
 * Phone app only: rewrites a movie for a TV that cannot play its sound (DTS, TrueHD). The video is copied as it
 * is; the sound becomes AAC stereo; the result is an MPEG transport stream written while it is made
 * (native code: src/main/jni/cast_convert.c, FFmpeg's LGPL libraries).
 */
public final class CastConvert {
    private CastConvert() {}

    /** @return true when the native library is in this APK and loads. */
    public static boolean available() {
        return FfmpegLibrary.isAvailable();
    }

    /** @return the main sound track's codec name ("dts", "aac", ...) from the start of the file, or null. Blocks. */
    public static String audioCodec(InputStream in) {
        if (!available()) return null;
        try {
            return nAudioCodec(in);
        } catch (UnsatisfiedLinkError e) {
            return null;
        }
    }

    /** @return true for sound most TVs cannot play (DTS, TrueHD), which casting should convert. */
    public static boolean needsConversion(String codec) {
        return codec != null && (codec.equals("dts") || codec.equals("truehd") || codec.equals("mlp"));
    }

    /**
     * Converts {@code in} to {@code out} until the movie ends or either side closes. Blocks; call on its own thread.
     * @return null when it finished or the receiver went away, otherwise a short reason.
     */
    public static String convert(InputStream in, OutputStream out) {
        if (!available()) return "the converter is not in this build";
        try {
            return nConvert(in, out);
        } catch (UnsatisfiedLinkError e) {
            return "the converter is not in this build";
        }
    }

    private static native String nAudioCodec(InputStream in);
    private static native String nConvert(InputStream in, OutputStream out);
}
