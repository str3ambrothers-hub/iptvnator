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

    /** Tokens whose film is served with its sound converted (DTS -> AAC), and the conversion running for each. */
    private final java.util.Set<String> convertTokens = Collections.synchronizedSet(new java.util.HashSet<String>());
    private final Map<String, java.io.Closeable> runningConversions = new java.util.concurrent.ConcurrentHashMap<String, java.io.Closeable>();

    /** Told about what the relay sees (stream opened, provider dropped, reconnected), for the notification. */
    interface Listener { void onEvent(String line); }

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
        String ip = lanAddress();
        if (ip == null) return null;
        try {
            if (!wasStarted()) start(NanoHTTPD.SOCKET_READ_TIMEOUT, true);
        } catch (IOException e) {
            return null;
        }
        String token = UUID.randomUUID().toString().replace("-", "");
        origins.put(token, originUrl);
        return "http://" + ip + ":" + getListeningPort() + "/relay/" + token + "/stream" + extensionOf(originUrl);
    }

    /**
     * Like {@link #urlFor}, but the TV gets the film as an MPEG transport stream whose sound the phone converts
     * to AAC while it relays (the video is copied untouched). @return the address, or null without Wi-Fi.
     */
    synchronized String urlForConverted(String originUrl) {
        String url = urlFor(originUrl);
        if (url == null) return null;
        String[] parts = url.split("/");
        convertTokens.add(parts[parts.length - 2]);
        return url.substring(0, url.lastIndexOf('/')) + "/stream.ts";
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
        if (convertTokens.contains(parts[2])) return serveConverted(session, parts[2], origin);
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
     * The film with its sound converted: provider -> converter thread (FFmpeg, video copied, sound to AAC) ->
     * pipe -> TV. Always from the start (no seeking: the converted stream has no fixed length). A new request
     * for the same film stops the previous conversion, so the provider sees one connection.
     */
    private Response serveConverted(IHTTPSession session, final String token, final String origin) {
        Response r;
        if (session.getMethod() == Method.HEAD) {
            r = newChunkedResponse(status(200), "video/mpeg", new java.io.ByteArrayInputStream(new byte[0]));
        } else {
            java.io.Closeable previous = runningConversions.remove(token);
            if (previous != null) {
                try { previous.close(); } catch (IOException ignored) { }
            }
            final ResumingInput source = new ResumingInput(origin);
            final java.io.PipedInputStream toTv = new java.io.PipedInputStream(1 << 20);
            final java.io.PipedOutputStream fromConverter;
            try {
                fromConverter = new java.io.PipedOutputStream(toTv);
            } catch (IOException e) {
                return plain(500, "pipe");
            }
            runningConversions.put(token, source);
            tvOpens++;
            note("TV opened the film; converting its DTS sound to AAC (#" + tvOpens + ")");
            final long started = System.currentTimeMillis();
            new Thread(new Runnable() {
                @Override public void run() {
                    String error = org.tvshell.iptvnator.ffmpeg.CastConvert.convert(source, fromConverter);
                    long secs = (System.currentTimeMillis() - started) / 1000;
                    if (error != null && !source.closed) note("Sound conversion stopped after " + secs + " s: " + error);
                    else if (!source.closed) note("Sound conversion reached the end of the film");
                    try { fromConverter.close(); } catch (IOException ignored) { }
                    try { source.close(); } catch (IOException ignored) { }
                    runningConversions.remove(token, source);
                }
            }, "cast-convert").start();
            InputStream body = new java.io.FilterInputStream(toTv) {
                @Override public void close() throws IOException {
                    try { super.close(); } finally { source.close(); }
                }
            };
            r = newChunkedResponse(status(200), "video/mpeg", body);
        }
        r.addHeader("Accept-Ranges", "none");
        r.addHeader("transferMode.dlna.org", "Streaming");
        r.addHeader("contentFeatures.dlna.org", "DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=01700000000000000000000000000000");
        return r;
    }

    /**
     * The provider's file read from the start; when the connection breaks mid-film it is reopened at the same
     * byte (HTTP Range), up to 4 times in a row, so a short provider hiccup does not end the cast.
     */
    static final class ResumingInput extends InputStream {
        private final String origin;
        private HttpURLConnection conn;
        private InputStream in;
        private long position;
        private int failedInARow;
        volatile boolean closed;

        ResumingInput(String origin) {
            this.origin = origin;
        }

        private void open() throws IOException {
            HttpURLConnection c = (HttpURLConnection) new URL(origin).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", AGENT);
            if (position > 0) c.setRequestProperty("Range", "bytes=" + position + "-");
            int code = c.getResponseCode();
            if (code >= 400 || (position > 0 && code != 206)) {
                c.disconnect();
                throw new IOException("provider answered " + code);
            }
            conn = c;
            in = c.getInputStream();
        }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override public int read(byte[] buf, int off, int len) throws IOException {
            while (!closed) {
                try {
                    if (in == null) open();
                    int n = in.read(buf, off, len);
                    if (n > 0) {
                        position += n;
                        failedInARow = 0;
                    }
                    return n;
                } catch (IOException e) {
                    if (closed) return -1;
                    drop();
                    if (++failedInARow > 4) throw e;
                    try {
                        Thread.sleep(failedInARow == 1 ? 300 : 1500);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                }
            }
            return -1;
        }

        private void drop() {
            try { if (in != null) in.close(); } catch (IOException ignored) { }
            if (conn != null) conn.disconnect();
            in = null;
            conn = null;
        }

        @Override public void close() throws IOException {
            closed = true;
            drop();
        }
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
