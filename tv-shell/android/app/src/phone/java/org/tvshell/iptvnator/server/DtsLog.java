package org.tvshell.iptvnator.server;

import java.util.Locale;

/** Reads what the FFmpeg program prints about a stream's sound (plain Java, no Android classes). */
final class DtsLog {
    private DtsLog() {}

    /** The first "Stream ...: Audio: ..." line (trimmed), or null when the log shows no sound track. */
    static String firstAudioLine(String log) {
        if (log == null) return null;
        for (String line : log.split("\r?\n")) {
            if (line.contains("Stream #") && line.contains("Audio:")) return line.trim();
        }
        return null;
    }

    /** One short line for the notification: no web addresses (they hold the login), at most 110 characters. */
    static String describe(String log) {
        String line = firstAudioLine(log);
        if (line == null) {
            String last = "";
            if (log != null) for (String l : log.split("\r?\n")) if (!l.trim().isEmpty()) last = l.trim();
            boolean read = log != null && log.contains("Input #0");
            line = (read ? "track list read, no sound track" : "no track list") + (last.isEmpty() ? "" : " (" + last + ")");
        }
        line = line.replaceAll("https?://\\S+", "<address>");
        return line.length() > 110 ? line.substring(0, 110) : line;
    }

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
