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
        // A stream whose first sound track is DTS plays silently on many TVs (they accept it and then play no
        // sound): go through the phone straight away and turn the sound into AAC. Kill switch: Settings.
        java.io.File converter = new org.tvshell.iptvnator.Prefs(context).dtsConvert() ? DtsConverter.program(context) : null;
        diag = "";
        boolean convert = converter != null && DtsConverter.needsConverting(converter, url);
        if (converter == null) {
            diagnose("DTS check skipped: this phone has no converter or the setting is off");
        } else if (!convert) {
            diagnose("DTS check: " + DtsConverter.lastCheck);
        }
        if (convert) {
            DtsVariant variant = DtsVariant.ALL[new org.tvshell.iptvnator.Prefs(context).nextDtsVariant(DtsVariant.ALL.length)];
            String converted = relayUrl(url, converter, variant);
            if (converted != null) {
                // Start the converter first and wait for its first film data (the TV gives up after a few seconds of
                // silence): only then tell the TV to play.
                diagnose("TEST " + variant.label + " - preparing (this can take ~10 s)...");
                if (!relay.warmUp(converted, 40000)) {
                    diag = "DTS conversion did not start (see the lines below)";
                    converted = null;
                }
            }
            if (converted != null) {
                String errConverted = UpnpCast.play(tv, converted, title, true);
                if (errConverted == null) {
                    current = tv;
                    CastKeepAliveService.start(context);
                    CastKeepAliveService.status(context, "DTS sound is being converted for the TV");
                    return null;
                }
                // Keep the reason visible (the relay's own lines would otherwise overwrite it).
                diag = "Converted route refused by the TV: " + errConverted;
                diagnose(diag);
            }
            // The conversion route failed: fall through to the normal routes below.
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
        return relayUrl(url, null, null);
    }

    private synchronized String relayUrl(String url, java.io.File converter, DtsVariant variant) {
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
            });
        }
        return relay.urlFor(url, converter, variant);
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
