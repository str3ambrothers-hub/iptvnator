package org.tvshell.iptvnator;

import android.content.Context;
import android.content.SharedPreferences;

/** The shell's few settings. */
public class Prefs {

    public static final String NAME = "tvshell";
    public static final String KEY_LAYOUT_WIDTH = "layoutWidth";
    public static final String KEY_PROMPT_ON_ERROR = "promptExternalOnError";
    public static final String KEY_EXTERNAL_PLAYER = "externalPlayerPackage";
    public static final String KEY_SERVER_PORT = "serverPort";
    public static final String KEY_DEBUG = "webDebug";
    public static final String KEY_NATIVE_LIVE_GRID = "nativeLiveGrid";
    public static final String KEY_LIVE_ONLY_EPG = "liveOnlyEpg";
    public static final String KEY_LIVE_PREVIEW_ON_OK = "livePreviewOnOk";
    public static final String KEY_LIVE_HIDE_CATEGORIES = "liveHideCategories";
    public static final String KEY_LIVE_CLOCK12 = "liveClock12";
    public static final String KEY_LIVE_LAST_CHANNEL = "liveLastChannel";
    public static final String KEY_DUAL_STREAM = "dualStream";
    public static final String KEY_ENGLISH_AUDIO = "englishAudio";
    public static final String KEY_DTS_CONVERT = "dtsConvert";
    public static final String KEY_DUAL_STACKED = "dualStacked";
    public static final String KEY_DUAL_PICTURE = "dualPicture";
    public static final String KEY_UPDATE_CHECK = "updateCheck";
    public static final String KEY_UPDATE_CHECKED_AT = "updateCheckedAt";
    public static final String KEY_UPDATE_SNOOZED_AT = "updateSnoozedAt";
    public static final String KEY_UPDATE_SNOOZED_CODE = "updateSnoozedCode";

    public static final int DEFAULT_LAYOUT_WIDTH = 1280;

    private final SharedPreferences prefs;

    public Prefs(Context context) {
        prefs = context.getApplicationContext().getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    /** CSS layout width of the web app (960 = big & phone-like, 1280 = desktop, 1600 = dense). */
    public int layoutWidth() {
        return prefs.getInt(KEY_LAYOUT_WIDTH, DEFAULT_LAYOUT_WIDTH);
    }

    public void setLayoutWidth(int width) {
        prefs.edit().putInt(KEY_LAYOUT_WIDTH, width).apply();
    }

    /** Offer the external player when the browser player cannot play a stream. */
    public boolean promptExternalOnError() {
        return prefs.getBoolean(KEY_PROMPT_ON_ERROR, true);
    }

    public void setPromptExternalOnError(boolean value) {
        prefs.edit().putBoolean(KEY_PROMPT_ON_ERROR, value).apply();
    }

    /** Package name of the preferred external player, or null for the system chooser. */
    public String externalPlayerPackage() {
        String value = prefs.getString(KEY_EXTERNAL_PLAYER, null);
        return value == null || value.isEmpty() ? null : value;
    }

    public void setExternalPlayerPackage(String packageName) {
        prefs.edit().putString(KEY_EXTERNAL_PLAYER, packageName == null ? "" : packageName).apply();
    }

    public int serverPort() {
        return prefs.getInt(KEY_SERVER_PORT, 43330);
    }

    /** False until the first server start persisted the port the web app's storage belongs to. */
    public boolean hasServerPort() {
        return prefs.contains(KEY_SERVER_PORT);
    }

    public void setServerPort(int port) {
        prefs.edit().putInt(KEY_SERVER_PORT, port).apply();
    }

    /** Remote debugging of the WebView (chrome://inspect over ADB). */
    public boolean webDebug() {
        return prefs.getBoolean(KEY_DEBUG, false);
    }

    public void setWebDebug(boolean value) {
        prefs.edit().putBoolean(KEY_DEBUG, value).apply();
    }

    /** Live TV categories the owner hid / channels picked as favorites, per login ({@code account} = server|user). */
    public java.util.Set<String> liveHidden(String account) {
        return new java.util.HashSet<String>(prefs.getStringSet("liveHidden:" + account, new java.util.HashSet<String>()));
    }

    public void setLiveHidden(String account, java.util.Set<String> ids) {
        prefs.edit().putStringSet("liveHidden:" + account, new java.util.HashSet<String>(ids)).apply();
    }

    public java.util.Set<String> liveFavorites(String account) {
        return new java.util.HashSet<String>(prefs.getStringSet("liveFavorites:" + account, new java.util.HashSet<String>()));
    }

    public void setLiveFavorites(String account, java.util.Set<String> ids) {
        prefs.edit().putStringSet("liveFavorites:" + account, new java.util.HashSet<String>(ids)).apply();
    }

    /** The native Live TV screen shows the time grid (on) or the simple channel list (off). */
    public boolean nativeLiveGrid() {
        return prefs.getBoolean(KEY_NATIVE_LIVE_GRID, true);
    }

    public void setNativeLiveGrid(boolean value) {
        prefs.edit().putBoolean(KEY_NATIVE_LIVE_GRID, value).apply();
    }

    /** Native Live TV grid: the category list slides away once a category is picked and comes back with Back (off: it stays). */
    public boolean liveHideCategories() {
        return prefs.getBoolean(KEY_LIVE_HIDE_CATEGORIES, true);
    }

    /** Native Live TV guide times as 1:30 PM (off: 13:30). */
    public boolean liveClock12() {
        return prefs.getBoolean(KEY_LIVE_CLOCK12, true);
    }

    /** Native Live TV: holding Back in the full-screen player goes to the channel watched before (off: Back always leaves). */
    public boolean liveLastChannel() {
        return prefs.getBoolean(KEY_LIVE_LAST_CHANNEL, true);
    }

    /** Two streams on one screen (Menu key in the full-screen player). On unless switched off in Settings. */
    public boolean dualStream() {
        return prefs.getBoolean(KEY_DUAL_STREAM, true);
    }

    public void setDualStream(boolean value) {
        prefs.edit().putBoolean(KEY_DUAL_STREAM, value).apply();
    }

    /** Dual screen picture: 0 fit (whole picture), 1 fill (crops the edges), 2 stretch (distorts). */
    public int dualPicture() {
        int v = prefs.getInt(KEY_DUAL_PICTURE, 0);
        return v < 0 || v > 2 ? 0 : v;
    }

    public void setDualPicture(int value) {
        prefs.edit().putInt(KEY_DUAL_PICTURE, value).apply();
    }

    /** Phone app: a cast whose sound is DTS goes through the phone, which turns the sound into AAC (on unless switched off). */
    public boolean dtsConvert() {
        return prefs.getBoolean(KEY_DTS_CONVERT, true);
    }

    public void setDtsConvert(boolean value) {
        prefs.edit().putBoolean(KEY_DTS_CONVERT, value).apply();
    }

    /** Movies and episodes start with the English sound track when they have one (on unless switched off in Settings). */
    public boolean englishAudio() {
        return prefs.getBoolean(KEY_ENGLISH_AUDIO, true);
    }

    public void setEnglishAudio(boolean value) {
        prefs.edit().putBoolean(KEY_ENGLISH_AUDIO, value).apply();
    }

    /** Dual screen layout: false = side by side, true = one above the other. */
    public boolean dualStacked() {
        return prefs.getBoolean(KEY_DUAL_STACKED, false);
    }

    public void setDualStacked(boolean value) {
        prefs.edit().putBoolean(KEY_DUAL_STACKED, value).apply();
    }

    /** Look for a newer build when the app opens (on unless switched off in Settings). */
    public boolean updateCheck() {
        return prefs.getBoolean(KEY_UPDATE_CHECK, true);
    }

    public void setUpdateCheck(boolean value) {
        prefs.edit().putBoolean(KEY_UPDATE_CHECK, value).apply();
    }

    /** "Later" on the update question: that build is not offered again for a few hours (a newer one is). */
    public void snoozeUpdate(long code, long millis) {
        prefs.edit().putLong(KEY_UPDATE_SNOOZED_CODE, code).putLong(KEY_UPDATE_SNOOZED_AT, millis).apply();
    }

    public long updateSnoozedCode() {
        return prefs.getLong(KEY_UPDATE_SNOOZED_CODE, 0);
    }

    public long updateSnoozedAt() {
        return prefs.getLong(KEY_UPDATE_SNOOZED_AT, 0);
    }

    public long updateCheckedAt() {
        return prefs.getLong(KEY_UPDATE_CHECKED_AT, 0);
    }

    public void setUpdateCheckedAt(long millis) {
        prefs.edit().putLong(KEY_UPDATE_CHECKED_AT, millis).apply();
    }

    public void setLiveLastChannel(boolean value) {
        prefs.edit().putBoolean(KEY_LIVE_LAST_CHANNEL, value).apply();
    }

    public void setLiveClock12(boolean value) {
        prefs.edit().putBoolean(KEY_LIVE_CLOCK12, value).apply();
    }

    public void setLiveHideCategories(boolean value) {
        prefs.edit().putBoolean(KEY_LIVE_HIDE_CATEGORIES, value).apply();
    }

    /** Native Live TV: the corner picture starts on the first OK and the second OK goes full screen (off: it starts by itself). */
    public boolean livePreviewOnOk() {
        return prefs.getBoolean(KEY_LIVE_PREVIEW_ON_OK, true);
    }

    public void setLivePreviewOnOk(boolean value) {
        prefs.edit().putBoolean(KEY_LIVE_PREVIEW_ON_OK, value).apply();
    }

    /** "Only with EPG" in the native Live TV screen (off by default: every channel is listed). */
    public boolean liveOnlyEpg() {
        return prefs.getBoolean(KEY_LIVE_ONLY_EPG, false);
    }

    public void setLiveOnlyEpg(boolean value) {
        prefs.edit().putBoolean(KEY_LIVE_ONLY_EPG, value).apply();
    }

    /** Where an episode or film was left off when casting through the phone (milliseconds), 0 when unknown. */
    public long castPosition(String key) {
        return prefs.getLong("castpos." + key, 0L);
    }

    public void setCastPosition(String key, long ms) {
        prefs.edit().putLong("castpos." + key, ms).apply();
    }

    public void clearCastPosition(String key) {
        prefs.edit().remove("castpos." + key).apply();
    }
}
