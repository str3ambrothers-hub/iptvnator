package org.tvshell.iptvnator.server;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

/**
 * Phone build only: finds out whether a stream's first sound track is one TVs cannot play (DTS, TrueHD) and starts the
 * conversion to Dolby Digital, with FFmpeg's LGPL libraries loaded into the app as a JNI library
 * (tv-shell/android/ffmpeg-cli/native). Video is copied untouched. Without the library (for example a 32-bit phone)
 * {@link #available()} is false and the cast behaves as before.
 */
final class DtsConverter {
    static final String AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36";
    private static final int PROBE_BYTES = 3 * 1024 * 1024;

    private DtsConverter() {}

    /** @return true when the converter library is part of this build and loads on this phone. */
    static boolean available() {
        return DtsNative.available();
    }

    /** What the last check found, for the notification (no web addresses). */
    static volatile String lastCheck = "";

    /** True for the sound formats the phone converts. */
    static boolean needsConverting(String audioCodec) {
        String c = audioCodec == null ? "" : audioCodec.toLowerCase(Locale.ROOT);
        return c.startsWith("dts") || c.startsWith("dca") || c.startsWith("truehd") || c.startsWith("mlp");
    }

    /**
     * Asks FFmpeg what the first sound track of the stream is. Two ways, the second only when the first could not
     * read the film's track list at all: a plain http:// address is opened by FFmpeg itself (it can jump to the end
     * of an MP4 for its track list), then the first few MB are read by the phone (an MKV keeps its track list at the
     * start). Blocks up to ~50 s.
     */
    static boolean needsConverting(String url, boolean unused) {
        if (!available()) {
            lastCheck = "converter library not loaded (" + DtsNative.loadError() + ")";
            return false;
        }
        StringBuilder shown = new StringBuilder();
        boolean[] ways = url.startsWith("http://") ? new boolean[] {true, false} : new boolean[] {false};
        for (boolean direct : ways) {
            long t0 = System.currentTimeMillis();
            String[] r = probe(url, direct); // {ok "1"/"0", audio codec, text}
            long secs = (System.currentTimeMillis() - t0) / 1000;
            if (shown.length() > 0) shown.append(" | ");
            shown.append(direct ? "[direct " : "[piped ").append(secs).append("s] ").append(r[2]);
            lastCheck = shown.toString();
            if (r[0].equals("1")) return needsConverting(r[1]); // the track list was read: this answer is final
        }
        return false;
    }

    private static String[] probe(final String url, boolean direct) {
        final long job = DtsNative.create();
        if (job == 0) return new String[] {"0", "", "out of memory"};
        final boolean[] done = {false};
        final long limitMs = direct ? 30000 : 20000;
        Thread watchdog = new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(limitMs); } catch (InterruptedException e) { return; }
                synchronized (done) { if (!done[0]) DtsNative.cancel(job); }
            }
        }, "dts-probe-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
        HttpURLConnection c = null;
        try {
            int r;
            if (direct) {
                r = DtsNative.probe(job, url, AGENT, null);
            } else {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent", AGENT);
                if (c.getResponseCode() >= 400) return new String[] {"0", "", "the provider answered " + c.getResponseCode()};
                r = DtsNative.probe(job, null, AGENT, new LimitedStream(c.getInputStream(), PROBE_BYTES));
            }
            String text = r == 0
                    ? (DtsNative.summary(job).isEmpty() ? "no sound track" : DtsNative.summary(job))
                    : "no track list (" + DtsNative.message(job) + ")";
            return new String[] {r == 0 ? "1" : "0", DtsNative.audio(job), text.length() > 160 ? text.substring(0, 160) : text};
        } catch (IOException e) {
            return new String[] {"0", "", "check failed: " + e.getClass().getSimpleName()};
        } finally {
            synchronized (done) { done[0] = true; }
            watchdog.interrupt();
            DtsNative.destroy(job);
            if (c != null) c.disconnect();
        }
    }

    /** Starts converting; {@code directUrl} (plain http://) is opened by FFmpeg itself, otherwise {@code source} is read. */
    static DtsConversion start(String directUrl, InputStream source, DtsVariant variant, long startMs) throws IOException {
        if (!available()) throw new IOException("converter library not loaded (" + DtsNative.loadError() + ")");
        return new DtsConversion(directUrl, source, variant.surround ? 6 : 2, directUrl == null ? 0 : startMs);
    }

    /** The first {@code limit} bytes of a stream, then "end". */
    private static final class LimitedStream extends InputStream {
        private final InputStream in;
        private long left;

        LimitedStream(InputStream in, long limit) {
            this.in = in;
            this.left = limit;
        }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (left <= 0) return -1;
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n > 0) left -= n;
            return n;
        }

        @Override public void close() throws IOException { in.close(); }
    }
}
