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

    /**
     * Media3 extension-renderer mode for the built-in players. The TV app has no extra decoders:
     * {@code EXTENSION_RENDERER_MODE_OFF}.
     */
    public static int extensionRendererMode() {
        return androidx.media3.exoplayer.DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF;
    }

    /** @return the handler for {@code /api/cast/...}, or null when this build cannot cast. */
    public static CastHandler castHandler(Context context) {
        return null;
    }

    /** The phone's "Cast" button on the player; the TV app has none. */
    public static View addCastButton(Activity activity, FrameLayout root, Drawable background, float density,
            String url, String title, java.util.function.Supplier<String> audioMime, Runnable onSent) {
        return null;
    }
}
