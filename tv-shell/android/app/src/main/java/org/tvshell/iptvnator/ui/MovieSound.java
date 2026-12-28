package org.tvshell.iptvnator.ui;

import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.exoplayer.ExoPlaybackException;

import org.tvshell.iptvnator.flavor.Extras;

/**
 * Whether Dolby and DTS sound goes to the device first ("auto": surround where there is any) or is decoded by the app
 * itself ("stereo": for a TV or soundbar that says it takes Dolby and then stays silent). In "auto" the app also takes
 * over, until it is closed, after the device failed on such a track. Set by the page (Settings, Playback, Movie sound).
 */
final class MovieSound {
    private static volatile boolean stereo;
    private static volatile boolean deviceFailed;

    private MovieSound() {
    }

    static void set(String value) {
        boolean now = "stereo".equals(value);
        if (stereo && !now) deviceFailed = false; // back to automatic: give the device another go
        stereo = now;
    }

    static boolean ownFirst() {
        return stereo || deviceFailed;
    }

    /** True when the sound is what broke, the device was the one playing it and the app can decode it: start again, ours first. */
    static boolean takeOver(PlaybackException error) {
        if (ownFirst() || !(error instanceof ExoPlaybackException)) return false;
        androidx.media3.common.Format f = ((ExoPlaybackException) error).rendererFormat;
        boolean output = error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED
            || error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED;
        String mime = f == null ? null : f.sampleMimeType;
        if (mime == null ? !output || !Extras.canDecodeSound(MimeTypes.AUDIO_AC3) : !Extras.canDecodeSound(mime)) return false;
        deviceFailed = true;
        return true;
    }
}
