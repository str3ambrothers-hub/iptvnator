package org.tvshell.iptvnator.desktop;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Where the viewer is in the movie or episode VLC is playing, so the app can offer "Continue" next time.
 * VLC is started with its text remote-control port (127.0.0.1, this PC only); every couple of seconds
 * it is asked what it is playing and how far in. The page reads the answers from /api/desktop-vlc-position.
 * Only the last part of the stream's address (the file name) is kept: the page matches on that.
 */
final class VlcPositions {

    private VlcPositions() {
    }

    private static final class Entry {
        double position;
        double length;
        boolean closed;
        long seq;
    }

    private static final Map<String, Entry> ENTRIES = new ConcurrentHashMap<String, Entry>();
    private static long counter;
    private static final Pattern NEW_INPUT = Pattern.compile("new input:\\s*(.*?)\\s*\\)");

    /** The file-name part of a stream address or MRL ("http://h/series/u/p/123.mkv?x=1" gives "123.mkv"). */
    static String tail(String address) {
        if (address == null) return "";
        String s = address;
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        int slash = s.lastIndexOf('/');
        if (slash >= 0) s = s.substring(slash + 1);
        try {
            return URLDecoder.decode(s.replace("+", "%2B"), "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    /** The stream VLC says it is playing in a "status" answer, as its file name; null when it does not say. */
    static String playingTail(String answer) {
        if (answer == null) return null;
        Matcher m = NEW_INPUT.matcher(answer);
        String last = null;
        while (m.find()) last = m.group(1);
        return last == null || last.isEmpty() ? null : tail(last);
    }

    /** The whole-number lines of an answer, in order (VLC's prompts "> " are dropped from the front of a line). */
    static List<Long> numbers(String answer) {
        List<Long> out = new ArrayList<Long>();
        if (answer == null) return out;
        for (String line : answer.split("[\\r\\n]+")) {
            String t = line.trim();
            while (t.startsWith(">")) t = t.substring(1).trim();
            if (t.matches("\\d{1,9}")) out.add(Long.parseLong(t));
        }
        return out;
    }

    static synchronized void update(String tail, double position, double length, boolean closed) {
        if (tail == null || tail.isEmpty()) return;
        if (ENTRIES.size() > 50 && !ENTRIES.containsKey(tail)) ENTRIES.clear();
        Entry e = ENTRIES.get(tail);
        if (e == null) {
            e = new Entry();
            ENTRIES.put(tail, e);
        }
        if (!closed) {
            e.position = position;
            e.length = length;
        }
        e.closed = closed;
        e.seq = ++counter;
    }

    /** JSON for the page: [{"tail":"123.mkv","position":754,"length":6000,"closed":false,"seq":7}]. */
    static String json() {
        List<String> keys = new ArrayList<String>(ENTRIES.keySet());
        Collections.sort(keys);
        StringBuilder b = new StringBuilder("[");
        boolean first = true;
        for (String k : keys) {
            Entry e = ENTRIES.get(k);
            if (e == null) continue;
            if (!first) b.append(',');
            first = false;
            b.append("{\"tail\":\"").append(k.replace("\\", "\\\\").replace("\"", "\\\"").replaceAll("[\\p{Cntrl}]", " "))
                .append("\",\"position\":").append((long) e.position)
                .append(",\"length\":").append((long) e.length)
                .append(",\"closed\":").append(e.closed)
                .append(",\"seq\":").append(e.seq).append('}');
        }
        return b.append(']').toString();
    }

    /** Ask VLC (listening on this PC's {@code port}) every 2 s until the process ends. */
    static void track(final Process process, final int port, final String firstTail) {
        Thread thread = new Thread(new Runnable() {
            public void run() {
                String current = firstTail;
                java.util.Set<String> seen = new java.util.HashSet<String>();
                int logged = 0;
                try {
                    Thread.sleep(2500);
                    while (process.isAlive()) {
                        try {
                            String answer = ask(port, "status\nget_time\nget_length\n");
                            // The first few answers go to the app's log, so a resume that does not work can be diagnosed
                            // from what a real VLC said (stream addresses are replaced, they hold the account's login).
                            if (logged < 4) {
                                logged++;
                                DesktopMain.log("vlc position answer " + logged + ": "
                                    + (answer == null ? "" : answer.replaceAll("[a-zA-Z]+://\\S+", "<address>").replaceAll("[\\r\\n]+", " | ")));
                            }
                            String playing = playingTail(answer);
                            if (playing != null) current = playing;
                            List<Long> n = numbers(answer);
                            if (n.size() >= 2 && n.get(0) > 0) {
                                update(current, n.get(0), n.get(1), false);
                                seen.add(current);
                            }
                        } catch (Exception ignored) {
                            // VLC is still starting, or just closing: try again
                        }
                        Thread.sleep(2000);
                    }
                } catch (InterruptedException ignored) {
                    // app is closing
                }
                for (String t : seen) update(t, 0, 0, true);
            }
        }, "vlc-position");
        thread.setDaemon(true);
        thread.start();
    }

    private static String ask(int port, String commands) throws Exception {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 500);
            socket.setSoTimeout(500);
            OutputStream out = socket.getOutputStream();
            out.write(commands.getBytes("UTF-8"));
            out.flush();
            InputStream in = socket.getInputStream();
            StringBuilder text = new StringBuilder();
            byte[] buf = new byte[1024];
            long until = System.currentTimeMillis() + 1200;
            try {
                while (System.currentTimeMillis() < until) {
                    int read = in.read(buf);
                    if (read < 0) break;
                    text.append(new String(buf, 0, read, "UTF-8"));
                }
            } catch (SocketTimeoutException done) {
                // nothing more to read
            }
            return text.toString();
        } finally {
            try {
                socket.close();
            } catch (Exception ignored) {
                // closing
            }
        }
    }
}
