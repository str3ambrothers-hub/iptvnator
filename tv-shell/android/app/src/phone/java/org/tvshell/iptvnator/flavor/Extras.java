package org.tvshell.iptvnator.flavor;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;

import org.tvshell.iptvnator.server.CastHandler;
import org.tvshell.iptvnator.server.CastService;

/** What differs between the TV app and the phone app. This is the phone side: casting to a TV on the Wi-Fi. */
public final class Extras {
    private Extras() {}

    public static boolean isPhone() {
        return true;
    }

    /**
     * Media3 extension-renderer mode for the built-in players. The phone app carries FFmpeg's audio decoders
     * (module :ffmpeg, LGPL build): {@code EXTENSION_RENDERER_MODE_ON} means they are used only for a sound
     * track the phone cannot decode itself (DTS on most phones); every other track plays exactly as before.
     */
    public static int extensionRendererMode() {
        return androidx.media3.exoplayer.DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON;
    }

    /** @return the handler for {@code /api/cast/...}. */
    public static CastHandler castHandler(Context context) {
        return CastService.get(context);
    }

    /**
     * Adds the "Cast" button (top right) that sends the playing stream to a TV; {@code onSent} runs once it plays
     * there. {@code audioMime} tells the playing sound's MIME type (may answer null), so a DTS film is converted.
     */
    public static View addCastButton(final Activity activity, FrameLayout root, Drawable background, float density,
            final String url, final String title, final java.util.function.Supplier<String> audioMime,
            final Runnable onSent) {
        Button cast = new Button(activity);
        cast.setText("Cast");
        cast.setAllCaps(false);
        cast.setTextColor(Color.WHITE);
        cast.setTextSize(18);
        cast.setBackground(background);
        cast.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { CastDialog.show(activity, url, title,
                org.tvshell.iptvnator.server.CastService.codecOfMime(audioMime == null ? null : audioMime.get()), onSent); }
        });
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        params.setMargins(0, (int) (24 * density), (int) (24 * density), 0);
        root.addView(cast, params);
        return cast;
    }
}
