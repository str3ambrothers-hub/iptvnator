package org.tvshell.iptvnator.cast;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Casting to DLNA / UPnP "media renderers" (most Samsung and LG TVs, and many other TVs and boxes).
 * The TV fetches and decodes the stream itself; this class only finds TVs on the home network and
 * tells one of them where the stream is (UPnP AVTransport: SetAVTransportURI, Play, Pause, Stop).
 * Pure Java, no libraries: the Android app adds the multicast lock and the screens.
 */
public final class UpnpCast {

    public static final String SEARCH_TARGET = "urn:schemas-upnp-org:device:MediaRenderer:1";
    private static final String AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1";
    private static final int HTTP_TIMEOUT_MS = 4000;
    private static final int MAX_BODY = 512 * 1024;

    private UpnpCast() {
    }

    /** A TV (or other renderer) that can be cast to. */
    public static final class Renderer {
        public final String name;
        public final String udn;
        /** Absolute URL that receives the AVTransport SOAP calls. */
        public final String controlUrl;
        public final String serviceType;

        Renderer(String name, String udn, String controlUrl, String serviceType) {
            this.name = name;
            this.udn = udn;
            this.controlUrl = controlUrl;
            this.serviceType = serviceType;
        }
    }

    // ---- discovery ----------------------------------------------------------------------------

    static String searchRequest() {
        return searchRequest(SEARCH_TARGET);
    }

    static String searchRequest(String target) {
        return "M-SEARCH * HTTP/1.1\r\n"
            + "HOST: 239.255.255.250:1900\r\n"
            + "MAN: \"ssdp:discover\"\r\n"
            + "MX: 2\r\n"
            + "ST: " + target + "\r\n\r\n";
    }

    /** What the phone asks for: media renderers first, then anything with an AVTransport service, then every device. */
    private static final String[] SEARCH_TARGETS = {
        SEARCH_TARGET, AV_TRANSPORT, "urn:schemas-upnp-org:device:MediaRenderer:2", "upnp:rootdevice", "ssdp:all"
    };

    /** The LOCATION of any SSDP answer (some TVs answer a renderer search only to a general one); null if none. */
    static String anyLocationOf(String datagram) {
        if (datagram == null || !datagram.toUpperCase(Locale.ROOT).startsWith("HTTP/1.1 200")) return null;
        String location = header(datagram, "LOCATION");
        if (location == null || !location.toLowerCase(Locale.ROOT).startsWith("http://")) return null;
        return location;
    }

    /** The LOCATION header of an SSDP answer, or null when this is not an answer about a media renderer. */
    static String locationOf(String datagram) {
        if (datagram == null || !datagram.toUpperCase(Locale.ROOT).startsWith("HTTP/1.1 200")) return null;
        String st = header(datagram, "ST");
        if (st == null || !st.toLowerCase(Locale.ROOT).contains("mediarenderer")) return null;
        String location = header(datagram, "LOCATION");
        if (location == null || !location.toLowerCase(Locale.ROOT).startsWith("http://")) return null;
        return location;
    }

    private static String header(String text, String name) {
        Matcher m = Pattern.compile("(?im)^" + name + ":[ \\t]*(.+?)[ \\t]*$").matcher(text);
        return m.find() ? m.group(1) : null;
    }

    /**
     * Looks for TVs for {@code listenMs} milliseconds. Needs the Android multicast lock held by the caller.
     * Never throws: a network that does not allow multicast simply finds nothing.
     */
    public static List<Renderer> discover(int listenMs) {
        Map<String, String> preferred = new LinkedHashMap<String, String>(); // answers that name a renderer
        Map<String, String> others = new LinkedHashMap<String, String>();    // any other device: described and filtered
        try (MulticastSocket socket = new MulticastSocket()) {
            socket.setSoTimeout(500);
            socket.setTimeToLive(4);
            InetAddress group = InetAddress.getByName("239.255.255.250");
            // Ask on every network the phone has that allows multicast (Wi-Fi), not just the default one, and ask
            // twice: a TV that is busy or sleeping often misses the first question.
            List<NetworkInterface> nets = multicastInterfaces();
            for (int round = 0; round < 2; round++) {
                for (String target : SEARCH_TARGETS) {
                    byte[] ask = searchRequest(target).getBytes(StandardCharsets.US_ASCII);
                    DatagramPacket packet = new DatagramPacket(ask, ask.length, group, 1900);
                    if (nets.isEmpty()) {
                        try { socket.send(packet); } catch (IOException ignored) { }
                    }
                    for (NetworkInterface net : nets) {
                        try {
                            socket.setNetworkInterface(net);
                            socket.send(packet);
                        } catch (IOException ignored) { /* this network cannot send multicast: try the next */ }
                    }
                }
                try { Thread.sleep(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            long until = System.currentTimeMillis() + listenMs;
            byte[] buffer = new byte[4096];
            while (System.currentTimeMillis() < until) {
                try {
                    DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                    socket.receive(packet);
                    String text = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8);
                    String location = locationOf(text);
                    if (location != null) {
                        preferred.put(location, location);
                    } else {
                        location = anyLocationOf(text);
                        if (location != null) others.put(location, location);
                    }
                } catch (SocketTimeoutException waiting) {
                    // keep listening until the time is up
                }
            }
        } catch (IOException e) {
            // no multicast on this network: nothing found
        }
        List<Renderer> found = new ArrayList<Renderer>();
        Map<String, Boolean> seen = new LinkedHashMap<String, Boolean>();
        int described = 0;
        List<String> order = new ArrayList<String>(preferred.keySet());
        for (String location : others.keySet()) if (!preferred.containsKey(location)) order.add(location);
        for (String location : order) {
            if (++described > 30) break; // a busy network: do not read every device's description
            Renderer renderer = describe(location);
            if (renderer != null && seen.put(renderer.udn, Boolean.TRUE) == null) found.add(renderer);
        }
        return found;
    }

    /** The up, non-loopback networks that can do multicast and have an IPv4 address (Wi-Fi, Ethernet). */
    private static List<NetworkInterface> multicastInterfaces() {
        List<NetworkInterface> list = new ArrayList<NetworkInterface>();
        try {
            Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
            while (all != null && all.hasMoreElements()) {
                NetworkInterface net = all.nextElement();
                if (!net.isUp() || net.isLoopback() || !net.supportsMulticast()) continue;
                boolean v4 = false;
                Enumeration<InetAddress> addresses = net.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    if (addresses.nextElement() instanceof java.net.Inet4Address) v4 = true;
                }
                if (v4) list.add(net);
            }
        } catch (IOException e) {
            // fall back to the default network
        }
        return list;
    }

    /** Reads a device description and returns its AVTransport control point, or null. */
    public static Renderer describe(String locationUrl) {
        try {
            String xml = httpGet(locationUrl);
            String udn = firstTag(xml, "UDN");
            String name = firstTag(xml, "friendlyName");
            Matcher services = Pattern.compile("(?s)<service>(.*?)</service>").matcher(xml);
            while (services.find()) {
                String service = services.group(1);
                String type = firstTag(service, "serviceType");
                if (type == null || !type.contains("AVTransport")) continue;
                String control = firstTag(service, "controlURL");
                if (control == null) continue;
                String base = firstTag(xml, "URLBase");
                String absolute = new URL(new URL(base != null ? base : locationUrl), control).toString();
                return new Renderer(name != null ? unescape(name) : "TV", udn != null ? udn : absolute, absolute, type);
            }
        } catch (IOException e) {
            // unreachable or malformed: not usable
        }
        return null;
    }

    // ---- control ------------------------------------------------------------------------------

    /** Sends the stream to the TV and starts it. @return null when it worked, otherwise a short reason. */
    public static String play(Renderer tv, String streamUrl, String title) {
        return play(tv, streamUrl, title, false);
    }

    /**
     * As above. {@code converted} marks a stream the phone converts on the way (live MPEG-TS, no length, no seeking): the
     * TV is told so (no byte-range support, converted content), otherwise it tries to seek to the end for the length,
     * cannot, and gives up with "unexpected error".
     */
    public static String play(Renderer tv, String streamUrl, String title, boolean converted) {
        String uri = escape(streamUrl);
        // TVs are picky about the description of the video; try the full one, then a plain one, then none.
        String[] descriptions = {escape(didl(streamUrl, title, true, converted)), escape(didl(streamUrl, title, false, converted)), ""};
        String first = null;
        for (String didl : descriptions) {
            first = soap(tv, "SetAVTransportURI",
                "<InstanceID>0</InstanceID><CurrentURI>" + uri + "</CurrentURI><CurrentURIMetaData>" + didl + "</CurrentURIMetaData>");
            if (first == null) break;
        }
        if (first != null) return first + " (sent a " + kindOf(streamUrl) + " link)";
        String played = soap(tv, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>");
        return played == null ? null : played + " (sent a " + kindOf(streamUrl) + " link)";
    }

    /** What kind of address went to the TV, for error messages (never the address itself: it holds the login). */
    static String kindOf(String url) {
        String path = url.toLowerCase(Locale.ROOT);
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        int dot = path.lastIndexOf('.');
        String ext = dot > path.lastIndexOf('/') ? path.substring(dot) : "no-extension";
        String where = path.contains("/movie/") ? "movie" : path.contains("/series/") ? "series" : "live";
        return where + " " + ext;
    }

    public static String pause(Renderer tv) {
        return soap(tv, "Pause", "<InstanceID>0</InstanceID>");
    }

    public static String stop(Renderer tv) {
        return soap(tv, "Stop", "<InstanceID>0</InstanceID>");
    }

    /** @return how far the TV has played the current stream (milliseconds), or -1 when it did not say. */
    public static long position(Renderer tv) {
        String body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
            + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
            + "<s:Body><u:GetPositionInfo xmlns:u=\"" + tv.serviceType + "\"><InstanceID>0</InstanceID></u:GetPositionInfo></s:Body></s:Envelope>";
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(tv.controlUrl).openConnection();
            c.setConnectTimeout(HTTP_TIMEOUT_MS);
            c.setReadTimeout(HTTP_TIMEOUT_MS);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
            c.setRequestProperty("SOAPACTION", "\"" + tv.serviceType + "#GetPositionInfo\"");
            try (OutputStream out = c.getOutputStream()) {
                out.write(body.getBytes(StandardCharsets.UTF_8));
            }
            if (c.getResponseCode() / 100 != 2) return -1;
            return parseTime(firstTag(readAll(c.getInputStream()), "RelTime"));
        } catch (IOException e) {
            return -1;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** "H:MM:SS" or "H:MM:SS.mmm" (an optional leading "+") in milliseconds; -1 when it is not a time. */
    static long parseTime(String t) {
        if (t == null) return -1;
        String[] p = t.trim().replace("+", "").split(":");
        if (p.length != 3) return -1;
        try {
            return (long) ((Long.parseLong(p[0]) * 3600 + Long.parseLong(p[1]) * 60 + Double.parseDouble(p[2])) * 1000);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    static String didl(String url, String title) {
        return didl(url, title, true);
    }

    static String didl(String url, String title, boolean dlnaFlags) {
        return didl(url, title, dlnaFlags, false);
    }

    static String didl(String url, String title, boolean dlnaFlags, boolean converted) {
        String mime = mimeFor(url);
        String features = dlnaFlags
            ? "http-get:*:" + mime + (converted
                ? ":DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=01700000000000000000000000000000"
                : ":DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000")
            : "http-get:*:" + mime + ":*";
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\""
            + " xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">"
            + "<item id=\"0\" parentID=\"0\" restricted=\"1\"><dc:title>" + escape(title == null || title.isEmpty() ? "StreamBros" : title)
            + "</dc:title><upnp:class>object.item.videoItem</upnp:class>"
            + "<res protocolInfo=\"" + escape(features) + "\">" + escape(url) + "</res></item></DIDL-Lite>";
    }

    static String mimeFor(String url) {
        String path = url.toLowerCase(Locale.ROOT);
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        if (path.endsWith(".mkv")) return "video/x-matroska";
        if (path.endsWith(".mp4") || path.endsWith(".m4v")) return "video/mp4";
        if (path.endsWith(".avi")) return "video/x-msvideo";
        if (path.endsWith(".m3u8")) return "application/vnd.apple.mpegurl";
        return "video/mpeg"; // live .ts streams and anything unknown
    }

    private static String soap(Renderer tv, String action, String arguments) {
        String body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
            + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
            + "<s:Body><u:" + action + " xmlns:u=\"" + tv.serviceType + "\">" + arguments + "</u:" + action + "></s:Body></s:Envelope>";
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(tv.controlUrl).openConnection();
            c.setConnectTimeout(HTTP_TIMEOUT_MS);
            c.setReadTimeout(HTTP_TIMEOUT_MS);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
            c.setRequestProperty("SOAPACTION", "\"" + tv.serviceType + "#" + action + "\"");
            try (OutputStream out = c.getOutputStream()) {
                out.write(body.getBytes(StandardCharsets.UTF_8));
            }
            int code = c.getResponseCode();
            if (code >= 200 && code < 300) return null;
            String fault = firstTag(readAll(c.getErrorStream()), "errorDescription");
            return fault != null ? fault : "The TV answered " + code;
        } catch (IOException e) {
            return "Could not reach the TV";
        } finally {
            if (c != null) c.disconnect();
        }
    }

    // ---- small helpers ------------------------------------------------------------------------

    static String httpGet(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(HTTP_TIMEOUT_MS);
            c.setReadTimeout(HTTP_TIMEOUT_MS);
            if (c.getResponseCode() != 200) throw new IOException("status " + c.getResponseCode());
            return readAll(c.getInputStream());
        } finally {
            c.disconnect();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            if (out.size() > MAX_BODY) break;
        }
        in.close();
        return out.toString("UTF-8");
    }

    static String firstTag(String xml, String tag) {
        if (xml == null) return null;
        Matcher m = Pattern.compile("(?s)<" + tag + "(?:\\s[^>]*)?>(.*?)</" + tag + ">").matcher(xml);
        return m.find() ? m.group(1).trim() : null;
    }

    static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;");
    }

    static String unescape(String s) {
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&");
    }
}
