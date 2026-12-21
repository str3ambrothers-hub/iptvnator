package org.tvshell.iptvnator.server;

import android.content.Context;
import android.net.wifi.WifiManager;

import org.tvshell.iptvnator.backend.Json;
import org.tvshell.iptvnator.cast.UpnpCast;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Phone build only: finds DLNA/UPnP TVs on the Wi-Fi and tells one to play a stream address. */
public final class CastService implements CastHandler {

    private static CastService instance;

    public static synchronized CastService get(Context context) {
        if (instance == null) instance = new CastService(context);
        return instance;
    }


    private final Context context;
    private final Map<String, UpnpCast.Renderer> known = new ConcurrentHashMap<String, UpnpCast.Renderer>();
    private volatile UpnpCast.Renderer current;
    private CastRelay relay;

    // What is being cast through the converter, for resuming and for skipping (null/0 when nothing is).
    private volatile String castUrl;
    private volatile String castTitle;
    private volatile String castKey;        // where the position is saved (a hash, never the address itself)
    private volatile boolean castSeekable;  // the converter can start this film at another time
    private volatile long castBaseMs;       // the film's time at which the TV's current stream starts
    private volatile long castStartedAt;    // when the TV was told to play that stream
    private volatile long lastPositionMs;
    private volatile boolean restarting;
    private long pendingSkipMs;
    private ScheduledFuture<?> pendingSkip;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(new java.util.concurrent.ThreadFactory() {
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "cast-worker");
            t.setDaemon(true);
            return t;
        }
    });

    private CastService(Context context) {
        this.context = context.getApplicationContext();
        // Every few seconds while casting: ask the TV how far it is and remember it (for resuming later).
        worker.scheduleWithFixedDelay(new Runnable() {
            @Override public void run() {
                try { savePosition(); } catch (RuntimeException ignored) { }
            }
        }, 5, 5, TimeUnit.SECONDS);
    }

    /** @return the JSON answer body for {@code /api/cast/<action>}; never throws. */
    @Override
    public String handle(String action, String body) {
        try {
            if (action.equals("devices")) return devices();
            Map<String, Object> in = Json.object();
            if (body != null) {
                Object parsed = Json.parse(body);
                if (parsed instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> m = (Map<String, Object>) parsed;
                    in = m;
                }
            }
            if (action.equals("play")) {
                UpnpCast.Renderer tv = known.get(String.valueOf(in.get("id")));
                if (tv == null) return result("That TV is no longer listed. Search again.");
                String url = String.valueOf(in.get("url"));
                if (!url.matches("(?i)^https?://.+")) return result("No stream address to send yet.");
                String title = in.get("title") == null ? "StreamBros" : String.valueOf(in.get("title"));
                return result(playOn(tv, url, title));
            }
            UpnpCast.Renderer tv = current;
            if (tv == null) return result("Nothing is being cast.");
            if (action.equals("pause")) return result(UpnpCast.pause(tv));
            if (action.equals("stop")) return result(stopCasting());
            if (action.equals("skip")) {
                Object sec = in.get("seconds");
                return result(sec instanceof Number ? skip(((Number) sec).longValue() * 1000) : "No time given.");
            }
            return result("Unknown cast action");
        } catch (RuntimeException e) {
            return result("Cast failed: " + e);
        }
    }

    /** TVs on the Wi-Fi (blocks about 3 s; call off the main thread). */
    public List<UpnpCast.Renderer> find() {
        List<UpnpCast.Renderer> found = scan();
        for (UpnpCast.Renderer r : found) known.put(idOf(r), r);
        return found;
    }

    /**
     * Sends the stream: first the provider's own address; when the TV refuses it, once more through the phone
     * (the TV then only talks to the phone). @return null when the TV accepted it, otherwise a short reason.
     */
    public String playOn(UpnpCast.Renderer tv, String url, String title) {
        // A stream whose first sound track is DTS plays silently on many TVs (they accept it and then play no
        // sound): go through the phone straight away and turn the sound into Dolby Digital. Kill switch: Settings.
        diag = "";
        boolean settingOn = new org.tvshell.iptvnator.Prefs(context).dtsConvert();
        boolean enabled = settingOn && DtsConverter.available();
        boolean convert = enabled && DtsConverter.needsConverting(url, true);
        if (!enabled) {
            diagnose("DTS check skipped: " + (settingOn ? "this phone has no converter library (" + DtsNative.loadError() + ")" : "the setting is off"));
        } else if (!convert) {
            diagnose("DTS check: " + DtsConverter.lastCheck);
        }
        if (convert) {
            DtsVariant variant = DtsVariant.DEFAULT;
            // Resume where this film was left off (the converter can jump into films on plain http:// addresses).
            castKey = keyOf(url);
            castSeekable = url.startsWith("http://");
            long resumeMs = castSeekable ? new org.tvshell.iptvnator.Prefs(context).castPosition(castKey) : 0;
            if (resumeMs < 30000) resumeMs = 0;
            String converted = relayUrl(url, true, variant, resumeMs);
            if (converted != null) {
                // Start the converter first and wait for its first film data (the TV gives up after a few seconds of
                // silence): only then tell the TV to play.
                diagnose("Preparing the DTS conversion (this can take ~10 s)...");
                if (!relay.warmUp(converted, 40000)) {
                    diag = "DTS conversion did not start (see the lines below)";
                    converted = null;
                }
            }
            if (converted != null) {
                String errConverted = UpnpCast.play(tv, converted, title, true);
                if (errConverted == null) {
                    current = tv;
                    castUrl = url;
                    castTitle = title;
                    castBaseMs = resumeMs;
                    castStartedAt = System.currentTimeMillis();
                    lastPositionMs = resumeMs;
                    CastKeepAliveService.start(context);
                    CastKeepAliveService.status(context, resumeMs > 0
                            ? "Resuming where you left off (" + clock(resumeMs) + "). Use the -1 min / +1 min buttons to move."
                            : "DTS sound is being converted for the TV");
                    return null;
                }
                // Keep the reason visible (the relay's own lines would otherwise overwrite it).
                diag = "Converted route refused by the TV: " + errConverted;
                diagnose(diag);
            }
            // The conversion route failed: fall through to the normal routes below.
        }
        castUrl = null; // not converted: nothing to resume or skip
        String err = UpnpCast.play(tv, url, title);
        if (err == null) {
            current = tv;
            return null;
        }
        String viaPhone = relayUrl(url);
        if (viaPhone == null) return err + " [no Wi-Fi address for the phone route]";
        String err2 = UpnpCast.play(tv, viaPhone, title);
        if (err2 == null) {
            current = tv;
            CastKeepAliveService.start(context); // the phone is carrying the stream: keep it alive with the screen off
            return null;
        }
        return "Direct: " + err + " | Via phone: " + err2;
    }

    /** Shows why a stream was not converted in the casting notification (starting it if needed); never shows addresses. */
    private void diagnose(String line) {
        try {
            CastKeepAliveService.start(context);
            CastKeepAliveService.status(context, line);
        } catch (RuntimeException ignored) {
            // diagnostics only
        }
    }

    private volatile String diag = "";

    private synchronized String relayUrl(String url) {
        return relayUrl(url, false, null);
    }

    private synchronized String relayUrl(String url, boolean convert, DtsVariant variant) {
        return relayUrl(url, convert, variant, 0);
    }

    private synchronized String relayUrl(String url, boolean convert, DtsVariant variant, long startMs) {
        if (relay == null) {
            relay = new CastRelay();
            relay.setListener(new CastRelay.Listener() {
                private final java.util.ArrayDeque<String> recent = new java.util.ArrayDeque<String>();
                @Override public void onEvent(String line) {
                    // The notification keeps the last few events, so what the TV asked for and when the stream ended
                    // stay readable (expand the notification).
                    String text;
                    synchronized (recent) {
                        recent.add(line);
                        while (recent.size() > 7) recent.poll();
                        StringBuilder sb = new StringBuilder(diag.isEmpty() ? "" : diag + "\n");
                        for (String l : recent) sb.append(sb.length() == 0 ? "" : "\n").append(l);
                        text = sb.toString();
                    }
                    CastKeepAliveService.status(context, text);
                }

                @Override public void onEnded() {
                    // The whole film went to the TV: the next cast starts from the beginning again.
                    String key = castKey;
                    if (!restarting && key != null) new org.tvshell.iptvnator.Prefs(context).clearCastPosition(key);
                }
            });
        }
        return relay.urlFor(url, convert, variant, startMs);
    }

    /** Remembers how far the TV is (film time = where its stream starts + what it has played). */
    private void savePosition() {
        UpnpCast.Renderer tv = current;
        String key = castKey;
        if (tv == null || castUrl == null || key == null || restarting) return;
        if (System.currentTimeMillis() - castStartedAt < 8000) return; // the TV may still report the old stream
        long played = UpnpCast.position(tv);
        if (played < 0) return;
        long total = castBaseMs + played;
        lastPositionMs = total;
        new org.tvshell.iptvnator.Prefs(context).setCastPosition(key, total);
    }

    /**
     * Jumps forward or back in a converted film by restarting the conversion at the new time (the TV cannot seek
     * in a stream that is made on the fly). Taps within two seconds add up, then it restarts once (about 10 s).
     * @return null, or why it cannot be done.
     */
    public synchronized String skip(final long deltaMs) {
        if (current == null || castUrl == null) return "Nothing is being converted for the TV.";
        if (!castSeekable) return "Skipping works only for films on a plain http:// address.";
        pendingSkipMs += deltaMs;
        if (pendingSkip != null) pendingSkip.cancel(false);
        CastKeepAliveService.status(context, "Skipping " + (pendingSkipMs >= 0 ? "+" : "-") + clock(Math.abs(pendingSkipMs)) + "...");
        pendingSkip = worker.schedule(new Runnable() {
            @Override public void run() {
                try { applySkip(); } catch (RuntimeException e) { diagnose("Skip failed: " + e); }
            }
        }, 2, TimeUnit.SECONDS);
        return null;
    }

    private void applySkip() {
        long delta;
        synchronized (this) {
            delta = pendingSkipMs;
            pendingSkipMs = 0;
        }
        UpnpCast.Renderer tv = current;
        String url = castUrl;
        if (tv == null || url == null) return;
        long played = UpnpCast.position(tv);
        long now = played >= 0 && System.currentTimeMillis() - castStartedAt >= 8000 ? castBaseMs + played : lastPositionMs;
        long target = Math.max(0, now + delta);
        restarting = true;
        try {
            diag = "";
            diagnose("Jumping to " + clock(target) + " (about 10 s)...");
            if (relay != null) relay.stallConversions(); // frees the provider's connection, the TV keeps its stream open
            String converted = relayUrl(url, true, DtsVariant.DEFAULT, target);
            if (converted == null || !relay.warmUp(converted, 40000)) {
                diagnose("Could not jump: the converter did not start there. Cast again to continue.");
                return;
            }
            String err = UpnpCast.play(tv, converted, castTitle == null ? "StreamBros" : castTitle, true);
            if (err != null) {
                diagnose("The TV refused the jump: " + err);
                return;
            }
            castBaseMs = target;
            castStartedAt = System.currentTimeMillis();
            lastPositionMs = target;
            if (castKey != null) new org.tvshell.iptvnator.Prefs(context).setCastPosition(castKey, target);
            diagnose("Playing from " + clock(target));
        } finally {
            restarting = false;
        }
    }

    private static String clock(long ms) {
        long s = ms / 1000;
        return s >= 3600
                ? String.format(java.util.Locale.US, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
                : String.format(java.util.Locale.US, "%d:%02d", s / 60, s % 60);
    }

    /** A short opaque name for a film's saved position: a hash of its address without the server (no passwords). */
    private static String keyOf(String url) {
        try {
            String path = new java.net.URL(url).getPath();
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(path.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 10; i++) sb.append(String.format(java.util.Locale.US, "%02x", d[i] & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /** Ends the cast on the TV and the keep-alive service; @return null or a reason. */
    public String stopCasting() {
        UpnpCast.Renderer tv = current;
        try { savePosition(); } catch (RuntimeException ignored) { } // so a later cast resumes from here
        current = null;
        castUrl = null;
        CastKeepAliveService.stop(context);
        return tv == null ? null : UpnpCast.stop(tv);
    }

    private static String idOf(UpnpCast.Renderer r) {
        return r.udn == null || r.udn.isEmpty() ? r.controlUrl : r.udn;
    }

    private List<UpnpCast.Renderer> scan() {
        WifiManager wifi = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
        WifiManager.MulticastLock lock = null;
        if (wifi != null) {
            lock = wifi.createMulticastLock("streambros-cast");
            lock.setReferenceCounted(false);
            lock.acquire();
        }
        try {
            return UpnpCast.discover(3000);
        } finally {
            if (lock != null && lock.isHeld()) lock.release();
        }
    }

    private String devices() {
        List<UpnpCast.Renderer> found = find();
        List<Object> list = Json.array();
        for (UpnpCast.Renderer r : found) {
            String id = idOf(r);
            Map<String, Object> o = Json.object();
            o.put("id", id);
            o.put("name", r.name);
            list.add(o);
        }
        Map<String, Object> out = Json.object();
        out.put("devices", list);
        return Json.write(out);
    }

    private static String result(String error) {
        Map<String, Object> out = Json.object();
        out.put("ok", error == null);
        if (error != null) out.put("error", error);
        return Json.write(out);
    }
}
