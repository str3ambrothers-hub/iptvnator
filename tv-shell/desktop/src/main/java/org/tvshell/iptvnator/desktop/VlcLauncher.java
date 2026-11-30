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

    static File find() {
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
    static boolean open(String url, String title, int cacheMs) throws IOException {
        File vlc = find();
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
