package org.tvshell.iptvnator.desktop;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Hands a stream to VLC when the person has chosen it as the player (Windows' own video playback
 * often cannot open IPTV streams). VLC is found in its usual install folders; nothing is bundled.
 */
final class VlcLauncher {

    private VlcLauncher() {
    }

    /** A location typed in Settings: only an existing VLC program counts (nothing else may be started). */
    static File custom(String path) {
        if (path == null) return null;
        String trimmed = path.trim();
        if (trimmed.length() > 1 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) trimmed = trimmed.substring(1, trimmed.length() - 1).trim();
        if (trimmed.isEmpty() || trimmed.length() > 1024) return null;
        File file = new File(trimmed);
        // A folder is fine too (the install folder): look for vlc.exe inside it.
        if (file.isDirectory()) file = new File(file, "vlc.exe");
        String name = file.getName().toLowerCase();
        if (!(name.equals("vlc.exe") || name.equals("vlc"))) return null;
        return file.isFile() ? file : null;
    }

    /** The VLC that ships inside the app folder (the Windows package), when there is one. */
    static File bundled() {
        String home = System.getProperty("streambros.home");
        if (home == null || home.isEmpty()) return null;
        // jpackage puts the app's extra files next to StreamBros.exe, which is one level above the folder
        // with the jars ($APPDIR); the staging folder used for tests has them inside it.
        File base = new File(home);
        File[] roots = {base, base.getParentFile()};
        for (File root : roots) {
            if (root == null) continue;
            File vlc = new File(new File(root, "vlc"), "vlc.exe");
            if (vlc.isFile()) return vlc;
        }
        return null;
    }

    static File find() {
        return find(null);
    }

    /** The VLC to use: the one typed in Settings when there is one, else the usual install folders. */
    /** For playing: a typed location that is wrong falls back to the VLC that ships with the app or is installed. */
    static File findForPlayback(String customPath) {
        File typed = find(customPath);
        return typed != null ? typed : find(null);
    }

    static File find(String customPath) {
        if (customPath != null && !customPath.trim().isEmpty()) return custom(customPath);
        File bundled = bundled();
        if (bundled != null) return bundled;
        List<String> paths = new ArrayList<String>();
        String[] roots = {System.getenv("ProgramFiles"), System.getenv("ProgramFiles(x86)"), System.getenv("ProgramW6432"),
            System.getenv("LOCALAPPDATA") == null ? null : System.getenv("LOCALAPPDATA") + "\\Programs"};
        for (String root : roots) {
            if (root == null || root.isEmpty()) continue;
            paths.add(root + "\\VideoLAN\\VLC\\vlc.exe");
        }
        // Not Windows (testing elsewhere).
        paths.add("/usr/bin/vlc");
        paths.add("/Applications/VLC.app/Contents/MacOS/VLC");
        for (String path : paths) {
            File file = new File(path);
            if (file.isFile()) return file;
        }
        return null;
    }

    /** VLC options a person may set. Anything else is ignored (an option could otherwise run programs or write files). */
    private static final java.util.Set<String> OPTIONS = new java.util.HashSet<String>(java.util.Arrays.asList(
        // window
        "--fullscreen", "-f", "--no-fullscreen", "--video-on-top", "--no-video-title-show", "--video-title-show",
        "--no-video-deco", "--qt-minimal-view", "--no-qt-fs-controller", "--no-qt-error-dialogs", "--no-qt-privacy-ask",
        "--width", "--height", "--video-x", "--video-y", "--no-osd", "--osd",
        // picture
        "--aspect-ratio", "--zoom", "--deinterlace", "--deinterlace-mode", "--autoscale", "--no-autoscale", "--crop",
        // subtitles
        "--no-spu", "--spu", "--sub-track", "--sub-language", "--sub-autodetect-file", "--no-sub-autodetect-file",
        "--freetype-rel-fontsize", "--freetype-color", "--sub-margin", "--sub-text-scale",
        // sound
        "--audio-language", "--audio-track", "--volume", "--gain", "--no-audio",
        // playback
        "--start-time", "--stop-time", "--rate", "--loop", "--no-loop", "--play-and-exit", "--one-instance",
        "--no-one-instance", "--playlist-enqueue", "--no-playlist-enqueue", "--network-caching", "--live-caching",
        "--file-caching", "--avcodec-hw", "--avcodec-threads", "--http-reconnect", "--no-http-reconnect"));

    /** Splits what was typed on spaces and keeps only the allowed options, in a safe form (--name or --name=value). */
    static List<String> parseOptions(String text, List<String> ignored) {
        List<String> accepted = new ArrayList<String>();
        if (text == null) return accepted;
        String trimmed = text.trim();
        if (trimmed.length() > 600) trimmed = trimmed.substring(0, 600);
        for (String token : trimmed.split("\\s+")) {
            if (token.isEmpty()) continue;
            int eq = token.indexOf('=');
            String name = eq < 0 ? token : token.substring(0, eq);
            String value = eq < 0 ? null : token.substring(eq + 1);
            boolean ok = OPTIONS.contains(name)
                && (value == null || value.matches("[A-Za-z0-9_.,:+\\-#]{0,64}"));
            if (ok) accepted.add(token);
            else if (ignored != null) ignored.add(token);
        }
        return accepted;
    }

    /** Only plain web stream addresses go to VLC: nothing that could be read as an option or a local file. */
    static boolean isStreamUrl(String url) {
        if (url == null || url.length() > 4096) return false;
        if (!(url.startsWith("http://") || url.startsWith("https://"))) return false;
        for (int i = 0; i < url.length(); i++) {
            if (Character.isWhitespace(url.charAt(i)) || Character.isISOControl(url.charAt(i))) return false;
        }
        return true;
    }

    /** @return true when VLC was started. */
    static boolean open(String url, String title, int cacheMs, String customPath) throws IOException {
        return open(url, title, cacheMs, customPath, null);
    }

    /** @param options extra options typed in Settings (checked against the allowed list; they come after ours so they win). */
    static boolean open(String url, String title, int cacheMs, String customPath, String options) throws IOException {
        return open(url, title, cacheMs, customPath, options, null);
    }

    /** Most episodes queued behind the one that was picked (a long season; each is only a link). */
    static final int MAX_QUEUED = 60;

    /**
     * @param more links of the episodes that follow, in order: VLC plays them one after another (nothing is
     *             queued that is not a plain http(s) stream link).
     */
    static boolean open(String url, String title, int cacheMs, String customPath, String options, List<String> more) throws IOException {
        return open(url, title, cacheMs, customPath, options, more, 0, false);
    }

    /**
     * @param startSeconds start this far in (0 = the beginning); applies to the first link only, not the queued ones
     * @param track        follow how far in the viewer is (movies and episodes), see {@link VlcPositions}
     */
    static boolean open(String url, String title, int cacheMs, String customPath, String options, List<String> more,
                        int startSeconds, boolean track) throws IOException {
        File vlc = findForPlayback(customPath);
        if (vlc == null || !isStreamUrl(url)) return false;
        int cache = Math.max(300, Math.min(30000, cacheMs));
        List<String> command = new ArrayList<String>();
        command.add(vlc.getAbsolutePath());
        command.add("--network-caching=" + cache);
        command.add("--live-caching=" + Math.min(cache, 3000));
        command.add("--no-qt-recentplay");
        // The bundled VLC should not ask about privacy on first start, check for updates, or look up
        // information about what is played on the internet.
        command.add("--no-qt-privacy-ask");
        command.add("--no-qt-updates-notif");
        command.add("--no-metadata-network-access");
        List<String> queued = new ArrayList<String>();
        if (more != null) {
            for (String next : more) {
                if (queued.size() >= MAX_QUEUED) break;
                if (isStreamUrl(next)) queued.add(next);
            }
        }
        // One title would be shown for every queued episode, so VLC names them itself then.
        if (queued.isEmpty() && title != null && !title.trim().isEmpty()) {
            command.add("--meta-title=" + title.replaceAll("[\\r\\n]", " ").trim());
        }
        int rcPort = track ? freePort() : 0;
        if (rcPort > 0) {
            command.add("--extraintf=rc");
            command.add("--rc-host=127.0.0.1:" + rcPort);
            if (System.getProperty("os.name", "").toLowerCase().contains("win")) command.add("--rc-quiet");
        }
        command.addAll(parseOptions(options, null));
        command.add("--");
        command.add(url);
        // An option after a link belongs to that link only: the queued episodes still start at their beginning.
        if (startSeconds > 5 && startSeconds < 86400) command.add(":start-time=" + startSeconds);
        command.addAll(queued);
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.to(new File(System.getProperty("os.name", "").toLowerCase().contains("win") ? "NUL" : "/dev/null")));
        Process started = builder.start();
        if (rcPort > 0) VlcPositions.track(started, rcPort, VlcPositions.tail(url));
        bringToFront(started);
        return true;
    }

    /** A free local port for VLC's remote-control interface; 0 when none could be found. */
    private static int freePort() {
        try {
            java.net.ServerSocket probe = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"));
            try {
                return probe.getLocalPort();
            } finally {
                probe.close();
            }
        } catch (IOException e) {
            return 0;
        }
    }

    /**
     * Windows keeps a program that was started in the background behind the window the viewer is using, so VLC
     * would open full screen behind StreamBros. Asking Windows to activate VLC's window (by its process id,
     * which is only a number) brings it forward and gives it the keyboard.
     */
    private static void bringToFront(final Process process) {
        if (!System.getProperty("os.name", "").toLowerCase().contains("win")) return;
        final long pid = process.pid();
        Thread thread = new Thread(new Runnable() {
            public void run() {
                try {
                    String script = "$s = New-Object -ComObject WScript.Shell; "
                        + "for ($i = 0; $i -lt 25; $i++) { if ($s.AppActivate(" + pid + ")) { break }; Start-Sleep -Milliseconds 300 }";
                    ProcessBuilder activate = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive",
                        "-WindowStyle", "Hidden", "-Command", script);
                    activate.redirectErrorStream(true);
                    activate.redirectOutput(ProcessBuilder.Redirect.to(new File("NUL")));
                    activate.start().waitFor();
                } catch (Exception ignored) {
                    // Only a nicety: VLC is already open.
                }
            }
        }, "vlc-to-front");
        thread.setDaemon(true);
        thread.start();
    }
}
