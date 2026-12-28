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

    /** Whether the app itself can decode this sound (a Media3 mime type). */
    public static boolean canDecodeSound(String mime) {
        return false;
    }

    /** The built-in player's decoders: the phone's own. */
    public static androidx.media3.exoplayer.DefaultRenderersFactory renderers(Context context, boolean ownSoundFirst) {
        return new androidx.media3.exoplayer.DefaultRenderersFactory(context);
    }

    /** @return the handler for {@code /api/cast/...}. */
    public static CastHandler castHandler(Context context) {
        return CastService.get(context);
    }

    /** Adds the "Cast" button (top right) that sends the playing stream to a TV; {@code onSent} runs once it plays there. */
    public static View addCastButton(final Activity activity, FrameLayout root, Drawable background, float density,
            final String url, final String title, final Runnable onSent) {
        Button cast = new Button(activity);
        cast.setText("Cast");
        cast.setAllCaps(false);
        cast.setTextColor(Color.WHITE);
        cast.setTextSize(18);
        cast.setBackground(background);
        cast.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { CastDialog.show(activity, url, title, onSent); }
        });
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        params.setMargins(0, (int) (24 * density), (int) (24 * density), 0);
        root.addView(cast, params);
        return cast;
    }
}
