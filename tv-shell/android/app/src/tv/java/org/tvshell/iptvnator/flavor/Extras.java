package org.tvshell.iptvnator.flavor;

import android.app.Activity;
import android.content.Context;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.widget.FrameLayout;

import org.tvshell.iptvnator.server.CastHandler;

/**
 * What differs between the TV app and the phone app. This is the TV side: nothing extra, and no casting code
 * at all (it lives in the phone build only).
 */
public final class Extras {
    private Extras() {}

    public static boolean isPhone() {
        return false;
    }

    /** Whether the app itself can decode this sound (a Media3 mime type). */
    public static boolean canDecodeSound(String mime) {
        return SoundDecoders.supports(mime);
    }

    /** The built-in player's decoders: the device's own, plus the app's sound decoders (first when asked). */
    public static androidx.media3.exoplayer.DefaultRenderersFactory renderers(Context context, boolean ownSoundFirst) {
        return new SoundDecoders(context, ownSoundFirst);
    }

    /** @return the handler for {@code /api/cast/...}, or null when this build cannot cast. */
    public static CastHandler castHandler(Context context) {
        return null;
    }

    /** The phone's "Cast" button on the player; the TV app has none. */
    public static View addCastButton(Activity activity, FrameLayout root, Drawable background, float density,
            String url, String title, Runnable onSent) {
        return null;
    }
}
