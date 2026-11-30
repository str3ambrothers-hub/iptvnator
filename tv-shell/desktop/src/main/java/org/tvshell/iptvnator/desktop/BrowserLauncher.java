package org.tvshell.iptvnator.desktop;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Opens the app in its own window using the browser engine Windows already has: Microsoft Edge
 * (always there on Windows 10 and 11) or, failing that, Google Chrome, in "app" mode (no tabs, no
 * address bar). It gets its own profile folder, so the user's own browsing is not touched.
 */
final class BrowserLauncher {

    private BrowserLauncher() {
    }

    static File find() {
        List<String> paths = new ArrayList<String>();
        String[] roots = {System.getenv("ProgramFiles(x86)"), System.getenv("ProgramFiles"), System.getenv("LOCALAPPDATA")};
        for (String root : roots) {
            if (root == null || root.isEmpty()) continue;
            paths.add(root + "\\Microsoft\\Edge\\Application\\msedge.exe");
        }
        for (String root : roots) {
            if (root == null || root.isEmpty()) continue;
            paths.add(root + "\\Google\\Chrome\\Application\\chrome.exe");
        }
        // Not Windows (testing on another system): the usual command names.
        paths.add("/usr/bin/microsoft-edge");
        paths.add("/usr/bin/google-chrome");
        paths.add("/usr/bin/chromium");
        for (String path : paths) {
            File file = new File(path);
            if (file.isFile()) return file;
        }
        return null;
    }

    /** @return the running browser process, or null when no suitable browser was found. */
    static Process open(String url, File profileDir) throws IOException {
        File browser = find();
        if (browser == null) return null;
        profileDir.mkdirs();
        List<String> command = new ArrayList<String>();
        command.add(browser.getAbsolutePath());
        command.add("--app=" + url);
        command.add("--user-data-dir=" + profileDir.getAbsolutePath());
        command.add("--no-first-run");
        command.add("--no-default-browser-check");
        command.add("--window-size=1366,820");
        // Video starts without the extra click the browser would otherwise ask for.
        command.add("--autoplay-policy=no-user-gesture-required");
        // Providers rarely send CORS headers; the player needs to read their streams. This only applies
        // to this dedicated profile, never to the person's normal browsing.
        command.add("--disable-web-security");
        command.add("--test-type");
        command.add("--disable-features=Translate,msEdgeSyncConsent");
        return new ProcessBuilder(command).redirectErrorStream(true).start();
    }
}
