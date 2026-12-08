package org.tvshell.iptvnator.backend;

import static org.tvshell.iptvnator.backend.TestMain.assertEquals;
import static org.tvshell.iptvnator.backend.TestMain.assertTrue;

import java.io.ByteArrayInputStream;
import java.util.Arrays;

/** The guide file reader: times, the window, matching of ids and the cap. */
public class XmltvGuideTest {

    private static final long T = 1795786200000L; // 2026-11-27 13:30:00 UTC

    private static XmltvGuide.Snapshot parse(String xml, long from, long to, long cap) throws Exception {
        return XmltvGuide.parse(new ByteArrayInputStream(xml.getBytes("UTF-8")), from, to, cap);
    }

    private static String read(XmltvGuide.Snapshot snapshot, String... ids) {
        StringBuilder out = new StringBuilder();
        snapshot.write(Arrays.asList(ids), out);
        return out.toString();
    }

    public void testTimes() {
        assertEquals("utc", Long.valueOf(T), Long.valueOf(XmltvGuide.parseTime("20261127133000 +0000")));
        assertEquals("no offset is utc", Long.valueOf(T), Long.valueOf(XmltvGuide.parseTime("20261127133000")));
        assertEquals("offset", Long.valueOf(1795804200000L), Long.valueOf(XmltvGuide.parseTime("20261127133000 -0500")));
        assertEquals("no seconds", Long.valueOf(T), Long.valueOf(XmltvGuide.parseTime("202611271330 +0000")));
        assertEquals("junk", Long.valueOf(Long.MIN_VALUE), Long.valueOf(XmltvGuide.parseTime("soon")));
    }

    public void testKeepsOnlyTheWindowAndMatchesIdsAnyCase() throws Exception {
        String xml = "<?xml version=\"1.0\"?><!DOCTYPE tv SYSTEM \"xmltv.dtd\"><tv>"
            + "<channel id=\"ESPN.us\"><display-name>ESPN</display-name></channel>"
            + "<programme start=\"20261127120000 +0000\" stop=\"20261127133000 +0000\" channel=\"ESPN.us\"><title>Old &amp; gone</title></programme>"
            + "<programme start=\"20261127133000 +0000\" stop=\"20261127143000 +0000\" channel=\"ESPN.us\"><title lang=\"en\">Live \"game\"</title><desc>A long match</desc></programme>"
            + "<programme start=\"20261128133000 +0000\" stop=\"20261128143000 +0000\" channel=\"ESPN.us\"><title>Tomorrow</title></programme>"
            + "</tv>";
        XmltvGuide.Snapshot snapshot = parse(xml, T + 1000, T + 6 * 3_600_000L, 1 << 20);
        assertEquals("one programme kept", Integer.valueOf(1), Integer.valueOf(snapshot.programmes));
        assertTrue("id matches in any case", snapshot.has("espn.US"));
        String json = read(snapshot, "espn.US", "missing");
        assertEquals("json", "\"espn.US\":[[1795786200,1795789800,\"Live \\\"game\\\"\",\"A long match\"]]", json);
    }

    public void testTypicalEndAndShortGuideRule() throws Exception {
        // Three channels end at 14:30, one runs on to the next day: the typical end is 14:30, not the long one.
        StringBuilder xml = new StringBuilder("<tv>");
        for (String c : new String[] {"a", "b", "c"}) {
            xml.append("<programme start=\"20261127133000 +0000\" stop=\"20261127143000 +0000\" channel=\"").append(c).append("\"><title>S</title></programme>");
        }
        xml.append("<programme start=\"20261127133000 +0000\" stop=\"20261128133000 +0000\" channel=\"d\"><title>Long</title></programme></tv>");
        XmltvGuide.Snapshot snapshot = parse(xml.toString(), T - 3_600_000L, T + 30 * 3_600_000L, 1 << 20);
        assertEquals("typical end", Long.valueOf(1795789800000L), Long.valueOf(snapshot.typicalEndMs()));
        long builtAt = snapshot.builtAtMs;
        long farFuture = builtAt + 40L * 24 * 3_600_000L;
        assertTrue("ended long ago counts as short", XmltvGuideStore.runsShort(snapshot, farFuture, 0));
        assertTrue("but not before the next check time", !XmltvGuideStore.runsShort(snapshot, farFuture, farFuture + 1));
        assertTrue("not when it was just built", !XmltvGuideStore.runsShort(snapshot, builtAt + 1000, 0));
        assertTrue("an unknown end is never short", !XmltvGuideStore.runsShort(null, farFuture, 0));
        snapshot.truncated = true;
        assertTrue("a copy cut by the size cap is not re-downloaded", !XmltvGuideStore.runsShort(snapshot, farFuture, 0));
        snapshot.truncated = false;
        // Saved and read back, the end is kept.
        java.io.ByteArrayOutputStream saved = new java.io.ByteArrayOutputStream();
        snapshot.saveTo(saved);
        XmltvGuide.Snapshot again = XmltvGuide.Snapshot.loadFrom(new ByteArrayInputStream(saved.toByteArray()));
        assertEquals("end survives a save", Long.valueOf(1795789800000L), Long.valueOf(again.typicalEndMs()));
    }

    public void testOnlyNearProgrammesKeepTheirDescription() throws Exception {
        String xml = "<tv>"
            + "<programme start=\"20261127133000 +0000\" stop=\"20261127143000 +0000\" channel=\"a\"><title>Now</title><desc>Near text</desc></programme>"
            + "<programme start=\"20261127233000 +0000\" stop=\"20261128003000 +0000\" channel=\"a\"><title>Late</title><desc>Far text</desc></programme></tv>";
        XmltvGuide.Snapshot snapshot = parse(xml, T, T + 24 * 3_600_000L, 1 << 20);
        String json = read(snapshot, "a");
        assertTrue("near keeps its description: " + json, json.contains("Near text"));
        assertTrue("far keeps the title only: " + json, json.contains("\"Late\"") && !json.contains("Far text"));
    }

    public void testCapMarksTruncated() throws Exception {
        StringBuilder xml = new StringBuilder("<tv>");
        for (int i = 0; i < 50; i++) {
            xml.append("<programme start=\"20261127133000 +0000\" stop=\"20261127143000 +0000\" channel=\"c").append(i).append("\"><title>Show</title></programme>");
        }
        xml.append("</tv>");
        try {
            XmltvGuide.Snapshot snapshot = parse(xml.toString(), T, T + 3_600_000L, 200);
            assertTrue("truncated", snapshot.truncated);
            assertTrue("kept some", snapshot.programmes > 0 && snapshot.programmes < 50);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public void testNotXmlIsAnError() {
        boolean failed = false;
        try {
            parse("this is not xml", T, T + 1, 1000);
        } catch (Exception e) {
            failed = true;
        }
        assertTrue("fails", failed);
    }

    public void testMatchesAChannelByName() throws Exception {
        String xml = "<tv><channel id=\"GoTraveler.us\"><display-name>Go Traveler HD</display-name></channel>"
            + "<programme start=\"20261127133000 +0000\" stop=\"20261127143000 +0000\" channel=\"GoTraveler.us\"><title>Trip</title></programme></tv>";
        XmltvGuide.Snapshot snapshot = parse(xml, T, T + 3_600_000L, 1 << 20);
        StringBuilder out = new StringBuilder();
        snapshot.writeByName(Arrays.asList("USA Go Traveler", "USA Other", "[US] Go Traveler (HD)"), out);
        assertEquals("by name", "\"USA Go Traveler\":[[1795786200,1795789800,\"Trip\",\"\"]],\"[US] Go Traveler (HD)\":[[1795786200,1795789800,\"Trip\",\"\"]]", out.toString());
        assertEquals("normalised", "gotraveler", XmltvGuide.normName("USA | Go Traveler HD"));
    }

    public void testASavedCopyReadsBackTheSame() throws Exception {
        String xml = "<?xml version=\"1.0\"?><tv>"
            + "<channel id=\"ESPN.us\"><display-name>ESPN HD</display-name></channel>"
            + "<programme start=\"20261127133000 +0000\" stop=\"20261127143000 +0000\" channel=\"ESPN.us\"><title>Live game</title><desc>A match</desc></programme>"
            + "</tv>";
        XmltvGuide.Snapshot original = parse(xml, T - 1000, T + 6 * 3_600_000L, 1 << 20);
        java.io.ByteArrayOutputStream saved = new java.io.ByteArrayOutputStream();
        original.saveTo(saved);
        XmltvGuide.Snapshot copy = XmltvGuide.Snapshot.loadFrom(new ByteArrayInputStream(saved.toByteArray()));
        assertEquals("same programmes", read(original, "espn.us"), read(copy, "espn.us"));
        assertEquals("same count", Integer.valueOf(original.programmes), Integer.valueOf(copy.programmes));
        StringBuilder byName = new StringBuilder();
        copy.writeByName(Arrays.asList("ESPN HD"), byName);
        assertTrue("names still match", byName.toString().contains("Live game"));
        boolean refused = false;
        try {
            XmltvGuide.Snapshot.loadFrom(new ByteArrayInputStream(new byte[] {0, 0, 0, 9}));
        } catch (java.io.IOException expected) {
            refused = true;
        }
        assertTrue("an unknown copy is refused", refused);
    }

    public void testHasNameMatchesAGuideChannelByDisplayName() throws Exception {
        String xml = "<tv><channel id=\"ESPN.us\"><display-name>ESPN</display-name></channel>"
            + "<programme start=\"20261127133000 +0000\" stop=\"20261127143000 +0000\" channel=\"ESPN.us\"><title>Game</title></programme>"
            + "<channel id=\"Empty.us\"><display-name>Empty Channel</display-name></channel></tv>";
        XmltvGuide.Snapshot snapshot = parse(xml, T, T + 3_600_000L, 1 << 20);
        assertTrue("by name", snapshot.hasName("ESPN"));
        assertTrue("a guide channel with no kept programme does not count", !snapshot.hasName("Empty Channel"));
        assertTrue("unknown", !snapshot.hasName("Some Other Channel"));
    }
}
