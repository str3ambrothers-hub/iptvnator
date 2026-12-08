package org.tvshell.iptvnator.ui;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Clock text for the native guide: "1:30 PM" (12-hour) or "13:30", and "1:00–2:00 PM" ranges. Not thread-safe: use on the UI thread. */
final class ClockText {
    private final boolean twelve;
    private final SimpleDateFormat full12 = new SimpleDateFormat("h:mm a", Locale.US);
    private final SimpleDateFormat bare12 = new SimpleDateFormat("h:mm", Locale.US);
    private final SimpleDateFormat meridiem = new SimpleDateFormat("a", Locale.US);
    private final SimpleDateFormat full24 = new SimpleDateFormat("HH:mm", Locale.getDefault());

    ClockText(boolean twelveHour) {
        this.twelve = twelveHour;
    }

    String at(long sec) {
        Date d = new Date(sec * 1000L);
        return twelve ? full12.format(d) : full24.format(d);
    }

    /** "1:30–2:30 PM" when both ends share AM/PM, "11:30 AM–12:30 PM" otherwise; "13:30–14:30" in 24-hour. */
    String range(long startSec, long stopSec) {
        if (!twelve) return at(startSec) + "–" + at(stopSec);
        Date a = new Date(startSec * 1000L);
        Date b = new Date(stopSec * 1000L);
        if (meridiem.format(a).equals(meridiem.format(b))) return bare12.format(a) + "–" + full12.format(b);
        return full12.format(a) + "–" + full12.format(b);
    }
}
