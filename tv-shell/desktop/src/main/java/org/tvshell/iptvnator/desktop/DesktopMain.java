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
            // Already running (a second click on the icon): just bring up another window.
            started = false;
            log("already running on port " + PORT);
        }
        log("StreamBros desktop " + (started ? "started" : "reusing the running copy") + "; app folder " + appDir);
        if (noWindow) {
            if (started) Thread.currentThread().join();
            return;
        }

        Process window = BrowserLauncher.open(server.baseUrl(), new File(data, "browser"));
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
}
