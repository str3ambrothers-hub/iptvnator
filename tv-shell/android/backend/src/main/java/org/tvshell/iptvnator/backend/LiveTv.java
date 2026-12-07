package org.tvshell.iptvnator.backend;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Data for the native Live TV screen (Fire TV app): the provider's live categories and channels, the
 * stream address of a channel, and what is on now and next from the guide file the app already reads.
 * Plain Java with no Android classes, so it is unit-tested here (see LiveTvTest).
 */
public final class LiveTv {

    private LiveTv() {
    }

    /** The Xtream login the page used last: the native screen reuses it, so there is nothing to sign into twice. */
    public static final class Account {
        public final String server;
        public final String username;
        public final String password;
        public final String userAgent;

        public Account(String server, String username, String password, String userAgent) {
            this.server = server == null ? "" : server.replaceAll("/+$", "");
            this.username = username == null ? "" : username;
            this.password = password == null ? "" : password;
            this.userAgent = userAgent;
        }

        /** Never prints the password. */
        @Override
        public String toString() {
            return "Account(" + username + ")";
        }
    }

    private static volatile Account lastAccount;

    /** Called by the web backend on every Xtream request that carries a login. */
    public static void remember(Account account) {
        if (account != null && !account.server.isEmpty() && !account.username.isEmpty()) lastAccount = account;
    }

    /** The login the page used last, or null before the page has asked the provider for anything. */
    public static Account lastAccount() {
        return lastAccount;
    }

    public static final class Category {
        public final String id;
        public final String name;

        Category(String id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    public static final class Channel {
        public final String id;
        public final int number;
        public final String name;
        public final String icon;
        public final String categoryId;
        public final String epgId;

        Channel(String id, int number, String name, String icon, String categoryId, String epgId) {
            this.id = id;
            this.number = number;
            this.name = name;
            this.icon = icon;
            this.categoryId = categoryId;
            this.epgId = epgId;
        }
    }

    public static final class Programme {
        public final long startSec;
        public final long stopSec;
        public final String title;
        public final String description;

        Programme(long startSec, long stopSec, String title, String description) {
            this.startSec = startSec;
            this.stopSec = stopSec;
            this.title = title;
            this.description = description;
        }

        /** 0..1 of the programme that has gone by at {@code nowSec}. */
        public float progress(long nowSec) {
            if (stopSec <= startSec) return 0f;
            float p = (nowSec - startSec) / (float) (stopSec - startSec);
            return p < 0f ? 0f : p > 1f ? 1f : p;
        }
    }

    /** What is on now and what follows, either may be null. */
    public static final class NowNext {
        public final Programme now;
        public final Programme next;

        NowNext(Programme now, Programme next) {
            this.now = now;
            this.next = next;
        }
    }

    // ------------------------------------------------------------------ parsing

    /** The provider's {@code get_live_categories} answer; anything that is not a list gives an empty list. */
    @SuppressWarnings("unchecked")
    public static List<Category> parseCategories(String json) {
        List<Category> out = new ArrayList<Category>();
        Object parsed = parseOrNull(json);
        if (!(parsed instanceof List)) return out;
        for (Object item : (List<Object>) parsed) {
            if (!(item instanceof Map)) continue;
            Map<String, Object> m = (Map<String, Object>) item;
            String id = text(m.get("category_id"));
            String name = text(m.get("category_name"));
            if (id.isEmpty() || name.isEmpty()) continue;
            out.add(new Category(id, name));
        }
        return out;
    }

    /** The provider's {@code get_live_streams} answer, in the provider's order. */
    @SuppressWarnings("unchecked")
    public static List<Channel> parseChannels(String json) {
        List<Channel> out = new ArrayList<Channel>();
        Object parsed = parseOrNull(json);
        if (!(parsed instanceof List)) return out;
        int position = 0;
        for (Object item : (List<Object>) parsed) {
            if (!(item instanceof Map)) continue;
            Map<String, Object> m = (Map<String, Object>) item;
            String id = text(m.get("stream_id"));
            String name = text(m.get("name"));
            if (id.isEmpty() || name.isEmpty()) continue;
            position++;
            int number = position;
            String num = text(m.get("num"));
            if (!num.isEmpty()) {
                try {
                    number = (int) Double.parseDouble(num);
                } catch (NumberFormatException ignored) {
                    number = position;
                }
            }
            out.add(new Channel(id, number, name, text(m.get("stream_icon")), text(m.get("category_id")), text(m.get("epg_channel_id"))));
        }
        return out;
    }

    /** {@code server/live/user/pass/id.m3u8}, the same shape the web app builds. */
    public static String streamUrl(String server, String username, String password, String streamId) {
        return server.replaceAll("/+$", "") + "/live/" + username + "/" + password + "/" + streamId + ".m3u8";
    }

    /** The channels of one category ({@code null} category id = all of them), in order. */
    public static List<Channel> inCategory(List<Channel> all, String categoryId) {
        if (categoryId == null) return all;
        List<Channel> out = new ArrayList<Channel>();
        for (Channel c : all) if (categoryId.equals(c.categoryId)) out.add(c);
        return out;
    }

    /** Channels whose name contains every word of {@code query}, ignoring case. */
    public static List<Channel> search(List<Channel> all, String query) {
        String[] words = query == null ? new String[0] : query.toLowerCase(Locale.ROOT).trim().split("\\s+");
        List<Channel> out = new ArrayList<Channel>();
        for (Channel c : all) {
            String name = c.name.toLowerCase(Locale.ROOT);
            boolean ok = true;
            for (String w : words) {
                if (!w.isEmpty() && !name.contains(w)) {
                    ok = false;
                    break;
                }
            }
            if (ok) out.add(c);
        }
        return out;
    }

    // ---------------------------------------------------------------- guide data

    /**
     * What is on now and next for each channel in the guide file's answer ({@code channels} by the
     * channel's guide id, {@code byName} by the channel's name, as XmltvGuideStore.read answers).
     * Keys of the result are the channel's stream id.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, NowNext> nowNext(List<Channel> channels, Map<String, Object> guideAnswer, long nowSec) {
        Map<String, NowNext> out = new HashMap<String, NowNext>();
        if (guideAnswer == null) return out;
        Object byId = unwrap(guideAnswer.get("channels"));
        Object byName = unwrap(guideAnswer.get("byName"));
        for (Channel c : channels) {
            Object list = null;
            if (byId instanceof Map && !c.epgId.isEmpty()) list = ((Map<String, Object>) byId).get(c.epgId);
            if (list == null && byName instanceof Map) list = ((Map<String, Object>) byName).get(c.name);
            if (!(list instanceof List)) continue;
            NowNext nn = pick(programmes((List<Object>) list), nowSec);
            if (nn != null) out.put(c.id, nn);
        }
        return out;
    }

    private static Object unwrap(Object value) {
        if (value instanceof Json.Raw) return parseOrNull(value.toString());
        return value;
    }

    @SuppressWarnings("unchecked")
    static List<Programme> programmes(List<Object> raw) {
        List<Programme> out = new ArrayList<Programme>();
        for (Object o : raw) {
            if (!(o instanceof List)) continue;
            List<Object> row = (List<Object>) o;
            if (row.size() < 3 || !(row.get(0) instanceof Number) || !(row.get(1) instanceof Number)) continue;
            out.add(new Programme(((Number) row.get(0)).longValue(), ((Number) row.get(1)).longValue(), text(row.get(2)), row.size() > 3 ? text(row.get(3)) : ""));
        }
        Collections.sort(out, new java.util.Comparator<Programme>() {
            @Override
            public int compare(Programme a, Programme b) {
                return a.startSec < b.startSec ? -1 : a.startSec > b.startSec ? 1 : 0;
            }
        });
        return out;
    }

    /** The programme on at {@code nowSec} and the one after it; null when the list says nothing about now or later. */
    static NowNext pick(List<Programme> list, long nowSec) {
        Programme now = null;
        Programme next = null;
        for (Programme p : list) {
            if (p.startSec <= nowSec && nowSec < p.stopSec) now = p;
            else if (p.startSec > nowSec && (next == null || p.startSec < next.startSec)) next = p;
        }
        if (now == null && next == null) return null;
        return new NowNext(now, next);
    }

    // ------------------------------------------------------------------- helpers

    private static Object parseOrNull(String json) {
        if (json == null) return null;
        try {
            return Json.parse(json);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String text(Object value) {
        if (value == null) return "";
        String s = String.valueOf(value);
        return "null".equals(s) ? "" : s.trim();
    }

    /** A map keeping the provider's order, for callers that group channels. */
    public static Map<String, List<Channel>> groupByCategory(List<Channel> all) {
        Map<String, List<Channel>> out = new LinkedHashMap<String, List<Channel>>();
        for (Channel c : all) {
            List<Channel> bucket = out.get(c.categoryId);
            if (bucket == null) {
                bucket = new ArrayList<Channel>();
                out.put(c.categoryId, bucket);
            }
            bucket.add(c);
        }
        return out;
    }
}
