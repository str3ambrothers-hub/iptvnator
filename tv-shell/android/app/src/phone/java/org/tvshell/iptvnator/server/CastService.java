package org.tvshell.iptvnator.server;

import android.content.Context;
import android.net.wifi.WifiManager;

import org.tvshell.iptvnator.backend.Json;
import org.tvshell.iptvnator.cast.UpnpCast;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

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

    private CastService(Context context) {
        this.context = context.getApplicationContext();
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
        return playOn(tv, url, title, null);
    }

    /**
     * @param audioCodec the film's sound codec when the caller already knows it ("dts", "aac"...; from the phone's
     *     player), or null to look at the file. A film whose sound TVs cannot play (DTS, TrueHD) goes through the
     *     phone with the sound converted to AAC; everything else is cast exactly as before.
     */
    public String playOn(UpnpCast.Renderer tv, String url, String title, String audioCodec) {
        String codec = soundToConvert(url, audioCodec);
        if (codec != null) {
            String converted = relayConvertedUrl(url);
            if (converted == null) return "No Wi-Fi address for the phone (needed to convert the " + codec.toUpperCase() + " sound)";
            String err = UpnpCast.play(tv, converted, title);
            if (err != null) return "Via phone, " + codec.toUpperCase() + " sound converted: " + err;
            current = tv;
            CastKeepAliveService.start(context); // the phone converts while it relays: keep it running with the screen off
            CastKeepAliveService.status(context, "The film's " + codec.toUpperCase() + " sound is converted by the phone for the TV");
            return null;
        }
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

    /**
     * @return the codec ("dts", "truehd") when this film's sound should be converted for the TV, else null.
     * Live channels and playlists are never converted. Looks at the start of the file when the codec is unknown.
     */
    private String soundToConvert(String url, String knownCodec) {
        if (!new org.tvshell.iptvnator.Prefs(context).castConvertSound()) return null;
        if (!org.tvshell.iptvnator.ffmpeg.CastConvert.available() || !isFilm(url)) return null;
        String codec = knownCodec != null ? knownCodec : probeSound(url);
        return org.tvshell.iptvnator.ffmpeg.CastConvert.needsConversion(codec) ? codec : null;
    }

    /** Movies and episodes (Xtream /movie/ and /series/ files, or a film file name), not live streams. */
    static boolean isFilm(String url) {
        String path = url.toLowerCase(java.util.Locale.ROOT);
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        if (path.endsWith(".m3u8") || path.contains("/live/")) return false;
        if (path.contains("/movie/") || path.contains("/series/")) return true;
        return path.endsWith(".mkv") || path.endsWith(".mp4") || path.endsWith(".m4v") || path.endsWith(".avi")
            || path.endsWith(".mov");
    }

    /** Reads the start of the file (a few MB at most) to find the sound codec; null when it cannot tell. */
    private static String probeSound(String url) {
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(15000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", "VLC/3.0.20 LibVLC/3.0.20");
            if (c.getResponseCode() >= 400) return null;
            return org.tvshell.iptvnator.ffmpeg.CastConvert.audioCodec(new java.io.BufferedInputStream(c.getInputStream(), 65536));
        } catch (java.io.IOException | RuntimeException e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Sound codec name as {@link org.tvshell.iptvnator.ffmpeg.CastConvert} names it, from a player's MIME type. */
    public static String codecOfMime(String mime) {
        if (mime == null) return null;
        if (mime.startsWith("audio/vnd.dts")) return "dts";
        if (mime.equals("audio/true-hd")) return "truehd";
        if (mime.startsWith("audio/")) return mime.substring(6);
        return null;
    }

    private synchronized String relayConvertedUrl(String url) {
        ensureRelay();
        return relay.urlForConverted(url);
    }

    private synchronized String relayUrl(String url) {
        ensureRelay();
        return relay.urlFor(url);
    }

    private synchronized void ensureRelay() {
        if (relay == null) {
            relay = new CastRelay();
            relay.setListener(new CastRelay.Listener() {
                @Override public void onEvent(String line) {
                    CastKeepAliveService.status(context, line);
                }
            });
        }
    }

    /** Ends the cast on the TV and the keep-alive service; @return null or a reason. */
    public String stopCasting() {
        UpnpCast.Renderer tv = current;
        current = null;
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
