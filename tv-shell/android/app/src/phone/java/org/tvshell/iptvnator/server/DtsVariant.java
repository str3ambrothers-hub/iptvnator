package org.tvshell.iptvnator.server;

/**
 * How the converted film is sent to the TV. Found by a test on the user's Samsung TV (2026-12-17): MKV with Dolby
 * Digital stereo and the film's length declared in HEAD and GET plays; the TV refused several other combinations of
 * the MPEG-TS container and chunked replies. Plain Java, no Android classes.
 */
final class DtsVariant {
    final String label;
    final boolean surround;       // Dolby Digital 5.1, otherwise stereo
    final boolean declareLength;  // tell the TV the film's length (HEAD and GET), otherwise chunked / length 0

    DtsVariant(String label, boolean surround, boolean declareLength) {
        this.label = label;
        this.surround = surround;
        this.declareLength = declareLength;
    }

    static final DtsVariant DEFAULT = new DtsVariant("MKV, Dolby stereo, length declared", false, true);

    String ext() { return ".mkv"; }

    String mime() { return "video/x-matroska"; }
}
