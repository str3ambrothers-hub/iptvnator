package org.tvshell.iptvnator.server;

import java.util.Locale;

/** Reads what the FFmpeg program prints about a stream's sound (plain Java, no Android classes). */
final class DtsLog {
    private DtsLog() {}

    /**
     * @return true when the first sound track of the stream is one the TVs cannot play and the phone converts
     *         (DTS, DTS-HD, TrueHD). Looks at lines like {@code Stream #0:1(eng): Audio: dts (DTS-HD MA), 48000 Hz}.
     */
    static boolean firstAudioNeedsConverting(String log) {
        if (log == null) return false;
        for (String line : log.split("\r?\n")) {
            int at = line.indexOf("Audio:");
            if (at < 0 || !line.contains("Stream #")) continue;
            String codec = line.substring(at + 6).trim().toLowerCase(Locale.ROOT);
            return codec.startsWith("dts") || codec.startsWith("dca") || codec.startsWith("truehd") || codec.startsWith("mlp");
        }
        return false;
    }
}
