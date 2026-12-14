package org.tvshell.iptvnator.desktop;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Updating the Windows app from inside it. The build job publishes {@code latest-windows.json}
 * ({@code versionCode} = the commit time in minutes, {@code setupUrl}, {@code sha256}) next to the installer.
 * This looks at it, compares it with {@code version.txt} that the installer put beside the web files,
 * and, when the viewer says yes, downloads the installer (only from this project's releases, only over
 * https, only if its SHA-256 matches) and runs it. The installer closes this app, replaces it and starts it again.
 */
final class WindowsUpdate {
    static final String INFO_URL = "https://github.com/str3ambrothers-hub/iptvnator/releases/download/streambros-windows-latest/latest-windows.json";
    static final String TRUSTED_PREFIX = "https://github.com/str3ambrothers-hub/iptvnator/releases/download/";
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final long MIN_SETUP_BYTES = 10L * 1024 * 1024;

    /** What the published note says. */
    static final class Info {
        final long versionCode;
        final String versionName;
        final String setupUrl;
        final String sha256;

        Info(long versionCode, String versionName, String setupUrl, String sha256) {
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.setupUrl = setupUrl;
            this.sha256 = sha256;
        }
    }

    private final Path appDir;
    private volatile Info latest;
    private volatile String state = "idle"; // idle | downloading | starting | error
    private volatile int percent;
    private volatile String message = "";

    WindowsUpdate(Path appDir) {
        this.appDir = appDir;
    }

    /** The build this copy is (from version.txt), or 0 when unknown (a run from the source folder). */
    long installedCode() {
        try {
            File f = appDir.resolve("version.txt").toFile();
            if (!f.isFile()) return 0;
            return Long.parseLong(new String(Files.readAllBytes(f.toPath()), UTF8).trim());
        } catch (IOException | NumberFormatException e) {
            return 0;
        }
    }

    /** Reads the published note; null when it is not usable (wrong shape, setup not from this project). */
    static Info parse(String text) {
        if (text == null) return null;
        Long code = number(text, "versionCode");
        String url = string(text, "setupUrl");
        Matcher sha = Pattern.compile("\"sha256\"\\s*:\\s*\"([0-9a-fA-F]{64})\"").matcher(text);
        if (code == null || url == null || !sha.find()) return null;
        if (!url.startsWith(TRUSTED_PREFIX) || url.contains(" ")) return null;
        String name = string(text, "versionName");
        return new Info(code, name == null ? "" : name, url, sha.group(1).toLowerCase());
    }

    private static Long number(String text, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(\\d{1,15})").matcher(text);
        return m.find() ? Long.valueOf(m.group(1)) : null;
    }

    private static String string(String text, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"").matcher(text);
        return m.find() ? m.group(1) : null;
    }

    static boolean isNewer(long installed, long published) {
        return published > installed && installed > 0;
    }

    /** "2026-12-14 13:05 UTC" from a version code (minutes since 1970). */
    static String buildDate(long code) {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm 'UTC'", java.util.Locale.US);
        f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        return f.format(new java.util.Date(code * 60_000L));
    }

    /** Looks at the published note. Returns the status JSON for the page. */
    String check() {
        long installed = installedCode();
        try {
            HttpURLConnection c = open(INFO_URL, 8000);
            if (c.getResponseCode() != 200) return failure("The update information could not be read (" + c.getResponseCode() + ").");
            Info info = parse(new String(readAll(c.getInputStream(), 64 * 1024), UTF8));
            if (info == null) return failure("The update information is not in the expected form.");
            latest = info;
            boolean newer = isNewer(installed, info.versionCode);
            return "{\"ok\":true,\"current\":" + installed + ",\"latest\":" + info.versionCode + ",\"newer\":" + newer
                + ",\"known\":" + (installed > 0) + ",\"date\":\"" + buildDate(info.versionCode) + "\",\"currentDate\":\""
                + (installed > 0 ? buildDate(installed) : "") + "\"}";
        } catch (IOException e) {
            return failure("Could not reach the update server. Check the internet connection.");
        }
    }

    String status() {
        return "{\"current\":" + installedCode() + ",\"state\":\"" + state + "\",\"percent\":" + percent
            + ",\"message\":\"" + message.replace("\\", "").replace("\"", "'") + "\"}";
    }

    /** Starts downloading and running the installer for the build last looked at. */
    synchronized String install() {
        final Info info = latest;
        if (info == null || !isNewer(installedCode(), info.versionCode)) return "{\"ok\":false,\"message\":\"No newer build to install.\"}";
        if ("downloading".equals(state) || "starting".equals(state)) return "{\"ok\":true}";
        state = "downloading";
        percent = 0;
        message = "";
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    File exe = download(info);
                    state = "starting";
                    DesktopMain.log("update: starting the installer " + exe);
                    // /update=1 makes the installer open the app again when it is done.
                    new ProcessBuilder(exe.getAbsolutePath(), "/SILENT", "/SUPPRESSMSGBOXES", "/NORESTART", "/update=1")
                        .redirectErrorStream(true).start();
                } catch (IOException | RuntimeException e) {
                    DesktopMain.log("update failed: " + e);
                    message = e.getMessage() == null ? "The update could not be installed." : e.getMessage();
                    state = "error";
                }
            }
        }, "streambros-update");
        t.setDaemon(true);
        t.start();
        return "{\"ok\":true}";
    }

    private File download(Info info) throws IOException {
        File dir = new File(System.getProperty("java.io.tmpdir"), "streambros-update");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Could not make a folder for the update.");
        File exe = new File(dir, "streambros-windows-setup.exe");
        HttpURLConnection c = open(info.setupUrl, 20_000);
        if (c.getResponseCode() != 200) throw new IOException("The download failed (" + c.getResponseCode() + ").");
        if (!c.getURL().getProtocol().equals("https")) throw new IOException("The download did not stay on https.");
        long total = c.getContentLengthLong();
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("This computer cannot check the download.");
        }
        long done = 0;
        try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(exe)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                digest.update(buf, 0, n);
                done += n;
                if (total > 0) percent = (int) Math.min(99, done * 100 / total);
            }
        }
        if (done < MIN_SETUP_BYTES) {
            exe.delete();
            throw new IOException("The download is too small to be the installer.");
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) hex.append(String.format("%02x", b));
        if (!hex.toString().equals(info.sha256)) {
            exe.delete();
            throw new IOException("The download does not match its checksum, so it was not installed.");
        }
        percent = 100;
        return exe;
    }

    private static HttpURLConnection open(String url, int readTimeoutMs) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(readTimeoutMs);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "StreamBros-Windows-update");
        return c;
    }

    private static byte[] readAll(InputStream in, int max) throws IOException {
        try (InputStream s = in) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = s.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > max) throw new IOException("too large");
            }
            return out.toByteArray();
        }
    }

    private static String failure(String text) {
        return "{\"ok\":false,\"message\":\"" + text.replace("\"", "'") + "\"}";
    }
}
