package org.tvshell.iptvnator.desktop;

import fi.iki.elonen.NanoHTTPD;
import org.tvshell.iptvnator.backend.DiagnosticRedactor;
import org.tvshell.iptvnator.backend.HttpFetcher;
import org.tvshell.iptvnator.backend.ImageCache;
import org.tvshell.iptvnator.backend.ShellSite;
import org.tvshell.iptvnator.backend.WebBackend;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * The loopback server the app window talks to (the desktop twin of the Fire TV app's
 * {@code TvShellServer}): {@code /api/*} is the embedded backend, everything else the bundled web
 * app. Bound to 127.0.0.1 only, unless the user switched on "other devices on my network"
 * (a {@code lan.txt} file in the data folder): then it listens on every address, but answers only
 * the PC itself and devices on private home-network addresses. The port is fixed because the web
 * app's storage (logins, saved lists) belongs to the address it was opened from.
 */
final class DesktopServer extends NanoHTTPD {

    private static final long MAX_API_BODY_BYTES = 16 * 1024;
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final long IMAGE_CACHE_BYTES = 300L * 1024 * 1024;
    /** Same layout width the Fire TV app uses by default (the desktop layout). */
    private static final int LAYOUT_WIDTH = 1280;

    private final ShellSite site;
    private final WebBackend backend;
    private final int port;
    private final File dataDir;
    private final WindowsUpdate update;
    private final boolean lan;
    private volatile long lastBeatMs = System.currentTimeMillis();

    DesktopServer(Path appDir, File dataDir, int port) {
        this(appDir, dataDir, port, LanAccess.enabled(dataDir));
    }

    DesktopServer(Path appDir, File dataDir, int port, boolean lan) {
        super(lan ? "0.0.0.0" : "127.0.0.1", port);
        this.port = port;
        this.dataDir = dataDir;
        this.update = new WindowsUpdate(appDir);
        this.lan = lan;
        this.site = new ShellSite(new FileAssetSource(appDir), "/api", LAYOUT_WIDTH);
        HttpFetcher fetcher = new HttpFetcher();
        final ImageCache images = new ImageCache(new File(dataDir, "posters"), IMAGE_CACHE_BYTES, fetcher, new DesktopImageTranscoder());
        this.backend = new WebBackend(fetcher, "/api", images);
        this.backend.setGuideCacheDir(new File(dataDir, "guide"));
        this.backend.setStreamingCacheDir(new File(dataDir, "streaming"));
        Thread trimmer = new Thread(new Runnable() {
            @Override
            public void run() {
                images.trim();
            }
        }, "poster-cache-trim");
        trimmer.setDaemon(true);
        trimmer.start();
    }

    void begin() throws IOException {
        start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
    }

    String baseUrl() {
        return "http://127.0.0.1:" + port + "/";
    }

    /** Milliseconds since the app window last said it is open (it pings every few seconds). */
    long sinceLastBeatMs() {
        return System.currentTimeMillis() - lastBeatMs;
    }

    private static Response.IStatus status(final int code) {
        for (Response.Status known : Response.Status.values()) {
            if (known.getRequestStatus() == code) return known;
        }
        final String reason;
        switch (code) {
            case 422: reason = "Unprocessable Entity"; break;
            case 502: reason = "Bad Gateway"; break;
            case 503: reason = "Service Unavailable"; break;
            case 504: reason = "Gateway Timeout"; break;
            default: reason = "Status " + code;
        }
        return new Response.IStatus() {
            @Override
            public String getDescription() {
                return code + " " + reason;
            }

            @Override
            public int getRequestStatus() {
                return code;
            }
        };
    }

    @Override
    public Response serve(IHTTPSession session) {
        String uri = session.getUri();
        boolean here = LanAccess.isThisPc(session.getRemoteIpAddress());
        if (!here && !LanAccess.isHomeNetwork(session.getRemoteIpAddress())) {
            // Never answer addresses outside the home network (a forwarded port, say).
            return error(Response.Status.FORBIDDEN, "not allowed");
        }
        try {
            if (!here && uri.startsWith("/api/desktop-")) {
                // The app's own controls (quit, VLC, the network switch, the window heartbeat) are for
                // this PC only; a TV on the network gets the web app and the provider backend.
                return uri.equals("/api/desktop-beat") ? newFixedLengthResponse(status(204), "text/plain", "")
                    : error(Response.Status.FORBIDDEN, "not allowed");
            }
            if (uri.equals("/api/desktop-beat")) {
                lastBeatMs = System.currentTimeMillis();
                return newFixedLengthResponse(status(204), "text/plain", "");
            }
            if (uri.equals("/api/desktop-lan")) {
                return lanSettings(session);
            }
            if (uri.equals("/api/desktop-version")) {
                return json(DesktopMain.buildId());
            }
            if (uri.equals("/api/desktop-quit")) {
                String host = session.getHeaders().get("host");
                if (host == null || !(host.equals("127.0.0.1:" + port) || host.equals("localhost:" + port))) {
                    return error(Response.Status.FORBIDDEN, "not allowed");
                }
                // A newer build is taking over: leave right after answering.
                new Thread(() -> {
                    try { Thread.sleep(300); } catch (InterruptedException ignored) { /* leaving anyway */ }
                    DesktopMain.closeWindow();
                    System.exit(0);
                }).start();
                return json("ok");
            }
            if (uri.equals("/api/desktop-vlc")) {
                return vlc(session);
            }
            if (uri.equals("/api/desktop-update")) {
                // Looks for, downloads and runs a newer installer. This PC and its own page only.
                String host = session.getHeaders().get("host");
                if (host == null || !(host.equals("127.0.0.1:" + port) || host.equals("localhost:" + port))) {
                    return error(Response.Status.FORBIDDEN, "not allowed");
                }
                Map<String, List<String>> q = session.getParameters();
                if (q.containsKey("install")) return json(update.install());
                if (q.containsKey("check")) return json(update.check());
                return json(update.status());
            }
            if (uri.equals("/api/desktop-vlc-position")) {
                if (!LanAccess.isThisPc(session.getRemoteIpAddress())) return error(Response.Status.FORBIDDEN, "not allowed");
                String host = session.getHeaders().get("host");
                if (host == null || !(host.equals("127.0.0.1:" + port) || host.equals("localhost:" + port))) {
                    return error(Response.Status.FORBIDDEN, "not allowed");
                }
                return json(VlcPositions.json());
            }
            if (uri.startsWith("/api")) {
                String body = null;
                Method method = session.getMethod();
                if (Method.POST.equals(method) || Method.PUT.equals(method)) {
                    long declared = 0;
                    String length = session.getHeaders().get("content-length");
                    if (length != null) {
                        try {
                            declared = Long.parseLong(length.trim());
                        } catch (NumberFormatException e) {
                            return close(error(Response.Status.BAD_REQUEST, "invalid Content-Length"));
                        }
                    }
                    if (declared < 0) return close(error(Response.Status.BAD_REQUEST, "invalid Content-Length"));
                    if (declared > MAX_API_BODY_BYTES) return close(error(Response.Status.PAYLOAD_TOO_LARGE, "request body too large"));
                    body = readBody(session.getInputStream(), (int) declared);
                }
                Map<String, List<String>> query = session.getParameters();
                WebBackend.Response r = backend.handle(method.name(), uri.substring(4), query, body);
                Response response = newFixedLengthResponse(status(r.status), r.contentType, r.openBody(), r.bodyLength());
                for (Map.Entry<String, String> header : r.headers.entrySet()) response.addHeader(header.getKey(), header.getValue());
                return response;
            }
            // A page for checking a TV's browser (which remote buttons reach the page, what it can play).
            if (uri.equals("/tv-check")) uri = "/tvshell-desktop/tv-check.html";
            ShellSite.Resource res = site.serve(uri);
            byte[] bytes = res.body;
            if (uri.equals("/assets/app-config.js") && here) {
                // Tells the web layer it runs in the Windows app: it then pings this server, so the app
                // closes with its window, and skips what only a TV remote needs.
                bytes = (new String(bytes, UTF8) + "window.__STREAMBROS_DESKTOP = true;\n").getBytes(UTF8);
            }
            if (uri.equals("/tvshell/tv.js") && res.status == 200 && here) {
                // tv.js is a deferred script placed before app-config.js, so it can run first: give it the
                // flag itself, on its first line, so it never has to guess which app it is in. A TV on the
                // network gets neither flag: it runs as a plain TV browser (remote keys, no VLC, no PC window).
                bytes = ("window.__STREAMBROS_DESKTOP = true;\n" + new String(bytes, UTF8)).getBytes(UTF8);
            }
            Response response = newFixedLengthResponse(status(res.status), res.contentType, new ByteArrayInputStream(bytes), bytes.length);
            response.addHeader("Cache-Control", res.cacheControl);
            return response;
        } catch (IOException e) {
            DesktopMain.log("serve " + uri + " failed: " + DiagnosticRedactor.redact(e.toString()));
            return error(Response.Status.INTERNAL_ERROR, "I/O error: " + e.getMessage());
        } catch (RuntimeException e) {
            DesktopMain.log("serve " + uri + " crashed: " + DiagnosticRedactor.redact(DiagnosticRedactor.stackTrace(e)));
            return error(Response.Status.INTERNAL_ERROR, "Internal error: " + e);
        } catch (OutOfMemoryError e) {
            DesktopMain.log("serve " + uri + " ran out of memory");
            return newFixedLengthResponse(status(500), "application/json; charset=utf-8",
                "{\"message\":\"The provider response is too large for this computer's memory\",\"status\":500}");
        } catch (StackOverflowError e) {
            return newFixedLengthResponse(status(500), "application/json; charset=utf-8",
                "{\"message\":\"The provider response is too deeply nested\",\"status\":500}");
        }
    }

    /**
     * {@code ?status=1}: whether the network switch is on, whether the running server is listening
     * on the network yet, and the addresses a TV can type. {@code ?on=1|0} changes it (applies the next
     * time the app starts). This PC only.
     */
    private Response lanSettings(IHTTPSession session) {
        String host = session.getHeaders().get("host");
        if (host == null || !(host.equals("127.0.0.1:" + port) || host.equals("localhost:" + port))) {
            return error(Response.Status.FORBIDDEN, "not allowed");
        }
        String on = first(session.getParameters(), "on");
        if (on != null && !LanAccess.set(dataDir, "1".equals(on))) {
            return json("{\"ok\":false}");
        }
        boolean wanted = LanAccess.enabled(dataDir);
        java.util.List<String> urls = new java.util.ArrayList<String>();
        for (String address : LanAccess.homeAddresses()) urls.add("http://" + address + ":" + port + "/");
        return json("{\"ok\":true,\"on\":" + wanted + ",\"active\":" + lan + ",\"urls\":" + jsonList(urls) + "}");
    }

    /** {@code ?check=1} says whether VLC is installed; {@code ?url=...} opens a stream in it ({@code &next=...}, repeated, queues the episodes after it). Same-machine page only. */
    private Response vlc(IHTTPSession session) {
        if (!LanAccess.isThisPc(session.getRemoteIpAddress())) return error(Response.Status.FORBIDDEN, "not allowed");
        String host = session.getHeaders().get("host");
        if (host == null || !(host.equals("127.0.0.1:" + port) || host.equals("localhost:" + port))) {
            return error(Response.Status.FORBIDDEN, "not allowed");
        }
        Map<String, List<String>> q = session.getParameters();
        try {
            String custom = first(q, "vlcPath");
            String options = first(q, "vlcArgs");
            if (q.containsKey("check")) {
                if (q.containsKey("vlcArgs")) {
                    java.util.List<String> ignored = new java.util.ArrayList<String>();
                    java.util.List<String> accepted = VlcLauncher.parseOptions(options, ignored);
                    return json("{\"args\":" + jsonList(accepted) + ",\"ignored\":" + jsonList(ignored) + "}");
                }
                java.io.File found = VlcLauncher.find(custom);
                boolean typed = custom != null && !custom.trim().isEmpty();
                return json("{\"installed\":" + (found != null) + ",\"typed\":" + typed + ",\"path\":"
                    + (found == null ? "\"\"" : "\"" + found.getAbsolutePath().replace("\\", "\\\\").replace("\"", "") + "\"") + "}");
            }
            String url = first(q, "url");
            String title = first(q, "title");
            int cache = 1500;
            try {
                String c = first(q, "cache");
                if (c != null) cache = Integer.parseInt(c.trim());
            } catch (NumberFormatException ignored) {
                // keep the default
            }
            if (VlcLauncher.findForPlayback(custom) == null) return json("{\"ok\":false,\"reason\":\"not-installed\"}");
            List<String> following = q.get("next");
            int start = 0;
            try {
                String st = first(q, "start");
                if (st != null) start = Integer.parseInt(st.trim());
            } catch (NumberFormatException ignored) {
                // start at the beginning
            }
            boolean ok = VlcLauncher.open(url, title, cache, custom, options, following, start, "1".equals(first(q, "track")));
            return json(ok ? "{\"ok\":true}" : "{\"ok\":false,\"reason\":\"bad-url\"}");
        } catch (IOException e) {
            DesktopMain.log("VLC could not be started: " + DiagnosticRedactor.redact(e.toString()));
            return json("{\"ok\":false,\"reason\":\"start-failed\"}");
        }
    }

    private static String jsonList(java.util.List<String> items) {
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) out.append(',');
            out.append('"').append(items.get(i).replace("\\", "").replace("\"", "")).append('"');
        }
        return out.append(']').toString();
    }

    private static String first(Map<String, List<String>> q, String key) {
        List<String> v = q.get(key);
        return v == null || v.isEmpty() ? null : v.get(0);
    }

    private static Response json(String text) {
        Response r = newFixedLengthResponse(status(200), "application/json; charset=utf-8", text);
        r.addHeader("Cache-Control", "no-store");
        return r;
    }

    private static String readBody(InputStream in, int length) throws IOException {
        if (length <= 0) return null;
        byte[] data = new byte[length];
        int off = 0;
        while (off < length) {
            int read = in.read(data, off, length - off);
            if (read == -1) break;
            off += read;
        }
        String text = new String(data, 0, off, UTF8).trim();
        return text.isEmpty() ? null : text;
    }

    @Override
    protected boolean useGzipWhenAccepted(Response r) {
        return false;
    }

    private static Response close(Response response) {
        response.addHeader("Connection", "close");
        return response;
    }

    private static Response error(Response.IStatus status, String message) {
        return newFixedLengthResponse(status, "text/plain; charset=utf-8", message == null ? "" : message);
    }
}
