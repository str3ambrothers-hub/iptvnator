package org.tvshell.iptvnator.server;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import fi.iki.elonen.NanoHTTPD;

/**
 * Phone build only: a small web server on the Wi-Fi that passes a stream from the provider on to the TV
 * ("via the phone"). Used when a TV refuses the provider's address itself (it checks it, follows a redirect
 * badly, or is turned away by the provider): the TV then only talks to the phone. Only addresses the phone
 * registered a moment ago are served, under a random name, and only to the local network.
 */
final class CastRelay extends NanoHTTPD {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36";
    private static final int MAX_ENTRIES = 8;

    private final Map<String, String> origins = Collections.synchronizedMap(new LinkedHashMap<String, String>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > MAX_ENTRIES;
        }
    });

    /** Told about what the relay sees (stream opened, provider dropped, reconnected), for the notification. */
    interface Listener {
        void onEvent(String line);

        /** The converted film reached its end (every byte went to the TV), not stopped by a restart or an error. */
        void onEnded();
    }

    /** Tokens whose stream goes through the FFmpeg program (DTS sound turned into AC3). */
    private final java.util.Set<String> converting = Collections.synchronizedSet(new java.util.HashSet<String>());
    /** No byte ranges, converted content, streaming transfer: what a live converted MPEG-TS stream is. */
    private static final String CONVERTED_FEATURES = "DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=01700000000000000000000000000000";

    private volatile Listener listener;
    private volatile int reconnects;
    private volatile int tvOpens;

    CastRelay() {
        super(0);
    }

    void setListener(Listener l) {
        listener = l;
    }

    private void note(String line) {
        String stamp = new java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(new java.util.Date());
        Listener l = listener;
        if (l != null) l.onEvent(stamp + " " + line);
    }

    /** @return the address the TV should open for {@code originUrl}, or null when the phone has no Wi-Fi address. */
    synchronized String urlFor(String originUrl) {
        return urlFor(originUrl, false);
    }

    /** As above; with a {@code program}, the stream's DTS sound is converted to AC3 on the way (MPEG-TS out). */
    synchronized String urlFor(String originUrl, boolean convert) {
        return urlFor(originUrl, convert, null);
    }

    private final Map<String, DtsVariant> variants = Collections.synchronizedMap(new java.util.HashMap<String, DtsVariant>());
    private final Map<String, Long> declaredLengths = Collections.synchronizedMap(new java.util.HashMap<String, Long>());

    private final Map<String, Long> startOffsets = Collections.synchronizedMap(new java.util.HashMap<String, Long>());
    private final java.util.Set<Warm> active = Collections.synchronizedSet(new java.util.HashSet<Warm>());

    synchronized String urlFor(String originUrl, boolean convert, DtsVariant variant) {
        return urlFor(originUrl, convert, variant, 0);
    }

    /** As above; {@code startMs} > 0 starts the converted film at that time (only for films the converter can jump into). */
    synchronized String urlFor(String originUrl, boolean convert, DtsVariant variant, long startMs) {
        String ip = lanAddress();
        if (ip == null) return null;
        try {
            if (!wasStarted()) start(NanoHTTPD.SOCKET_READ_TIMEOUT, true);
        } catch (IOException e) {
            return null;
        }
        String token = UUID.randomUUID().toString().replace("-", "");
        origins.put(token, originUrl);
        if (convert) {
            converting.add(token);
            variants.put(token, variant == null ? DtsVariant.DEFAULT : variant);
            if (startMs > 0) startOffsets.put(token, startMs);
        }
        return "http://" + ip + ":" + getListeningPort() + "/relay/" + token + "/stream" + (convert ? (variant == null ? DtsVariant.DEFAULT : variant).ext() : extensionOf(originUrl));
    }

    static String extensionOf(String url) {
        String path = url.toLowerCase(Locale.ROOT);
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        int dot = path.lastIndexOf('.');
        if (dot > path.lastIndexOf('/') && path.length() - dot <= 6) return path.substring(dot);
        return ".ts";
    }

    private static String lanAddress() {
        try {
            Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
            String fallback = null;
            while (all != null && all.hasMoreElements()) {
                NetworkInterface n = all.nextElement();
                if (!n.isUp() || n.isLoopback()) continue;
                for (Enumeration<InetAddress> a = n.getInetAddresses(); a.hasMoreElements(); ) {
                    InetAddress addr = a.nextElement();
                    if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress()) continue;
                    if (addr.isSiteLocalAddress() && n.getName().startsWith("wlan")) return addr.getHostAddress();
                    if (addr.isSiteLocalAddress() && fallback == null) fallback = addr.getHostAddress();
                }
            }
            return fallback;
        } catch (java.net.SocketException e) {
            return null;
        }
    }

    private static Response.IStatus status(final int code) {
        for (Response.Status known : Response.Status.values()) {
            if (known.getRequestStatus() == code) return known;
        }
        return new Response.IStatus() {
            @Override public String getDescription() { return code + " Status"; }
            @Override public int getRequestStatus() { return code; }
        };
    }

    private static Response plain(int code, String text) {
        return newFixedLengthResponse(status(code), "text/plain; charset=utf-8", text);
    }

    @Override
    public Response serve(IHTTPSession session) {
        String[] parts = session.getUri().split("/");
        // "", "relay", token, "stream.ext"
        if (parts.length < 3 || !parts[1].equals("relay")) return plain(404, "not found");
        String origin = origins.get(parts[2]);
        if (origin == null) return plain(404, "not found");
        if (converting.contains(parts[2])) {
            String ua = session.getHeaders().get("user-agent");
            note("TV asked: " + session.getMethod() + " range=" + session.getHeaders().get("range")
                    + " " + (ua == null ? "" : ua.substring(0, Math.min(40, ua.length()))));
            if (session.getMethod() == Method.HEAD) {
                // A TV often asks with HEAD first: answer at once, without starting the converter.
                // A plain empty answer with a length, as the first builds sent (the TV then went on to ask for the stream);
                // the version without a length made this TV stop after the HEAD and refuse the address.
                DtsVariant hv = variants.get(parts[2]);
                Long known = declaredLengths.get(parts[2]);
                String hmime = hv == null ? "video/mpeg" : hv.mime();
                Response head = known != null && known > 0
                        ? newFixedLengthResponse(status(200), hmime, new java.io.ByteArrayInputStream(new byte[0]), known)
                        : newFixedLengthResponse(status(200), hmime, "");
                head.addHeader("Accept-Ranges", "none");
                head.addHeader("transferMode.dlna.org", "Streaming");
                head.addHeader("contentFeatures.dlna.org", CONVERTED_FEATURES);
                return head;
            }
            return serveConverted(parts[2], origin);
        }
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(origin).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", AGENT);
            String range = session.getHeaders().get("range");
            if (range != null) c.setRequestProperty("Range", range);
            int code = c.getResponseCode();
            if (code >= 400) {
                c.disconnect();
                return plain(code, "the provider answered " + code);
            }
            String type = c.getContentType();
            String lowerOrigin = origin.toLowerCase(Locale.ROOT);
            boolean playlist = lowerOrigin.contains(".m3u8") || (type != null && type.toLowerCase(Locale.ROOT).contains("mpegurl"));
            if (playlist) {
                String text = new String(readAll(c.getInputStream()), UTF8);
                c.disconnect();
                return newFixedLengthResponse(status(200), "application/vnd.apple.mpegurl", absolutize(text, new URL(c.getURL().toString())));
            }
            long length = c.getContentLengthLong();
            InputStream body;
            if (length < 0 && range == null) {
                // A live stream: when the provider cuts the connection, reconnect here and keep feeding the TV
                // the same connection, so the TV never sees the stream end and jumps back.
                tvOpens++;
                note("TV opened the stream (#" + tvOpens + ")");
                body = new LiveStream(origin, c);
            } else {
                final HttpURLConnection conn = c;
                body = new java.io.FilterInputStream(c.getInputStream()) {
                    @Override public void close() throws IOException {
                        try { super.close(); } finally { conn.disconnect(); }
                    }
                };
            }
            String mime = type != null ? type : mimeFromExtension(origin);
            Response r = length >= 0
                ? newFixedLengthResponse(status(code), mime, body, length)
                : newChunkedResponse(status(code), mime, body);
            String contentRange = c.getHeaderField("Content-Range");
            if (contentRange != null) r.addHeader("Content-Range", contentRange);
            r.addHeader("Accept-Ranges", c.getHeaderField("Accept-Ranges") != null ? c.getHeaderField("Accept-Ranges") : "none");
            r.addHeader("transferMode.dlna.org", "Streaming");
            return r;
        } catch (IOException e) {
            if (c != null) c.disconnect();
            return plain(502, "could not reach the provider");
        }
    }

    /**
     * The stream with its DTS sound turned into AC3: the provider's bytes go into the FFmpeg program, its MPEG-TS
     * output goes to the TV. Live streams reconnect as in the plain relay. The TV cannot seek in it (no ranges).
     */
    /** A running converter: started before the TV asks, so the first film data is ready when it does. */
    private final class Warm {
        final DtsConversion conv;
        final PrefetchStream ahead;
        final InputStream source;
        final HttpURLConnection conn;
        final long createdAt = System.currentTimeMillis();
        long declared = -1;
        volatile boolean stalled;

        Warm(DtsConversion conv, PrefetchStream ahead, InputStream source, HttpURLConnection conn) {
            this.conv = conv;
            this.ahead = ahead;
            this.source = source;
            this.conn = conn;
        }

        /**
         * Ends the conversion (frees the provider's connection) but leaves the TV's stream open: the TV plays what it
         * has buffered and then waits, instead of seeing a stream that ended early (it shows a network error for that).
         */
        void stall() {
            stalled = true;
            active.remove(this);
            conv.cancel();
        }

        void destroy() {
            active.remove(this);
            conv.cancel();
            try { ahead.close(); } catch (IOException ignored) { }
            if (source != null) {
                try { source.close(); } catch (IOException ignored) { }
            }
            if (conn != null) conn.disconnect();
        }
    }

    /** Stops every running or prepared conversion (before a restart at another time); the TV's open stream ends. */
    void stopConversions() {
        java.util.List<Warm> all;
        synchronized (active) { all = new java.util.ArrayList<Warm>(active); }
        warm.clear();
        for (Warm w : all) w.destroy();
    }

    /** As {@link #stopConversions()}, but the TV's open stream is held open (it waits for its next address). */
    void stallConversions() {
        java.util.List<Warm> all;
        synchronized (active) { all = new java.util.ArrayList<Warm>(active); }
        warm.clear();
        for (Warm w : all) w.stall();
    }

    private final Map<String, Warm> warm = Collections.synchronizedMap(new java.util.HashMap<String, Warm>());

    /**
     * Starts the converter for a relay address made with a converter and waits until the first film data is ready
     * (a TV gives up after a few seconds of silence and rejects anything that is not a real stream, so it must not be
     * told to play before that). @return false when no data came within {@code timeoutMs}.
     */
    boolean warmUp(String relayUrl, long timeoutMs) {
        int at = relayUrl.indexOf("/relay/");
        if (at < 0) return false;
        String token = relayUrl.substring(at + 7).split("/")[0];
        String origin = origins.get(token);
        if (origin == null) return false;
        long t0 = System.currentTimeMillis();
        final Warm w;
        try {
            w = startConversion(token, origin);
        } catch (IOException e) {
            note("Converter could not start: " + e.getMessage());
            return false;
        }
        if (!w.ahead.awaitData(timeoutMs, 1024L * 1024)) {
            note("Converter gave no film data within " + (System.currentTimeMillis() - t0) / 1000 + " s"
                    + (w.conv.lastError().isEmpty() ? "" : ": " + w.conv.lastError()));
            w.destroy();
            return false;
        }
        note("Converter ready after " + (System.currentTimeMillis() - t0) + " ms; sending " + w.conv.summary());
        note("Telling the TV to play");
        warm.put(token, w);
        final String key = token;
        Thread expire = new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(90000); } catch (InterruptedException e) { return; }
                if (warm.remove(key) == w) w.destroy(); // the TV never came for it
            }
        }, "dts-warm-expire");
        expire.setDaemon(true);
        expire.start();
        return true;
    }

    /** Opens the provider's stream and starts the converter on it (nothing is sent to the TV yet). */
    private Warm startConversion(String token, String origin) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(origin).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", AGENT);
        int code = c.getResponseCode();
        if (code >= 400) {
            c.disconnect();
            throw new IOException("the provider answered " + code);
        }
        final long sourceLength = c.getContentLengthLong();
        final boolean live = sourceLength < 0;
        DtsVariant variant = variants.get(token);
        if (variant == null) variant = DtsVariant.DEFAULT;
        // A film (known length) on a plain http:// address is opened by FFmpeg itself: it can seek in it (an MP4's
        // track list is at the end) and reconnects. Live streams and https:// addresses are piped in.
        final boolean direct = !live && origin.startsWith("http://");
        if (variant.declareLength && !live) declaredLengths.put(token, sourceLength); else declaredLengths.remove(token);
        final InputStream source;
        if (direct) {
            c.disconnect();
            source = new java.io.ByteArrayInputStream(new byte[0]);
        } else {
            source = live ? new LiveStream(origin, c) : c.getInputStream();
        }
        final DtsConversion conv = DtsConverter.start(direct ? origin : null, direct ? null : source, variant,
                direct && startOffsets.containsKey(token) ? startOffsets.get(token) : 0);
        // Up to 32 MB of converted film is kept ahead of the TV so a converter that works in bursts still reaches the
        // TV as a steady flow; the converter simply waits when the buffer is full.
        PrefetchStream ahead = new PrefetchStream(conv.output(), 32L * 1024 * 1024, 1024L * 1024, 2500);
        Warm made = new Warm(conv, ahead, direct ? null : source, direct ? null : c);
        active.add(made);
        made.declared = variant.declareLength && !live ? sourceLength : -1;
        note("Sending as: " + variant.label);
        return made;
    }

    private Response serveConverted(String token, String origin) {
        Warm w = warm.remove(token);
        if (w == null) {
            try {
                w = startConversion(token, origin);
            } catch (IOException e) {
                return plain(502, "could not reach the provider or start the converter: " + e.getMessage());
            }
        }
        final Warm session = w;
        tvOpens++;
        note("TV opened the stream (#" + tvOpens + "); " + (System.currentTimeMillis() - session.createdAt) / 1000
                + " s after the converter started");
        final PrefetchStream ahead = session.ahead;
        InputStream body = new java.io.FilterInputStream(ahead) {
            private long sent;
            private final long openedAt = System.currentTimeMillis();
            @Override public int read(byte[] b, int off, int len) throws IOException {
                int n;
                try {
                    n = super.read(b, off, len);
                } catch (IOException e) {
                    if (!session.stalled) throw e;
                    n = -1;
                }
                if (n < 0 && session.stalled) {
                    // Jumping to another time: keep this connection open (no data) until the TV moves to the new
                    // address and closes it, at most two minutes.
                    note("Holding the old stream open while jumping");
                    long until = System.currentTimeMillis() + 120000;
                    while (System.currentTimeMillis() < until) {
                        try { Thread.sleep(500); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                    }
                    return -1;
                }
                if (n > 0) {
                    if (sent == 0) note("First bytes for the TV after " + (System.currentTimeMillis() - openedAt) + " ms");
                    long before = sent;
                    sent += n;
                    if (before < 1024 * 1024 && sent >= 1024 * 1024) note("1 MB for the TV after " + (System.currentTimeMillis() - openedAt) + " ms");
                }
                if (n < 0) {
                    note("Converted stream ended after " + (sent / 1024) + " KB sent to the TV");
                    String err = session.conv.lastError();
                    if (!err.isEmpty()) note("Converter stopped: " + err);
                    else {
                        Listener l = listener;
                        if (l != null) l.onEnded();
                    }
                }
                return n;
            }
            @Override public void close() throws IOException {
                try { super.close(); } finally {
                    session.destroy();
                    note("TV closed the converted stream (" + (sent / 1024) + " KB sent)");
                }
            }
        };
        DtsVariant sv = variants.get(token);
        String smime = sv == null ? "video/mpeg" : sv.mime();
        Response r = session.declared > 0
                ? newFixedLengthResponse(status(200), smime, body, session.declared)
                : newChunkedResponse(status(200), smime, body);
        r.addHeader("Accept-Ranges", "none");
        r.addHeader("transferMode.dlna.org", "Streaming");
        r.addHeader("contentFeatures.dlna.org", CONVERTED_FEATURES);
        return r;
    }

    /** The provider's live stream that quietly reopens itself when the provider ends or breaks the connection. */
    private final class LiveStream extends InputStream {
        private final String origin;
        private HttpURLConnection conn;
        private InputStream in;
        private boolean closed;
        private long startedAt = System.currentTimeMillis();
        private int failedInARow;

        LiveStream(String origin, HttpURLConnection first) throws IOException {
            this.origin = origin;
            this.conn = first;
            this.in = first.getInputStream();
        }

        private boolean reopen(String why) {
            long played = (System.currentTimeMillis() - startedAt) / 1000;
            while (!closed && failedInARow < 4) {
                dropCurrent();
                try {
                    Thread.sleep(failedInARow == 0 ? 200 : 1000);
                    HttpURLConnection c = (HttpURLConnection) new URL(origin).openConnection();
                    c.setConnectTimeout(10000);
                    c.setReadTimeout(30000);
                    c.setInstanceFollowRedirects(true);
                    c.setRequestProperty("User-Agent", AGENT);
                    if (c.getResponseCode() >= 400) {
                        c.disconnect();
                        failedInARow++;
                        continue;
                    }
                    conn = c;
                    in = c.getInputStream();
                    startedAt = System.currentTimeMillis();
                    failedInARow = 0;
                    reconnects++;
                    note("Provider " + why + " after " + played + " s; reconnected (" + reconnects + " so far)");
                    return true;
                } catch (IOException e) {
                    failedInARow++;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            if (!closed) note("Provider " + why + " after " + played + " s; could not reconnect");
            return false;
        }

        private void dropCurrent() {
            try { if (in != null) in.close(); } catch (IOException ignored) { }
            if (conn != null) conn.disconnect();
        }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override public int read(byte[] buf, int off, int len) throws IOException {
            while (!closed) {
                int n;
                String why;
                try {
                    n = in.read(buf, off, len);
                    if (n > 0) return n;
                    why = "ended the stream";
                } catch (IOException e) {
                    if (closed) return -1;
                    why = "dropped the connection";
                }
                if (!reopen(why)) return -1;
            }
            return -1;
        }

        @Override public void close() {
            if (closed) return;
            closed = true;
            note("TV closed the stream");
            dropCurrent();
        }
    }

    private static String mimeFromExtension(String url) {
        String ext = extensionOf(url);
        if (ext.equals(".mp4") || ext.equals(".m4v")) return "video/mp4";
        if (ext.equals(".mkv")) return "video/x-matroska";
        if (ext.equals(".avi")) return "video/x-msvideo";
        return "video/mpeg";
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            if (out.size() > 4 * 1024 * 1024) break;
        }
        in.close();
        return out.toByteArray();
    }

    /** Playlist lines and URI="..." attributes made absolute, so the TV fetches segments from the provider as they are. */
    static String absolutize(String playlist, URL base) {
        StringBuilder out = new StringBuilder();
        for (String line : playlist.split("\r?\n", -1)) {
            String t = line.trim();
            if (t.isEmpty()) {
                out.append(line);
            } else if (t.startsWith("#")) {
                out.append(rewriteUriAttributes(line, base));
            } else {
                out.append(resolve(base, t));
            }
            out.append('\n');
        }
        return out.toString();
    }

    private static String rewriteUriAttributes(String line, URL base) {
        int at = line.indexOf("URI=\"");
        if (at < 0) return line;
        int start = at + 5;
        int end = line.indexOf('"', start);
        if (end < 0) return line;
        return line.substring(0, start) + resolve(base, line.substring(start, end)) + line.substring(end);
    }

    private static String resolve(URL base, String ref) {
        try {
            return new URL(base, ref).toString();
        } catch (IOException e) {
            return ref;
        }
    }
}
