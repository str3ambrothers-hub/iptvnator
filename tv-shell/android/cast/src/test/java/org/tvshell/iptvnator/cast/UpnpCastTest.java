package org.tvshell.iptvnator.cast;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Casting to a fake TV (a tiny UPnP media renderer on this machine). */
public class UpnpCastTest {

    private static final String DESCRIPTION = "<?xml version=\"1.0\"?><root xmlns=\"urn:schemas-upnp-org:device-1-0\">"
        + "<device><deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>"
        + "<friendlyName>[TV] Living Room &amp; Den</friendlyName><UDN>uuid:fake-1234</UDN>"
        + "<serviceList>"
        + "<service><serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType><controlURL>/rc</controlURL></service>"
        + "<service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType><controlURL>/avt/control</controlURL></service>"
        + "</serviceList></device></root>";

    private static final class FakeTv {
        final HttpServer server;
        final List<String> actions = new ArrayList<String>();
        final List<String> bodies = new ArrayList<String>();
        volatile int answer = 200;

        FakeTv() throws Exception {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/desc.xml", ex -> {
                byte[] out = DESCRIPTION.getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            server.createContext("/avt/control", ex -> {
                InputStream in = ex.getRequestBody();
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                byte[] buf = new byte[2048];
                int n;
                while ((n = in.read(buf)) > 0) body.write(buf, 0, n);
                synchronized (actions) {
                    actions.add(ex.getRequestHeaders().getFirst("SOAPACTION"));
                    bodies.add(body.toString("UTF-8"));
                }
                byte[] out = (answer == 200 ? "<ok/>" : "<e><errorDescription>Illegal MIME-type</errorDescription></e>").getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(answer, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            server.start();
        }

        String location() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/desc.xml";
        }

        void stop() {
            server.stop(0);
        }
    }

    public void testSearchAnswersAreRecognised() {
        String answer = "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nLOCATION: http://192.168.2.40:9197/dmr\r\n"
            + "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\nUSN: uuid:x\r\n\r\n";
        CastTestMain.assertEquals("location", "http://192.168.2.40:9197/dmr", UpnpCast.locationOf(answer));
        CastTestMain.assertTrue("a router answer is ignored",
            UpnpCast.locationOf(answer.replace("MediaRenderer", "InternetGatewayDevice")) == null);
        CastTestMain.assertTrue("a notify is ignored", UpnpCast.locationOf("NOTIFY * HTTP/1.1\r\nLOCATION: http://x/\r\n\r\n") == null);
        CastTestMain.assertEquals("a general answer still gives its address", "http://192.168.2.40:9197/dmr",
            UpnpCast.anyLocationOf(answer.replace("MediaRenderer", "InternetGatewayDevice")));
        CastTestMain.assertTrue("a general search asks for every device", UpnpCast.searchRequest("ssdp:all").contains("ST: ssdp:all"));
        CastTestMain.assertTrue("the search asks for media renderers", UpnpCast.searchRequest().contains("ST: " + UpnpCast.SEARCH_TARGET));
    }

    public void testFindsTheTransportAndTheName() throws Exception {
        FakeTv tv = new FakeTv();
        try {
            UpnpCast.Renderer renderer = UpnpCast.describe(tv.location());
            CastTestMain.assertTrue("found", renderer != null);
            CastTestMain.assertEquals("name is unescaped", "[TV] Living Room & Den", renderer.name);
            CastTestMain.assertEquals("id", "uuid:fake-1234", renderer.udn);
            CastTestMain.assertTrue("control url points at the AVTransport service", renderer.controlUrl.endsWith("/avt/control"));
        } finally {
            tv.stop();
        }
    }

    public void testPlaySendsTheAddressThenPlays() throws Exception {
        FakeTv tv = new FakeTv();
        try {
            UpnpCast.Renderer renderer = UpnpCast.describe(tv.location());
            String url = "http://provider.test:8080/movie/user/pass/101.mkv?x=1&y=2";
            CastTestMain.assertTrue("accepted", UpnpCast.play(renderer, url, "Clay & Face") == null);
            synchronized (tv.actions) {
                CastTestMain.assertEquals("two calls", 2, tv.actions.size());
                CastTestMain.assertTrue("first sets the address", tv.actions.get(0).contains("#SetAVTransportURI"));
                CastTestMain.assertTrue("then plays", tv.actions.get(1).contains("#Play"));
                String body = tv.bodies.get(0);
                CastTestMain.assertTrue("the address is escaped inside the request", body.contains("101.mkv?x=1&amp;y=2"));
                CastTestMain.assertTrue("the picture type is given for an mkv", body.contains("video/x-matroska"));
                CastTestMain.assertTrue("the title is escaped twice (inside the metadata)", body.contains("Clay &amp;amp; Face"));
            }
        } finally {
            tv.stop();
        }
    }

    public void testATvThatRefusesGivesAReason() throws Exception {
        FakeTv tv = new FakeTv();
        try {
            UpnpCast.Renderer renderer = UpnpCast.describe(tv.location());
            tv.answer = 500;
            CastTestMain.assertEquals("reason", "Illegal MIME-type (sent a live .ts link)", UpnpCast.play(renderer, "http://x.test/a.ts", "A"));
            synchronized (tv.actions) {
                CastTestMain.assertEquals("it tries three descriptions and does not press play after a refusal", 3, tv.actions.size());
            }
        } finally {
            tv.stop();
        }
    }

    public void testPauseAndStop() throws Exception {
        FakeTv tv = new FakeTv();
        try {
            UpnpCast.Renderer renderer = UpnpCast.describe(tv.location());
            CastTestMain.assertTrue("pause", UpnpCast.pause(renderer) == null);
            CastTestMain.assertTrue("stop", UpnpCast.stop(renderer) == null);
            synchronized (tv.actions) {
                CastTestMain.assertTrue("pause sent", tv.actions.get(0).contains("#Pause"));
                CastTestMain.assertTrue("stop sent", tv.actions.get(1).contains("#Stop"));
            }
        } finally {
            tv.stop();
        }
    }

    public void testGuessesThePictureType() {
        CastTestMain.assertEquals("mkv", "video/x-matroska", UpnpCast.mimeFor("http://a/b/1.MKV"));
        CastTestMain.assertEquals("mp4 with query", "video/mp4", UpnpCast.mimeFor("http://a/1.mp4?token=1"));
        CastTestMain.assertEquals("live ts", "video/mpeg", UpnpCast.mimeFor("http://a/live/u/p/55.ts"));
        CastTestMain.assertEquals("hls", "application/vnd.apple.mpegurl", UpnpCast.mimeFor("http://a/live/u/p/55.m3u8"));
    }

    public void testReadsThePositionTheTvReports() {
        CastTestMain.assertEquals("hms", 3723000L, UpnpCast.parseTime("1:02:03"));
        CastTestMain.assertEquals("fraction", 90500L, UpnpCast.parseTime("0:01:30.500"));
        CastTestMain.assertEquals("plus sign", 5000L, UpnpCast.parseTime("+0:00:05"));
        CastTestMain.assertEquals("not a time", -1L, UpnpCast.parseTime("NOT_IMPLEMENTED"));
        CastTestMain.assertEquals("none", -1L, UpnpCast.parseTime(null));
    }
}
