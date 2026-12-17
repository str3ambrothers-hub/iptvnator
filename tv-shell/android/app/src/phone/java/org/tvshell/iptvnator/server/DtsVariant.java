package org.tvshell.iptvnator.server;

/**
 * One way of sending the converted film to the TV. The TV closed every first stream after reading 1-3.5 MB with no log to
 * say why, so a test build tried these in turn; {@link #DEFAULT} is the one that played. The others stay for later tests.
 * Plain Java, no Android classes.
 */
final class DtsVariant {
    final String label;
    final boolean mkv;            // Matroska, otherwise MPEG-TS
    final boolean aac;            // AAC stereo, otherwise Dolby Digital (AC3)
    final boolean surround;       // AC3 up to 5.1, otherwise stereo
    final boolean declareLength;  // tell the TV the film's length (HEAD and GET), otherwise chunked / length 0

    DtsVariant(String label, boolean mkv, boolean aac, boolean surround, boolean declareLength) {
        this.label = label;
        this.mkv = mkv;
        this.aac = aac;
        this.surround = surround;
        this.declareLength = declareLength;
    }

    /** The way that played on the user's Samsung TV (test of 2026-12-17): MKV, Dolby Digital stereo, length declared. */
    static final DtsVariant DEFAULT;

    static final DtsVariant[] ALL = {
        new DtsVariant("1/7 MKV, Dolby 5.1, length declared", true, false, true, true),
        new DtsVariant("2/7 MKV, Dolby stereo, length declared", true, false, false, true),
        new DtsVariant("3/7 TS, Dolby 5.1, length declared", false, false, true, true),
        new DtsVariant("4/7 MKV, AAC stereo, length declared", true, true, false, true),
        new DtsVariant("5/7 TS, Dolby stereo, length declared", false, false, false, true),
        new DtsVariant("6/7 TS, AAC stereo, length declared", false, true, false, true),
        new DtsVariant("7/7 MKV, Dolby stereo, no length", true, false, false, false),
    };

    static {
        DEFAULT = ALL[1];
    }

    String ext() { return mkv ? ".mkv" : ".ts"; }

    String mime() { return mkv ? "video/x-matroska" : "video/mpeg"; }
}
