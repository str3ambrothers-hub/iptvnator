package org.tvshell.iptvnator.backend;

import java.util.Map;

/**
 * What the app learns about the newest published build: a small JSON file next to the APK on the release
 * ({"versionCode":29123456,"versionName":"0.1.0","apkUrl":"https://github.com/..."}). The version code is the commit time in
 * minutes since 1970, so a higher number is a newer build.
 */
public final class UpdateInfo {
    public final long versionCode;
    public final String versionName;
    public final String apkUrl;

    UpdateInfo(long versionCode, String versionName, String apkUrl) {
        this.versionCode = versionCode;
        this.versionName = versionName;
        this.apkUrl = apkUrl;
    }

    /** The parsed file, or null when it is not valid or the APK address is not under {@code trustedPrefix}. */
    public static UpdateInfo parse(String json, String trustedPrefix) {
        if (json == null) return null;
        try {
            Object parsed = Json.parse(json.trim());
            if (!(parsed instanceof Map)) return null;
            @SuppressWarnings("unchecked")
            Map<String, Object> o = (Map<String, Object>) parsed;
            Object rawCode = o.get("versionCode");
            long code = rawCode instanceof Number ? ((Number) rawCode).longValue() : 0;
            String url = Json.optString(o, "apkUrl");
            if (code <= 0 || url == null || url.isEmpty() || trustedPrefix == null || !url.startsWith(trustedPrefix)) return null;
            String name = Json.optString(o, "versionName");
            return new UpdateInfo(code, name == null ? "" : name, url);
        } catch (RuntimeException e) {
            return null;
        }
    }

    public boolean isNewerThan(long installedVersionCode) {
        return versionCode > installedVersionCode;
    }

    /** The build's date, from its version code (minutes since 1970), as "2026-12-11 13:09" in UTC. */
    public static String buildDate(long versionCode) {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.ROOT);
        f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        return f.format(new java.util.Date(versionCode * 60000L)) + " UTC";
    }
}
