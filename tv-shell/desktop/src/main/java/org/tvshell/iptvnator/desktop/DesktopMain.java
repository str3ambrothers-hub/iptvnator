package org.tvshell.iptvnator.desktop;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.BindException;
import java.net.URI;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.SimpleDateFormat;
import java.util.Date;

/**
 * StreamBros for Windows: starts the embedded backend and web server, then opens the app window and
 * quits when the window is closed.
 *
 * Folders: the installed app (web files) is next to the jars ({@code -Dstreambros.home=...}); the
 * user's data (poster and guide caches, the window's saved logins) lives in
 * {@code %LOCALAPPDATA%\StreamBros}.
 */
public final class DesktopMain {

    /** Fixed: the web app's saved data belongs to this address. */
    static final int PORT = 43329;

    private static volatile PrintStream logFile;

    private DesktopMain() {
    }

    static void log(String message) {
        String line = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()) + " " + message;
        System.err.println(line);
        PrintStream out = logFile;
        if (out != null) out.println(line);
    }

    /** The window this copy opened (Edge or Chrome), so quitting can close it too. */
    private static volatile Process windowProcess;

    /** Closes the window this copy opened; ending only the app would leave an empty window behind. */
    static void closeWindow() {
        Process w = windowProcess;
        if (w == null) return;
        try {
            w.descendants().forEach(ProcessHandle::destroyForcibly);
            w.destroyForcibly();
        } catch (RuntimeException ignored) {
            // leaving anyway
        }
    }

    private static File dataDir() {
        String local = System.getenv("LOCALAPPDATA");
        File base = local != null && !local.isEmpty() ? new File(local) : new File(System.getProperty("user.home"), ".local/share");
        return new File(base, "StreamBros");
    }

    public static void main(String[] args) throws Exception {
        File data = dataDir();
        data.mkdirs();
        try {
            File logs = new File(data, "streambros.log");
            // Keep the log from growing for ever: start fresh when it is over 2 MB.
            logFile = new PrintStream(new FileOutputStream(logs, logs.length() < 2_000_000L), true, "UTF-8");
        } catch (IOException e) {
            logFile = null;
        }
        String home = System.getProperty("streambros.home");
        Path appDir = findAppDir(home);
        boolean noWindow = false;
        for (String arg : args) if ("--no-window".equals(arg)) noWindow = true;

        DesktopServer server = new DesktopServer(appDir, data, PORT);
        boolean started = true;
        try {
            server.begin();
        } catch (BindException e) {
            // Already running. The same build (a second click on the icon): just bring up another window.
            // A different build (an old copy left running after an update): stop it and take over, or the
            // window would show the old version.
            started = false;
            log("already running on port " + PORT);
            if (replaceOtherBuild()) {
                server = new DesktopServer(appDir, data, PORT);
                try {
                    server.begin();
                    started = true;
                    log("replaced a copy of another build");
                } catch (BindException again) {
                    log("could not take over the port");
                }
            }
        }
        log("StreamBros desktop " + (started ? "started" : "reusing the running copy") + "; app folder " + appDir);
        if (noWindow) {
            if (started) Thread.currentThread().join();
            return;
        }

        Process window = BrowserLauncher.open(server.baseUrl(), new File(data, "browser"));
        windowProcess = window;
        if (window == null) {
            log("no Edge or Chrome found; opening the default browser");
            try {
                java.awt.Desktop.getDesktop().browse(URI.create(server.baseUrl()));
            } catch (Exception e) {
                log("could not open a browser: " + e);
                System.exit(2);
            }
        }
        if (!started) {
            System.exit(0);
        }

        // Quit with the window. The window's process ends with it; if it ended at once (the browser
        // handed the window to a copy that was already running) or there is none, the page's
        // heartbeat tells us instead.
        long openedAt = System.currentTimeMillis();
        if (window != null) {
            try {
                window.waitFor();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (window != null && System.currentTimeMillis() - openedAt > 8000) {
            log("window closed");
            System.exit(0);
        }
        // Heartbeat: give the page time to start pinging, then leave once it stops.
        Thread.sleep(20_000);
        while (server.sinceLastBeatMs() < 25_000) Thread.sleep(2_000);
        log("no heartbeat from the window; quitting");
        System.exit(0);
    }

    /**
     * Where the web files are: the installer puts them next to the jars, but exactly where depends on
     * how it was packaged, so look in the likely places for www/index.html instead of trusting one.
     */
    static Path findAppDir(String home) {
        java.util.List<Path> candidates = new java.util.ArrayList<>();
        if (home != null) {
            Path h = Paths.get(home).toAbsolutePath().normalize();
            candidates.add(h);
            if (h.getParent() != null) {
                candidates.add(h.getParent());
                candidates.add(h.getParent().resolve("app"));
            }
        }
        try {
            Path jar = Paths.get(DesktopMain.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Path dir = jar.getParent();
            for (int i = 0; dir != null && i < 3; i++, dir = dir.getParent()) {
                candidates.add(dir);
                candidates.add(dir.resolve("app"));
            }
        } catch (Exception ignored) {
            // fall through to the working directory
        }
        candidates.add(Paths.get("").toAbsolutePath());
        for (Path c : candidates) {
            if (java.nio.file.Files.isRegularFile(c.resolve("www").resolve("index.html"))) {
                return c;
            }
        }
        return candidates.get(0);
    }

    /** Identifies this build (the jar's size and date), so a copy of another build can be told apart. */
    static String buildId() {
        try {
            java.io.File jar = new java.io.File(DesktopMain.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return Long.toHexString(jar.length()) + "-" + Long.toHexString(jar.lastModified() / 1000L);
        } catch (Exception e) {
            return "unknown";
        }
    }

    private static String get(String url) {
        try {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(1500);
            if (c.getResponseCode() != 200) return null;
            try (java.io.InputStream in = c.getInputStream()) {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[256];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                return out.toString("UTF-8").trim();
            }
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean portFree() {
        try (java.net.ServerSocket probe = new java.net.ServerSocket()) {
            probe.setReuseAddress(true);
            probe.bind(new java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), PORT));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** @return true when the port was held by a copy of a different build and is free now. */
    static boolean replaceOtherBuild() {
        String base = "http://127.0.0.1:" + PORT;
        String running = get(base + "/api/desktop-version");
        if (buildId().equals(running)) return false; // the same build: reuse it
        log("the running copy is another build (" + running + ", this is " + buildId() + "); stopping it");
        get(base + "/api/desktop-quit"); // newer copies quit when asked
        long deadline = System.currentTimeMillis() + 2500;
        while (System.currentTimeMillis() < deadline && !portFree()) {
            try { Thread.sleep(150); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
        if (!portFree() && System.getProperty("os.name", "").toLowerCase().contains("win")) {
            // Older copies cannot be asked: end every other StreamBros process.
            try {
                new ProcessBuilder("taskkill", "/F", "/FI", "IMAGENAME eq StreamBros.exe", "/FI", "PID ne " + ProcessHandle.current().pid())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.to(new File("NUL"))).start().waitFor();
            } catch (Exception e) {
                log("taskkill failed: " + e);
            }
        }
        deadline = System.currentTimeMillis() + 6000;
        while (System.currentTimeMillis() < deadline) {
            if (portFree()) return true;
            try { Thread.sleep(200); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
        return false;
    }
}
