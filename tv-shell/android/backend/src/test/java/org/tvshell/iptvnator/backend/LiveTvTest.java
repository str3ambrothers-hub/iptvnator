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
}
