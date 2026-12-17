package org.tvshell.iptvnator.server;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Phone build only: turns a stream's DTS (or TrueHD) sound into Dolby Digital (AC3) for TVs that cannot play it, using a small
 * FFmpeg program (LGPL build, tv-shell/android/ffmpeg-cli) shipped as libffmpeg.so in the app's native-library
 * folder, the only place Android lets an app run a program from. Video is copied untouched. Without the
 * program (for example a 32-bit phone) every method says "not available" and the cast behaves as before.
 */
final class DtsConverter {
    private static final String AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36";
    private static final int PROBE_BYTES = 3 * 1024 * 1024;

    private DtsConverter() {}

    /** @return the FFmpeg program, or null when this build has none for this phone. */
    static File program(Context context) {
        File f = new File(context.getApplicationInfo().nativeLibraryDir, "libffmpeg.so");
        return f.isFile() && f.canExecute() ? f : null;
    }

    /** What the last check found, for the notification (no web addresses). */
    static volatile String lastCheck = "";

    /**
     * Asks FFmpeg what the first sound track of the stream is. Two ways, the second only when the first could not
     * read the film's track list at all: a plain http:// address is opened by FFmpeg itself (it can jump to the end
     * of an MP4 for its track list), then the first few MB are piped in (an MKV keeps its track list at the start).
     * Blocks up to ~45 s.
     */
    static boolean needsConverting(File program, String url) {
        StringBuilder shown = new StringBuilder();
        boolean[] ways = url.startsWith("http://") ? new boolean[] {true, false} : new boolean[] {false};
        for (boolean direct : ways) {
            long t0 = System.currentTimeMillis();
            String log = probe(program, url, direct);
            long secs = (System.currentTimeMillis() - t0) / 1000;
            if (shown.length() > 0) shown.append(" | ");
            shown.append(direct ? "[direct " : "[piped ").append(secs).append("s] ").append(DtsLog.describe(log));
            lastCheck = shown.toString();
            if (log != null && log.contains("Input #0")) {
                return DtsLog.firstAudioNeedsConverting(log); // FFmpeg read the track list: this answer is final
            }
        }
        return false;
    }

    /** Runs the program on the stream until it prints the track list (or gives up); returns what it printed. */
    private static String probe(File program, String url, boolean direct) {
        HttpURLConnection c = null;
        Process p = null;
        try {
            java.util.List<String> cmd = new java.util.ArrayList<String>();
            cmd.add(program.getPath());
            cmd.add("-hide_banner");
            if (direct) {
                cmd.add("-user_agent"); cmd.add(AGENT);
                cmd.add("-rw_timeout"); cmd.add("10000000");
            }
            cmd.add("-probesize"); cmd.add("5000000");
            cmd.add("-analyzeduration"); cmd.add("5000000");
            cmd.add("-i");
            cmd.add(direct ? url : "pipe:0");
            if (!direct) {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent", AGENT);
                if (c.getResponseCode() >= 400) return "the provider answered " + c.getResponseCode();
            }
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            final Process proc = p;
            final StringBuilder log = new StringBuilder();
            Thread reader = new Thread(new Runnable() {
                @Override public void run() {
                    byte[] buf = new byte[4096];
                    try {
                        InputStream in = proc.getInputStream();
                        int n;
                        while ((n = in.read(buf)) > 0 && log.length() < 64 * 1024) {
                            synchronized (log) { log.append(new String(buf, 0, n, "UTF-8")); }
                        }
                    } catch (IOException ignored) { }
                }
            }, "dts-probe-log");
            reader.start();
            if (!direct) {
                OutputStream out = p.getOutputStream();
                InputStream in = c.getInputStream();
                byte[] buf = new byte[16 * 1024];
                int total = 0;
                try {
                    int n;
                    while (total < PROBE_BYTES && (n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        total += n;
                    }
                    out.close();
                } catch (IOException ignored) {
                    // FFmpeg may have found what it needs and stopped listening: fine.
                }
            }
            // FFmpeg prints the track list and then stops ("no output file"), so it normally ends within seconds.
            reader.join(direct ? 22000 : 12000);
            synchronized (log) { return log.toString(); }
        } catch (IOException e) {
            return "check failed: " + e.getClass().getSimpleName();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        } finally {
            if (p != null) p.destroy();
            if (c != null) c.disconnect();
        }
    }

    /**
     * Starts the converter: the original stream goes in on stdin, MPEG-TS with AC3 sound comes out on stdout.
     * Sound with more than 5.1 channels is reduced to the closest layout AC3 can carry. Subtitles are dropped.
     */
    /** With {@code directUrl} (plain http://) FFmpeg opens the film itself, can seek in it and reconnects. */
    static Process start(File program, String directUrl, DtsVariant variant) throws IOException {
        java.util.List<String> cmd = new java.util.ArrayList<String>(java.util.Arrays.asList(program.getPath(),
                "-hide_banner", "-loglevel", "info", "-nostats", "-progress", "pipe:2", "-stats_period", "5",
                "-fflags", "+genpts+discardcorrupt",
                "-probesize", "2000000", "-analyzeduration", "1500000"));
        if (directUrl != null) {
            cmd.addAll(java.util.Arrays.asList("-user_agent", AGENT, "-reconnect", "1", "-reconnect_streamed", "1",
                    "-reconnect_delay_max", "5", "-rw_timeout", "15000000", "-i", directUrl));
        } else {
            cmd.addAll(java.util.Arrays.asList("-i", "pipe:0"));
        }
        cmd.addAll(java.util.Arrays.asList(
                "-map", "0:v:0?", "-map", "0:a:0?",
                "-c:v", "copy"));
        if (variant.aac) {
            cmd.addAll(java.util.Arrays.asList("-c:a", "aac", "-b:a", "192k", "-ar", "48000", "-ac", "2"));
        } else if (variant.surround) {
            // Dolby Digital up to 5.1; anything bigger is reduced to the closest layout.
            cmd.addAll(java.util.Arrays.asList("-c:a", "ac3", "-b:a", "448k", "-ar", "48000",
                    "-af", "aformat=channel_layouts=mono|stereo|5.1"));
        } else {
            cmd.addAll(java.util.Arrays.asList("-c:a", "ac3", "-b:a", "256k", "-ar", "48000", "-ac", "2"));
        }
        if (variant.mkv) {
            cmd.addAll(java.util.Arrays.asList("-f", "matroska", "-live", "1", "-flush_packets", "1"));
        } else {
            cmd.addAll(java.util.Arrays.asList("-f", "mpegts", "-mpegts_flags", "+resend_headers", "-flush_packets", "1"));
        }
        cmd.add("pipe:1");
        return new ProcessBuilder(cmd).redirectErrorStream(false).start();
    }

    /** Told the converter's speed (for example "1.8x": above 1 keeps up with the TV, below 1 cannot). */
    interface Speed {
        void onSpeed(String x);
        /** What is being sent to the TV, once known, for example "video hevc 3840x2160 yuv420p10le, audio ac3 48000 Hz 5.1". */
        void onOutput(String summary);
    }

    private static final java.util.regex.Pattern VIDEO = java.util.regex.Pattern.compile("Video: (\\w+).*?, (\\d{2,5}x\\d{2,5})");
    private static final java.util.regex.Pattern PIXFMT = java.util.regex.Pattern.compile("Video: [^,]*(?:\\([^)]*\\))?[^,]*, ([a-z0-9]+)");
    private static final java.util.regex.Pattern AUDIO = java.util.regex.Pattern.compile("Audio: (\\w+), (\\d+) Hz, ([^,]+)");

    static AtomicReference<String> drainErrors(final Process p) {
        return drainErrors(p, null);
    }

    /** Drains the program's error output so it never blocks; the last warning is kept, "speed=" progress lines go to {@code speed}. */
    static AtomicReference<String> drainErrors(final Process p, final Speed speed) {
        final AtomicReference<String> last = new AtomicReference<String>("");
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(p.getErrorStream(), "UTF-8"));
                    String line;
                    boolean inOutput = false;
                    String video = "", audio = "";
                    while ((line = r.readLine()) != null) {
                        String t = line.trim();
                        if (t.isEmpty()) continue;
                        if (t.startsWith("speed=")) {
                            if (speed != null) speed.onSpeed(t.substring(6).trim());
                        } else if (t.startsWith("Output #0")) {
                            inOutput = true;
                        } else if (inOutput && t.startsWith("Stream #")) {
                            java.util.regex.Matcher v = VIDEO.matcher(t);
                            java.util.regex.Matcher a = AUDIO.matcher(t);
                            if (v.find()) {
                                java.util.regex.Matcher px = PIXFMT.matcher(t);
                                video = "video " + v.group(1) + " " + v.group(2) + (px.find() ? " " + px.group(1) : "");
                            } else if (a.find()) {
                                audio = (audio.isEmpty() ? "" : audio + " + ") + "audio " + a.group(1) + " " + a.group(2) + " Hz " + a.group(3);
                            }
                            if (speed != null && !video.isEmpty() && !audio.isEmpty()) speed.onOutput(video + ", " + audio);
                        } else if (!t.contains("=") && t.matches("(?i).*(error|warning|fail|invalid|cannot|could not|not found|unsupported|refused).*")) {
                            last.set(t); // progress lines look like key=value; the rest of the info lines are ignored
                        }
                    }
                } catch (IOException ignored) { }
            }
        }, "dts-convert-errors");
        t.setDaemon(true);
        t.start();
        return last;
    }
}
