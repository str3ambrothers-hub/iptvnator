package org.tvshell.iptvnator.backend;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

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
        if (account != null && !account.server.isEmpty() && !account.username.isEmpty()) {
            Account before = lastAccount;
            lastAccount = account;
            boolean changed = before == null || !before.server.equals(account.server) || !before.username.equals(account.username);
            Runnable listener = accountListener;
            if (changed && listener != null) listener.run();
        }
    }

    /** Set by the app: called (on the caller's thread, so it must return quickly) when a different login is seen. */
    public static volatile Runnable accountListener;

    /** The app's preload of the live lists: idle | loading | ready | error. While loading, the guide status tells the loading screen to keep waiting. */
    public static volatile String listState = "idle";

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

    /** A group of categories that share a country / language prefix ("USA | News", "USA | Sports" -> USA). */
    public static final class CategoryGroup {
        public final String label;
        public final List<Category> categories = new ArrayList<Category>();

        CategoryGroup(String label) {
            this.label = label;
        }
    }

    private static final java.util.regex.Pattern PREFIX_DELIMITED =
        java.util.regex.Pattern.compile("^\\p{L}{2,12}(?=\\s*[|:/\\-\u2013\u2014\u00b7\u2022\u00bb>\\])])");
    private static final java.util.regex.Pattern PREFIX_CAPS = java.util.regex.Pattern.compile("^\\p{Lu}{2,4}(?=\\s)");

    /**
     * The country / language prefix of a category name, or "" when it has none. Leading symbols and brackets are ignored;
     * the prefix is a word followed by a separator ("USA | News", "CA - Movies", "[EN] Kids") or a short ALL-CAPS word
     * ("USA Sports"). The first word of an ordinary name ("Premier League") is not a prefix.
     */
    public static String categoryPrefix(String name) {
        if (name == null) return "";
        String s = name.replaceFirst("^[^\\p{L}\\p{N}]+", "").trim();
        java.util.regex.Matcher m = PREFIX_DELIMITED.matcher(s);
        if (m.find()) return m.group();
        m = PREFIX_CAPS.matcher(s);
        if (m.find()) return m.group();
        return "";
    }

    /**
     * The categories grouped by prefix, in the order the first member appears. A prefix shared by one category only is not
     * a group; those go into the last group ("Other").
     */
    public static List<CategoryGroup> groupCategories(List<Category> cats) {
        Map<String, List<Category>> byKey = new LinkedHashMap<String, List<Category>>();
        Map<String, String> labels = new HashMap<String, String>();
        for (Category c : cats) {
            String prefix = categoryPrefix(c.name);
            String key = prefix.toLowerCase(Locale.ROOT);
            List<Category> list = byKey.get(key);
            if (list == null) {
                list = new ArrayList<Category>();
                byKey.put(key, list);
                labels.put(key, prefix.length() <= 4 ? prefix.toUpperCase(Locale.ROOT)
                    : prefix.substring(0, 1).toUpperCase(Locale.ROOT) + prefix.substring(1).toLowerCase(Locale.ROOT));
            }
            list.add(c);
        }
        List<CategoryGroup> out = new ArrayList<CategoryGroup>();
        CategoryGroup other = new CategoryGroup("Other");
        for (Map.Entry<String, List<Category>> e : byKey.entrySet()) {
            if (e.getKey().isEmpty() || e.getValue().size() < 2) {
                other.categories.addAll(e.getValue());
            } else {
                CategoryGroup g = new CategoryGroup(labels.get(e.getKey()));
                g.categories.addAll(e.getValue());
                out.add(g);
            }
        }
        if (!other.categories.isEmpty()) out.add(other);
        return out;
    }

    /** The channels that are not in a hidden category (an empty or null set hides nothing). */
    public static List<Channel> withoutCategories(List<Channel> all, Set<String> hiddenCategoryIds) {
        if (hiddenCategoryIds == null || hiddenCategoryIds.isEmpty()) return all;
        List<Channel> out = new ArrayList<Channel>();
        for (Channel c : all) if (!hiddenCategoryIds.contains(c.categoryId)) out.add(c);
        return out;
    }

    /** The favorite channels, in the order of {@code all} (hidden categories do not matter: a favorite is a deliberate pick). */
    public static List<Channel> favorites(List<Channel> all, Set<String> favoriteIds) {
        List<Channel> out = new ArrayList<Channel>();
        if (favoriteIds == null || favoriteIds.isEmpty()) return out;
        for (Channel c : all) if (favoriteIds.contains(c.id)) out.add(c);
        return out;
    }

    /** The categories that are not hidden, in order. */
    public static List<Category> visibleCategories(List<Category> cats, Set<String> hiddenCategoryIds) {
        if (hiddenCategoryIds == null || hiddenCategoryIds.isEmpty()) return cats;
        List<Category> out = new ArrayList<Category>();
        for (Category c : cats) if (!hiddenCategoryIds.contains(c.id)) out.add(c);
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

    /**
     * The provider's own schedule of one channel ({@code get_simple_data_table}): {"epg_listings":[{"title":base64,
     * "description":base64,"start_timestamp":"1795786200","stop_timestamp":"..."}]}. Unix times are used as they are.
     */
    public static List<Programme> parseFullEpg(String json) {
        List<Programme> out = new ArrayList<Programme>();
        Object parsed = parseOrNull(json);
        if (!(parsed instanceof Map)) return out;
        Object listings = ((Map<String, Object>) parsed).get("epg_listings");
        if (!(listings instanceof List)) return out;
        for (Object item : (List<Object>) listings) {
            if (!(item instanceof Map)) continue;
            Map<String, Object> m = (Map<String, Object>) item;
            long start = number(m.get("start_timestamp"));
            long stop = number(m.get("stop_timestamp"));
            if (start <= 0 || stop <= start) continue;
            out.add(new Programme(start, stop, decoded(m.get("title")), decoded(m.get("description"))));
        }
        Collections.sort(out, new java.util.Comparator<Programme>() {
            @Override
            public int compare(Programme a, Programme b) {
                return a.startSec < b.startSec ? -1 : a.startSec > b.startSec ? 1 : 0;
            }
        });
        return out;
    }

    private static long number(Object value) {
        try {
            return (long) Double.parseDouble(text(value));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Providers send titles and descriptions as base64; plain text is kept as it is. */
    private static String decoded(Object value) {
        String raw = text(value);
        if (raw.isEmpty()) return "";
        byte[] bytes = Base64Lite.decode(raw);
        if (bytes == null) return raw;
        try {
            String s = new String(bytes, "UTF-8").trim();
            return s.indexOf('\uFFFD') >= 0 ? raw : s;
        } catch (java.io.UnsupportedEncodingException e) {
            return raw;
        }
    }

    /** When the last programme of the list ends (0 for an empty list). */
    public static long endsAt(List<Programme> list) {
        long end = 0;
        if (list != null) for (Programme p : list) if (p.stopSec > end) end = p.stopSec;
        return end;
    }

    /** The guide file's list and the provider's own list of one channel: whichever reaches further ahead (a tie keeps the file's). */
    public static List<Programme> longer(List<Programme> fromFile, List<Programme> fromProvider) {
        if (fromProvider == null || fromProvider.isEmpty()) return fromFile;
        if (fromFile == null || fromFile.isEmpty()) return fromProvider;
        return endsAt(fromProvider) > endsAt(fromFile) ? fromProvider : fromFile;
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


    // -------------------------------------------------------------- programme grid

    /** The grid shows 12 hours from the start of the current hour (as the web guide does). */
    public static final long WINDOW_SEC = 12L * 3600L;

    /** Start of the current hour in the viewer's time zone ({@code utcOffsetSec}), as seconds since 1970. */
    public static long windowStart(long nowSec, long utcOffsetSec) {
        long local = nowSec + utcOffsetSec;
        return local - Math.floorMod(local, 3600L) - utcOffsetSec;
    }

    /** Every kept programme of each channel in the guide file's answer, oldest first, by stream id. Channels without any are left out. */
    @SuppressWarnings("unchecked")
    public static Map<String, List<Programme>> schedules(List<Channel> channels, Map<String, Object> guideAnswer) {
        Map<String, List<Programme>> out = new HashMap<String, List<Programme>>();
        if (guideAnswer == null) return out;
        Object byId = unwrap(guideAnswer.get("channels"));
        Object byName = unwrap(guideAnswer.get("byName"));
        for (Channel c : channels) {
            Object list = null;
            if (byId instanceof Map && !c.epgId.isEmpty()) list = ((Map<String, Object>) byId).get(c.epgId);
            if (list == null && byName instanceof Map) list = ((Map<String, Object>) byName).get(c.name);
            if (!(list instanceof List)) continue;
            List<Programme> p = programmes((List<Object>) list);
            if (!p.isEmpty()) out.put(c.id, p);
        }
        return out;
    }

    /** The programme on at {@code t}, else the first one starting after it, else the last one; -1 for an empty list. */
    public static int indexAt(List<Programme> list, long t) {
        if (list == null || list.isEmpty()) return -1;
        for (int i = 0; i < list.size(); i++) {
            Programme p = list.get(i);
            if (p.startSec <= t && t < p.stopSec) return i;
            if (p.startSec > t) return i;
        }
        return list.size() - 1;
    }

    /** The first programme that is still showing at or after the window start (earlier ones are not drawn). */
    public static int firstInWindow(List<Programme> list, long windowStartSec) {
        if (list == null) return -1;
        for (int i = 0; i < list.size(); i++) if (list.get(i).stopSec > windowStartSec) return i;
        return -1;
    }

    /** Where the left edge of the view must be so that [progStart, progStop) can be seen (a long one is lined up at its start). */
    public static long ensureVisible(long viewStart, long spanSec, long progStart, long progStop, long windowStart, long windowEnd) {
        long v = viewStart;
        if (progStart < v) v = progStart;
        else if (progStop > v + spanSec) v = progStop - spanSec;
        if (progStart < v) v = progStart; // a block longer than the view: its start at the left edge
        return clampView(v, spanSec, windowStart, windowEnd);
    }

    public static long clampView(long viewStart, long spanSec, long windowStart, long windowEnd) {
        long max = Math.max(windowStart, windowEnd - spanSec);
        return Math.max(windowStart, Math.min(max, viewStart));
    }

    /** A category counts as having no guide (sports, for example) when fewer than half of its channels have programmes. */
    public static boolean isSparse(int covered, int total) {
        return total > 0 && covered * 2 < total;
    }

    /**
     * "Only with EPG": channels that have programmes. Once the guide has been read, a category where most channels have none is
     * shown whole instead (otherwise it would be nearly empty); until then only the channels already known to have one are shown.
     */
    public static List<Channel> onlyWithGuide(List<Channel> channels, Set<String> covered, boolean guideRead) {
        List<Channel> out = new ArrayList<Channel>();
        for (Channel c : channels) if (covered.contains(c.id)) out.add(c);
        if (guideRead && isSparse(out.size(), channels.size())) return channels;
        return out;
    }

    /** {@code all} with the names and logos of the channels in {@code fresh} brought up to date (same order, same ids). */
    public static List<Channel> withNames(List<Channel> all, List<Channel> fresh) {
        Map<String, Channel> byId = new HashMap<String, Channel>();
        for (Channel c : fresh) byId.put(c.id, c);
        List<Channel> out = new ArrayList<Channel>(all.size());
        for (Channel c : all) {
            Channel f = byId.get(c.id);
            out.add(f == null ? c : new Channel(c.id, c.number, f.name, f.icon.isEmpty() ? c.icon : f.icon, c.categoryId, c.epgId));
        }
        return out;
    }

    /** True when any channel's name or logo differs in {@code fresh} (so a refresh that changed nothing is skipped). */
    public static boolean namesDiffer(List<Channel> all, List<Channel> fresh) {
        Map<String, Channel> byId = new HashMap<String, Channel>();
        for (Channel c : all) byId.put(c.id, c);
        for (Channel f : fresh) {
            Channel c = byId.get(f.id);
            if (c != null && !c.name.equals(f.name)) return true;
        }
        return false;
    }

    /** The ids of the channels flagged in {@code flags} (aligned with {@code channels}). */
    public static Set<String> idsWhere(List<Channel> channels, boolean[] flags) {
        Set<String> out = new HashSet<String>();
        if (flags == null) return out;
        for (int i = 0; i < channels.size() && i < flags.length; i++) if (flags[i]) out.add(channels.get(i).id);
        return out;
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
