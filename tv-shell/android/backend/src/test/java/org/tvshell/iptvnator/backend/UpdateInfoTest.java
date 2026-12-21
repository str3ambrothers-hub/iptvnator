package org.tvshell.iptvnator.backend;

import static org.tvshell.iptvnator.backend.TestMain.assertEquals;
import static org.tvshell.iptvnator.backend.TestMain.assertTrue;

public class UpdateInfoTest {
    private static final String TRUSTED = "https://github.com/owner/repo/releases/download/";

    public void testParsesAValidFile() {
        UpdateInfo i = UpdateInfo.parse("{\"versionCode\":29123456,\"versionName\":\"0.1.0\",\"apkUrl\":\"" + TRUSTED + "tv/x.apk\"}", TRUSTED);
        assertTrue("parsed", i != null);
        assertEquals("code", 29123456L, Long.valueOf(i.versionCode));
        assertTrue("newer than an older build", i.isNewerThan(29123455L));
        assertTrue("not newer than itself", !i.isNewerThan(29123456L));
    }

    public void testRejectsAnUntrustedOrBrokenFile() {
        assertTrue("other host", UpdateInfo.parse("{\"versionCode\":5,\"apkUrl\":\"https://evil.example/x.apk\"}", TRUSTED) == null);
        assertTrue("plain http", UpdateInfo.parse("{\"versionCode\":5,\"apkUrl\":\"http://github.com/owner/repo/releases/download/x.apk\"}", TRUSTED) == null);
        assertTrue("no code", UpdateInfo.parse("{\"apkUrl\":\"" + TRUSTED + "x.apk\"}", TRUSTED) == null);
        assertTrue("not json", UpdateInfo.parse("<html>", TRUSTED) == null);
        assertTrue("null", UpdateInfo.parse(null, TRUSTED) == null);
    }

    public void testBuildDate() {
        assertEquals("date", "1970-01-01 00:01 UTC", UpdateInfo.buildDate(1));
    }
}
