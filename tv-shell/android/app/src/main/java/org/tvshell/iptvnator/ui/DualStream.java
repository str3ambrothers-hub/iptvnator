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

    // ---- The two boxes of the "Dual screen" entry: left (0) and right (1).
    private static final String[] slotUrl = new String[2];
    private static final String[] slotTitle = new String[2];
    /** Box being filled (the next full-screen play goes there instead of playing), or -1. */
    private static int picking = -1;
    private static long pickSince;
    private static final long PICK_WAIT_MS = 10 * 60_000L;

    private DualStream() {
    }

    static String slotUrl(int side) { return slotUrl[side]; }
    static String slotTitle(int side) { return slotTitle[side]; }
    static boolean slotsFull() { return slotUrl[0] != null && slotUrl[1] != null; }
    static boolean picking() { return picking >= 0 && SystemClock.uptimeMillis() - pickSince < PICK_WAIT_MS; }

    static void clearSlots() {
        slotUrl[0] = slotUrl[1] = null;
        slotTitle[0] = slotTitle[1] = null;
        picking = -1;
    }

    /** The next play fills this box (0 left, 1 right). */
    static void startPicking(Context context, int side) {
        picking = side == 0 ? 0 : 1;
        pickSince = SystemClock.uptimeMillis();
        keepUrl = null;
        Toast.makeText(context.getApplicationContext(),
            "Choose the " + sideName(context, picking) + " screen: open a channel, movie or episode and play it.",
            Toast.LENGTH_LONG).show();
    }

    /** The player's button: this stream becomes the LEFT screen and the two-box screen opens for the right one. */
    static void useAsFirst(Context context, String url, String title) {
        slotUrl[0] = url;
        slotTitle[0] = title == null ? "" : title;
        picking = -1;
        keepUrl = null;
        context.startActivity(new Intent(context, DualPickActivity.class));
    }

    // ---- Private sound: one screen's sound goes to headphones / a Bluetooth speaker, the other stays on the TV.
    /** Screen whose sound goes to the headphones (0 left, 1 right), or -1 for the normal way (sound from the highlighted screen). */
    private static int privateSide = -1;

    static int privateSide() { return privateSide; }

    /** Off -> left -> right -> off. */
    static void cyclePrivateSide() { privateSide = privateSide >= 1 ? -1 : privateSide + 1; }

    /** A connected Bluetooth, wired or USB headset or speaker, or null. */
    static android.media.AudioDeviceInfo headphones(Context context) {
        android.media.AudioManager am = (android.media.AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return null;
        for (android.media.AudioDeviceInfo d : am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)) {
            int t = d.getType();
            if (t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || t == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                    || t == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET || t == android.media.AudioDeviceInfo.TYPE_USB_HEADSET
                    || (android.os.Build.VERSION.SDK_INT >= 31 && t == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET)) return d;
        }
        return null;
    }

    /** The TV's own output (HDMI or the built-in speaker), so the other screen is kept off the headphones. */
    static android.media.AudioDeviceInfo tvOutput(Context context) {
        android.media.AudioManager am = (android.media.AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return null;
        for (android.media.AudioDeviceInfo d : am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)) {
            int t = d.getType();
            if (t == android.media.AudioDeviceInfo.TYPE_HDMI || t == android.media.AudioDeviceInfo.TYPE_HDMI_ARC
                    || t == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) return d;
        }
        return null;
    }

    /** "Left"/"Right" side by side, "Top"/"Bottom" when stacked. */
    static String sideName(Context context, int side) {
        boolean stacked = new org.tvshell.iptvnator.Prefs(context).dualStacked();
        return stacked ? (side == 0 ? "top" : "bottom") : (side == 0 ? "left" : "right");
    }

    static void cancelPicking() {
        picking = -1;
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
        if (picking()) {
            // A box of the Dual screen is being filled: keep the pick, show the boxes (or start when both are set).
            slotUrl[picking] = pickedUrl;
            slotTitle[picking] = pickedTitle == null ? "" : pickedTitle;
            picking = -1;
            if (slotsFull()) {
                context.startActivity(DualStreamActivity.intent(context,
                    new String[] {slotUrl[0], slotUrl[1]}, new String[] {slotTitle[0], slotTitle[1]}, 0));
            } else {
                context.startActivity(new Intent(context, DualPickActivity.class));
            }
            return true;
        }
        picking = -1;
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
