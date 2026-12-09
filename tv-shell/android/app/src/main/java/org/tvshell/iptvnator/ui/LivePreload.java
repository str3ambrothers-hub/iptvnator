package org.tvshell.iptvnator.ui;

import java.util.ArrayList;
import java.util.List;
import org.tvshell.iptvnator.backend.HttpFetcher;
import org.tvshell.iptvnator.backend.LiveClient;
import org.tvshell.iptvnator.backend.LiveTv;

/**
 * Reads the live categories and channels in the background as soon as the page has a login, so the native
 * Live TV screen opens with them already in hand (it used to show "Loading channels..." for the seconds a big
 * list takes). While it reads, the app's loading screen keeps waiting ({@link LiveTv#listState}).
 */
public final class LivePreload {
    static final class Data {
        final String key;
        final List<LiveTv.Category> categories;
        final List<LiveTv.Channel> channels;
        final long at;

        Data(String key, List<LiveTv.Category> categories, List<LiveTv.Channel> channels) {
            this.key = key;
            this.categories = categories;
            this.channels = channels;
            this.at = System.currentTimeMillis();
        }
    }

    private static final Object LOCK = new Object();
    private static final long KEEP_MS = 30L * 60_000L;
    private static Data data;
    private static String loadingKey = "";
    private static long failedAt;

    private LivePreload() {}

    private static String keyOf(LiveTv.Account a) {
        return a.server + "|" + a.username;
    }

    /** Starts reading for this login unless it is read (or being read) already. Returns at once. */
    public static void start(final LiveTv.Account account) {
        if (account == null) return;
        final String key = keyOf(account);
        synchronized (LOCK) {
            if (key.equals(loadingKey)) return;
            if (data != null && data.key.equals(key) && System.currentTimeMillis() - data.at < KEEP_MS) return;
            if (System.currentTimeMillis() - failedAt < 60_000L) return;
            loadingKey = key;
            LiveTv.listState = "loading";
        }
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                Data loaded = null;
                try {
                    List<String> servers = new ArrayList<String>();
                    servers.add(account.server);
                    for (String s : ServerPair.servers()) if (!servers.contains(s)) servers.add(s);
                    LiveClient client = new LiveClient(new HttpFetcher());
                    List<LiveTv.Category> cats = client.categories(account, servers);
                    List<LiveTv.Channel> chans = client.channels(account, servers);
                    // An empty answer (a busy or throttled server) is not kept: the screen asks again itself.
                    loaded = chans.isEmpty() || cats.isEmpty() ? null : new Data(key, cats, chans);
                } catch (Exception ignored) {
                    loaded = null; // the screen reads them itself, as before
                } catch (OutOfMemoryError ignored) {
                    loaded = null;
                }
                synchronized (LOCK) {
                    loadingKey = "";
                    if (loaded != null) {
                        data = loaded;
                        LiveTv.listState = "ready";
                    } else {
                        failedAt = System.currentTimeMillis();
                        LiveTv.listState = "error";
                    }
                    LOCK.notifyAll();
                }
            }
        }, "live-preload");
        t.setDaemon(true);
        t.start();
    }

    /** The lists for this login: at once when they are in, after waiting up to {@code waitMs} while they are being read, else null. */
    static Data await(LiveTv.Account account, long waitMs) {
        if (account == null) return null;
        String key = keyOf(account);
        long until = System.currentTimeMillis() + waitMs;
        synchronized (LOCK) {
            while (true) {
                if (data != null && data.key.equals(key) && System.currentTimeMillis() - data.at < KEEP_MS) return data;
                long left = until - System.currentTimeMillis();
                if (!key.equals(loadingKey) || left <= 0) return null;
                try {
                    LOCK.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
    }
}
