package org.tvshell.iptvnator.backend;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the live categories and channels for the native Live TV screen, with the same main/backup
 * server fallback the page has: when the first server does not answer, the next one is tried and the
 * one that worked is reported so the screen can keep using it.
 */
public final class LiveClient {
    private static final int TIMEOUT_MS = WebBackend.TIMEOUT_XTREAM_MS;
    private final HttpFetcher fetcher;
    private volatile String workingServer;

    public LiveClient(HttpFetcher fetcher) {
        this.fetcher = fetcher;
    }

    /** The server that answered last, or null before the first answer. */
    public String workingServer() {
        return workingServer;
    }

    /** {@code servers} in the order to try them (the account's own server first, then the backup). */
    public List<LiveTv.Category> categories(LiveTv.Account account, List<String> servers) throws ProviderException {
        return LiveTv.parseCategories(call(account, servers, "get_live_categories", null));
    }

    public List<LiveTv.Channel> channels(LiveTv.Account account, List<String> servers) throws ProviderException {
        return LiveTv.parseChannels(call(account, servers, "get_live_streams", null));
    }

    /** Just one category's channels (the sports refresh re-reads a category that has no guide to keep its names current). */
    public List<LiveTv.Channel> channels(LiveTv.Account account, List<String> servers, String categoryId) throws ProviderException {
        return LiveTv.parseChannels(call(account, servers, "get_live_streams", categoryId));
    }

    /** One channel's own schedule from the provider ({@code get_simple_data_table}), as the web guide asks for it. */
    public List<LiveTv.Programme> fullEpg(LiveTv.Account account, List<String> servers, String streamId) throws ProviderException {
        return LiveTv.parseFullEpg(call(account, servers, "get_simple_data_table", null, streamId));
    }

    private String call(LiveTv.Account account, List<String> servers, String action, String categoryId) throws ProviderException {
        return call(account, servers, action, categoryId, null);
    }

    private String call(LiveTv.Account account, List<String> servers, String action, String categoryId, String streamId) throws ProviderException {
        ProviderException last = null;
        for (String server : servers) {
            if (server == null || server.trim().isEmpty()) continue;
            try {
                Map<String, String> params = new LinkedHashMap<String, String>();
                params.put("username", account.username);
                params.put("password", account.password);
                params.put("action", action);
                if (categoryId != null && !categoryId.isEmpty()) params.put("category_id", categoryId);
                if (streamId != null && !streamId.isEmpty()) params.put("stream_id", streamId);
                Map<String, String> headers = new LinkedHashMap<String, String>();
                if (account.userAgent != null) headers.put("User-Agent", account.userAgent);
                String url = PortalUrls.withQuery(PortalUrls.xtreamApiUrl(PortalUrls.normalizeXtreamServerUrl(server)), params);
                HttpFetcher.Result result = fetcher.get(url, headers, TIMEOUT_MS);
                workingServer = server;
                return result.body;
            } catch (ProviderException e) {
                last = e;
            } catch (IllegalArgumentException e) {
                // A server address that is not usable: try the next one.
            }
        }
        if (last != null) throw last;
        throw new ProviderException("No server to ask", "ENOSERVER");
    }
}
