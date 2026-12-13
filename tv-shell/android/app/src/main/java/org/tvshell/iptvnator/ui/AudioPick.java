package org.tvshell.iptvnator.ui;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.exoplayer.ExoPlayer;

import java.util.Locale;

/**
 * "Movies and series start with the English sound track": once the tracks are known, picks the first
 * English audio track the device can actually play. Does nothing when there is none (the player keeps
 * its own choice), and never replaces a track the viewer chose by hand.
 */
final class AudioPick {
    private AudioPick() {
    }

    static boolean isEnglish(Format f) {
        String lang = f.language == null ? "" : f.language.toLowerCase(Locale.ROOT);
        String label = f.label == null ? "" : f.label.toLowerCase(Locale.ROOT);
        return lang.equals("en") || lang.equals("eng") || lang.startsWith("en-") || lang.startsWith("en_")
            || label.contains("english");
    }

    static void preferEnglish(final ExoPlayer player) {
        player.addListener(new androidx.media3.common.Player.Listener() {
            private boolean done;

            @Override
            public void onTracksChanged(Tracks tracks) {
                if (done) return;
                for (Tracks.Group g : tracks.getGroups()) {
                    if (g.getType() != C.TRACK_TYPE_AUDIO) continue;
                    TrackGroup group = g.getMediaTrackGroup();
                    for (int i = 0; i < group.length; i++) {
                        if (!isEnglish(group.getFormat(i)) || !g.isTrackSupported(i)) continue;
                        done = true;
                        if (g.isTrackSelected(i)) return; // already playing it
                        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                            .setOverrideForType(new TrackSelectionOverride(group, i)).build());
                        return;
                    }
                }
                // Tracks listed but none is English: leave the default (and stop looking).
                for (Tracks.Group g : tracks.getGroups()) if (g.getType() == C.TRACK_TYPE_AUDIO) { done = true; return; }
            }
        });
    }
}
