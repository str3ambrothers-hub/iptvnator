package org.tvshell.iptvnator.ui;

import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.widget.Toast;

/**
 * Two streams on one screen. The player keeps the stream being watched (Menu key) and returns to the
 * page; whatever is played next through the normal full-screen player is then taken over here and
 * both open side by side in {@link DualStreamActivity}. So any channel, movie or episode can be the
 * second one, with no extra picker. An unfinished request is forgotten after a few minutes.
 */
final class DualStream {
    private static final long WAIT_MS = 3 * 60_000L;

    private static String keepUrl;
    private static String keepTitle;
    /** Side (0 left, 1 right) the next stream goes to. */
    private static int newSide;
    private static long since;

    private DualStream() {
    }

    /** Remembers the stream that stays; the next one picked goes to {@code newSide}. */
    static boolean begin(Context context, String keep, String title, int newSideValue) {
        if (keep == null || keep.isEmpty()) return false;
        keepUrl = keep;
        keepTitle = title == null ? "" : title;
        newSide = newSideValue == 0 ? 0 : 1;
        since = SystemClock.uptimeMillis();
        Toast.makeText(context.getApplicationContext(),
            "Now pick the second one (channel, movie or episode). It opens next to this one.",
            Toast.LENGTH_LONG).show();
        return true;
    }

    /** True when a request is open (the next full-screen play becomes the second stream). */
    static boolean waiting() {
        return keepUrl != null && SystemClock.uptimeMillis() - since < WAIT_MS;
    }

    /** If a request is open, shows both streams and returns true (the caller then just finishes). */
    static boolean complete(Context context, String pickedUrl, String pickedTitle) {
        if (!waiting()) {
            keepUrl = null;
            return false;
        }
        String keep = keepUrl;
        String keepName = keepTitle;
        int side = newSide;
        keepUrl = null;
        String[] urls = new String[2];
        String[] titles = new String[2];
        urls[side] = pickedUrl;
        titles[side] = pickedTitle == null ? "" : pickedTitle;
        urls[1 - side] = keep;
        titles[1 - side] = keepName;
        context.startActivity(DualStreamActivity.intent(context, urls, titles, 1 - side));
        return true;
    }

    static void cancel() {
        keepUrl = null;
    }
}
