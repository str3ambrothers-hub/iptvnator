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
        File vlc = findForPlayback(customPath);
        if (vlc == null || !isStreamUrl(url)) return false;
        int cache = Math.max(300, Math.min(30000, cacheMs));
        List<String> command = new ArrayList<String>();
        command.add(vlc.getAbsolutePath());
        command.add("--network-caching=" + cache);
        command.add("--live-caching=" + Math.min(cache, 3000));
        command.add("--no-qt-recentplay");
        if (title != null && !title.trim().isEmpty()) {
            command.add("--meta-title=" + title.replaceAll("[\\r\\n]", " ").trim());
        }
        command.add("--");
        command.add(url);
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.to(new File(System.getProperty("os.name", "").toLowerCase().contains("win") ? "NUL" : "/dev/null")));
        builder.start();
        return true;
    }
}
