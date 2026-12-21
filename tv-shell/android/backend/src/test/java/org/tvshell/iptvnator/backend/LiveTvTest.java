package org.tvshell.iptvnator.backend;

import static org.tvshell.iptvnator.backend.TestMain.assertEquals;
import static org.tvshell.iptvnator.backend.TestMain.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** The data behind the native Live TV screen (synthetic names and addresses only). */
public class LiveTvTest {

    static final String CATEGORIES = "[{\"category_id\":\"5\",\"category_name\":\"Sports\"},{\"category_id\":7,\"category_name\":\"News\"},{\"category_id\":\"\",\"category_name\":\"Broken\"}]";
    static final String STREAMS = "[{\"num\":1.0,\"name\":\"Sports One\",\"stream_id\":101,\"stream_icon\":\"http://img.example/1.png\",\"epg_channel_id\":\"one.example\",\"category_id\":\"5\"},"
        + "{\"num\":\"2\",\"name\":\"News Now\",\"stream_id\":\"102\",\"stream_icon\":null,\"epg_channel_id\":\"\",\"category_id\":\"7\"},"
        + "{\"name\":\"No Number\",\"stream_id\":103,\"category_id\":\"5\"},"
        + "{\"name\":\"\",\"stream_id\":104},{\"stream_id\":105}]";

    public void testCategoriesKeepOrderAndSkipBrokenEntries() {
        List<LiveTv.Category> list = LiveTv.parseCategories(CATEGORIES);
        assertEquals("count", 2, Integer.valueOf(list.size()));
        assertEquals("first id", "5", list.get(0).id);
        assertEquals("number id as text", "7", list.get(1).id);
        assertEquals("not a list", 0, Integer.valueOf(LiveTv.parseCategories("{\"user_info\":{}}").size()));
        assertEquals("not json", 0, Integer.valueOf(LiveTv.parseCategories("Not JSON").size()));
        assertEquals("null", 0, Integer.valueOf(LiveTv.parseCategories(null).size()));
    }

    public void testHiddenCategoriesAndFavorites() {
        List<LiveTv.Category> cats = LiveTv.parseCategories(CATEGORIES);
        List<LiveTv.Channel> chans = LiveTv.parseChannels(STREAMS);
        java.util.Set<String> hidden = new java.util.HashSet<String>(Arrays.asList("5"));
        assertEquals("a hidden category leaves the category list", 1, Integer.valueOf(LiveTv.visibleCategories(cats, hidden).size()));
        assertEquals("kept category", "7", LiveTv.visibleCategories(cats, hidden).get(0).id);
        assertEquals("its channels leave 'All channels'", 1, Integer.valueOf(LiveTv.withoutCategories(chans, hidden).size()));
        assertEquals("nothing hidden changes nothing", 3, Integer.valueOf(LiveTv.withoutCategories(chans, new java.util.HashSet<String>()).size()));
        assertEquals("null hides nothing", 3, Integer.valueOf(LiveTv.withoutCategories(chans, null).size()));
        java.util.Set<String> favs = new java.util.HashSet<String>(Arrays.asList("102", "101", "999"));
        List<LiveTv.Channel> picked = LiveTv.favorites(chans, favs);
        assertEquals("favorites that exist", 2, Integer.valueOf(picked.size()));
        assertEquals("favorites keep the channel order", "101", picked.get(0).id);
        assertEquals("no favorites", 0, Integer.valueOf(LiveTv.favorites(chans, null).size()));
        assertEquals("favorites ignore hidden categories", 1, Integer.valueOf(LiveTv.favorites(chans, new java.util.HashSet<String>(Arrays.asList("101"))).size()));
    }

    public void testCategoryPrefixAndGroups() {
        assertEquals("pipe", "USA", LiveTv.categoryPrefix("USA | News"));
        assertEquals("symbols and brackets first", "EN", LiveTv.categoryPrefix("|EN| Kids"));
        assertEquals("bracket", "EN", LiveTv.categoryPrefix("[EN] Kids"));
        assertEquals("dash", "Canada", LiveTv.categoryPrefix("Canada - Sports"));
        assertEquals("short caps word", "USA", LiveTv.categoryPrefix("USA Sports"));
        assertEquals("plain name has none", "", LiveTv.categoryPrefix("Premier League"));
        assertEquals("single word has none", "", LiveTv.categoryPrefix("Sports"));
        assertEquals("null", "", LiveTv.categoryPrefix(null));
        List<LiveTv.Category> cats = new ArrayList<LiveTv.Category>();
        String[] names = {"USA | News", "Canada - Sports", "USA | Sports", "Kids", "canada - Movies", "UK | Docs"};
        for (int i = 0; i < names.length; i++) cats.add(new LiveTv.Category("" + i, names[i]));
        List<LiveTv.CategoryGroup> groups = LiveTv.groupCategories(cats);
        assertEquals("two groups and the rest", 3, Integer.valueOf(groups.size()));
        assertEquals("first group by first member", "USA", groups.get(0).label);
        assertEquals("usa members", 2, Integer.valueOf(groups.get(0).categories.size()));
        assertEquals("case-insensitive key", 2, Integer.valueOf(groups.get(1).categories.size()));
        assertEquals("last is Other", "Other", groups.get(2).label);
        assertEquals("a lone prefix and a plain name go to Other", 2, Integer.valueOf(groups.get(2).categories.size()));
    }

    public void testChannelsParse() {
        List<LiveTv.Channel> list = LiveTv.parseChannels(STREAMS);
        assertEquals("nameless entries skipped", 3, Integer.valueOf(list.size()));
        assertEquals("decimal number", 1, Integer.valueOf(list.get(0).number));
        assertEquals("text number", 2, Integer.valueOf(list.get(1).number));
        assertEquals("missing number falls back to position", 3, Integer.valueOf(list.get(2).number));
        assertEquals("null icon is empty", "", list.get(1).icon);
        assertEquals("text stream id", "102", list.get(1).id);
        assertEquals("epg id", "one.example", list.get(0).epgId);
    }

    public void testStreamUrlAndSearchAndCategory() {
        assertEquals("url", "http://s.example:8080/live/u/p/101.m3u8", LiveTv.streamUrl("http://s.example:8080/", "u", "p", "101"));
        List<LiveTv.Channel> all = LiveTv.parseChannels(STREAMS);
        assertEquals("category", 2, Integer.valueOf(LiveTv.inCategory(all, "5").size()));
        assertEquals("all", 3, Integer.valueOf(LiveTv.inCategory(all, null).size()));
        assertEquals("search words in any order", 1, Integer.valueOf(LiveTv.search(all, "one sports").size()));
        assertEquals("search case", 1, Integer.valueOf(LiveTv.search(all, "NEWS").size()));
        assertEquals("empty search keeps all", 3, Integer.valueOf(LiveTv.search(all, "  ").size()));
    }

    public void testNowNextFromGuideAnswerByIdAndByName() {
        List<LiveTv.Channel> all = LiveTv.parseChannels(STREAMS);
        long now = 1000;
        Map<String, Object> answer = new java.util.LinkedHashMap<String, Object>();
        answer.put("channels", new Json.Raw("{\"one.example\":[[1500,2000,\"Later\",\"\"],[500,1200,\"Now Show\",\"About it\"],[100,500,\"Earlier\",\"\"]]}"));
        answer.put("byName", new Json.Raw("{\"News Now\":[[900,1100,\"Headlines\",\"\"]]}"));
        Map<String, LiveTv.NowNext> out = LiveTv.nowNext(all, answer, now);
        assertEquals("now by id", "Now Show", out.get("101").now.title);
        assertEquals("next by id (list was out of order)", "Later", out.get("101").next.title);
        assertEquals("now by name", "Headlines", out.get("102").now.title);
        assertTrue("no next by name", out.get("102").next == null);
        assertTrue("unknown channel absent", !out.containsKey("103"));
        assertEquals("progress value", Float.valueOf(0.7143f), Float.valueOf(Math.round(out.get("101").now.progress(now) * 10000f) / 10000f));
        assertEquals("nothing known", 0, Integer.valueOf(LiveTv.nowNext(all, null, now).size()));
    }

    public void testRememberedAccountNeverPrintsPassword() {
        LiveTv.remember(new LiveTv.Account("http://s.example:8080/", "user1", "secret-pass", null));
        LiveTv.Account a = LiveTv.lastAccount();
        assertEquals("server trimmed", "http://s.example:8080", a.server);
        assertTrue("no password in text", !a.toString().contains("secret-pass"));
        LiveTv.remember(new LiveTv.Account("", "x", "y", null));
        assertEquals("empty server ignored", "user1", LiveTv.lastAccount().username);
    }

    public void testBackendRemembersTheLoginOfXtreamRequests() {
        WebBackendTest.FakeFetcher fetcher = new WebBackendTest.FakeFetcher();
        fetcher.answers.put("http://xc.example:8080/player_api.php", "[]");
        WebBackend backend = new WebBackend(fetcher, "/api");
        WebBackend.Response reg = backend.handle("POST", "/provider-targets", WebBackendTest.query(), "{\"url\":\"http://xc.example:8080/get.php?username=u&password=p\"}");
        @SuppressWarnings("unchecked")
        String id = (String) ((Map<String, Object>) Json.parse(reg.bodyText())).get("targetId");
        backend.handle("GET", "/xtream", WebBackendTest.query("targetId", id, "username", "synthetic-user", "password", "synthetic-pass", "action", "get_live_streams"), null);
        LiveTv.Account a = LiveTv.lastAccount();
        assertEquals("user", "synthetic-user", a.username);
        assertEquals("server", "http://xc.example:8080", a.server);
    }

    public void testClientFallsBackToTheNextServer() throws Exception {
        WebBackendTest.FakeFetcher fetcher = new WebBackendTest.FakeFetcher();
        fetcher.answers.put("http://backup.example:8080/player_api.php?username=u&password=p&action=get_live_categories", CATEGORIES);
        LiveClient client = new LiveClient(fetcher);
        LiveTv.Account account = new LiveTv.Account("http://main.example:8080", "u", "p", "Agent/1");
        List<LiveTv.Category> list = client.categories(account, Arrays.asList("http://main.example:8080", "http://backup.example:8080"));
        assertEquals("answered by the backup", 2, Integer.valueOf(list.size()));
        assertEquals("working server remembered", "http://backup.example:8080", client.workingServer());
        assertEquals("main tried first", 2, Integer.valueOf(fetcher.urls.size()));
        assertEquals("user agent sent", "Agent/1", fetcher.headers.get(0).get("User-Agent"));

        boolean failed = false;
        try {
            new LiveClient(fetcher).channels(account, new ArrayList<String>(Arrays.asList("http://main.example:8080")));
        } catch (ProviderException expected) {
            failed = true;
        }
        assertTrue("every server failing throws", failed);
    }

    // ---------------------------------------------------------------- programme grid

    private static Map<String, Object> answerWith(String channelsJson, String byNameJson) {
        Map<String, Object> answer = new java.util.LinkedHashMap<String, Object>();
        if (channelsJson != null) answer.put("channels", new Json.Raw(channelsJson));
        if (byNameJson != null) answer.put("byName", new Json.Raw(byNameJson));
        return answer;
    }

    public void testSchedulesKeepEveryProgrammeOldestFirst() {
        List<LiveTv.Channel> all = LiveTv.parseChannels(STREAMS);
        Map<String, List<LiveTv.Programme>> out = LiveTv.schedules(all,
            answerWith("{\"one.example\":[[1500,2000,\"Later\",\"\"],[500,1200,\"Now Show\",\"About it\"],[100,500,\"Earlier\",\"\"]]}",
                "{\"News Now\":[[900,1100,\"Headlines\",\"\"]]}"));
        assertEquals("three programmes by id", 3, Integer.valueOf(out.get("101").size()));
        assertEquals("sorted", "Earlier", out.get("101").get(0).title);
        assertEquals("sorted last", "Later", out.get("101").get(2).title);
        assertEquals("by name", "Headlines", out.get("102").get(0).title);
        assertTrue("channel without any is absent", !out.containsKey("103"));
        assertEquals("no answer", 0, Integer.valueOf(LiveTv.schedules(all, null).size()));
    }

    public void testWindowStartsAtTheCurrentHourInTheViewersZone() {
        long now = 1700000000L + 1500; // some moment
        long utc = LiveTv.windowStart(now, 0);
        assertEquals("on the hour (UTC)", 0L, Long.valueOf(utc % 3600));
        assertTrue("not after now", utc <= now);
        assertTrue("less than an hour back", now - utc < 3600);
        long india = LiveTv.windowStart(now, 5 * 3600 + 1800); // UTC+5:30
        assertEquals("on a local hour in a half-hour zone", 0L, Long.valueOf((india + 5 * 3600 + 1800) % 3600));
        assertTrue("less than an hour back there too", now - india < 3600 && india <= now);
    }

    public void testIndexAtFindsWhatIsOnOrWhatComesNext() {
        List<LiveTv.Programme> list = LiveTv.programmes(new ArrayList<Object>(Arrays.<Object>asList(
            Arrays.<Object>asList(100L, 200L, "A", ""), Arrays.<Object>asList(200L, 300L, "B", ""), Arrays.<Object>asList(400L, 500L, "C", ""))));
        assertEquals("inside", 1, Integer.valueOf(LiveTv.indexAt(list, 250)));
        assertEquals("boundary belongs to the next", 1, Integer.valueOf(LiveTv.indexAt(list, 200)));
        assertEquals("gap gives the next one", 2, Integer.valueOf(LiveTv.indexAt(list, 350)));
        assertEquals("after the last gives the last", 2, Integer.valueOf(LiveTv.indexAt(list, 900)));
        assertEquals("before the first gives the first", 0, Integer.valueOf(LiveTv.indexAt(list, 10)));
        assertEquals("empty", -1, Integer.valueOf(LiveTv.indexAt(new ArrayList<LiveTv.Programme>(), 10)));
        assertEquals("first in window skips finished ones", 1, Integer.valueOf(LiveTv.firstInWindow(list, 200)));
        assertEquals("nothing left", -1, Integer.valueOf(LiveTv.firstInWindow(list, 500)));
    }

    public void testViewScrollsOnlyAsFarAsNeeded() {
        long win = 10000, end = win + LiveTv.WINDOW_SEC, span = 9000;
        assertEquals("already visible: no move", 10000L, Long.valueOf(LiveTv.ensureVisible(10000, span, 11000, 12000, win, end)));
        assertEquals("block past the right edge: its end lines up with the right edge", 11500L, Long.valueOf(LiveTv.ensureVisible(10000, span, 18000, 20500, win, end)));
        assertEquals("block before the left edge: its start lines up with the left edge", 10500L, Long.valueOf(LiveTv.ensureVisible(12000, span, 10500, 11000, win, end)));
        assertEquals("block longer than the view: start at the left edge", 12000L, Long.valueOf(LiveTv.ensureVisible(10000, span, 12000, 25000, win, end)));
        assertEquals("never before the window", 10000L, Long.valueOf(LiveTv.clampView(5000, span, win, end)));
        assertEquals("never past the window end", end - span, Long.valueOf(LiveTv.clampView(end, span, win, end)));
    }

    public void testOnlyWithGuideShowsSparseCategoriesWhole() {
        List<LiveTv.Channel> all = LiveTv.parseChannels(STREAMS); // 101, 102, 103
        java.util.Set<String> one = new java.util.HashSet<String>(Arrays.asList("101"));
        assertEquals("guide not read yet: only the known ones", 1, Integer.valueOf(LiveTv.onlyWithGuide(all, one, false).size()));
        assertEquals("nothing known yet: nothing", 0, Integer.valueOf(LiveTv.onlyWithGuide(all, new java.util.HashSet<String>(), false).size()));
        assertEquals("read, most have none (sports): every channel", 3, Integer.valueOf(LiveTv.onlyWithGuide(all, one, true).size()));
        java.util.Set<String> two = new java.util.HashSet<String>(Arrays.asList("101", "102"));
        assertEquals("read, most have one: only those", 2, Integer.valueOf(LiveTv.onlyWithGuide(all, two, true).size()));
        assertTrue("exactly half is not sparse", !LiveTv.isSparse(2, 4));
        assertTrue("under half is", LiveTv.isSparse(1, 4));
    }

    public void testFreshNamesReplaceOldOnesInPlace() {
        List<LiveTv.Channel> all = LiveTv.parseChannels(STREAMS);
        List<LiveTv.Channel> fresh = LiveTv.parseChannels("[{\"name\":\"Sports One: Team A v Team B\",\"stream_id\":101,\"category_id\":\"5\"}]");
        assertTrue("a changed name is noticed", LiveTv.namesDiffer(all, fresh));
        assertTrue("the same names are not", !LiveTv.namesDiffer(all, all));
        List<LiveTv.Channel> out = LiveTv.withNames(all, fresh);
        assertEquals("same size", 3, Integer.valueOf(out.size()));
        assertEquals("new name", "Sports One: Team A v Team B", out.get(0).name);
        assertEquals("number kept", 1, Integer.valueOf(out.get(0).number));
        assertEquals("epg id kept", "one.example", out.get(0).epgId);
        assertEquals("logo kept when the answer has none", "http://img.example/1.png", out.get(0).icon);
        assertEquals("others untouched", "News Now", out.get(1).name);
    }

    public void testClientAsksForOneCategory() throws Exception {
        WebBackendTest.FakeFetcher fetcher = new WebBackendTest.FakeFetcher();
        fetcher.answers.put("http://main.example:8080/player_api.php?username=u&password=p&action=get_live_streams&category_id=5", STREAMS);
        LiveClient client = new LiveClient(fetcher);
        LiveTv.Account account = new LiveTv.Account("http://main.example:8080", "u", "p", null);
        assertEquals("answered", 3, Integer.valueOf(client.channels(account, Arrays.asList("http://main.example:8080"), "5").size()));
    }

    public void testCoverageByIdAndByName() throws Exception {
        XmltvGuideStore store = new XmltvGuideStore(new WebBackendTest.FakeFetcher());
        assertTrue("not read yet is null", store.coverage(Arrays.asList("a"), Arrays.asList("A")) == null);
    }

    public void testProviderScheduleIsReadAndTheLongerListWins() {
        // "Evening News" and "Night Show" as the provider sends them: base64, unix times as text.
        String json = "{\"epg_listings\":[{\"title\":\"TmlnaHQgU2hvdw==\",\"description\":\"\",\"start_timestamp\":\"1795800000\",\"stop_timestamp\":\"1795803600\"},"
            + "{\"title\":\"RXZlbmluZyBOZXdz\",\"description\":\"TG9jYWw=\",\"start_timestamp\":\"1795796400\",\"stop_timestamp\":\"1795800000\"},"
            + "{\"title\":\"x\",\"start_timestamp\":\"0\",\"stop_timestamp\":\"5\"}]}";
        java.util.List<LiveTv.Programme> own = LiveTv.parseFullEpg(json);
        assertEquals("bad rows dropped", Integer.valueOf(2), Integer.valueOf(own.size()));
        assertEquals("oldest first", "Evening News", own.get(0).title);
        assertEquals("description decoded", "Local", own.get(0).description);
        assertEquals("ends at", Long.valueOf(1795803600L), Long.valueOf(LiveTv.endsAt(own)));
        assertTrue("junk is an empty list", LiveTv.parseFullEpg("not json").isEmpty() && LiveTv.parseFullEpg("[]").isEmpty());
        java.util.List<LiveTv.Programme> shortList = java.util.Collections.singletonList(
            LiveTv.parseFullEpg("{\"epg_listings\":[{\"title\":\"QQ==\",\"start_timestamp\":\"1795796400\",\"stop_timestamp\":\"1795800000\"}]}").get(0));
        assertTrue("the provider's list reaches further, so it wins", LiveTv.longer(shortList, own) == own);
        assertTrue("a shorter provider list does not replace the file's", LiveTv.longer(own, shortList) == own);
        assertTrue("nothing from the file: the provider's", LiveTv.longer(null, own) == own);
        assertTrue("nothing from the provider: the file's", LiveTv.longer(shortList, null) == shortList);
    }
}
