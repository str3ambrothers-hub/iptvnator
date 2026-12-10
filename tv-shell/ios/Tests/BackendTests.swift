import XCTest
@testable import StreamBros

final class BackendTests: XCTestCase {
    func testNormalizeStripsApiEndpointAndSlashes() {
        XCTAssertEqual(Backend.normalizeXtreamBase("http://example.test:8080/player_api.php"), "http://example.test:8080")
        XCTAssertEqual(Backend.normalizeXtreamBase("https://example.test/sub/"), "https://example.test/sub")
        XCTAssertEqual(Backend.normalizeXtreamBase(" http://example.test/get.php?x=1 "), "http://example.test")
    }

    func testNormalizeRejectsBadUrls() {
        XCTAssertNil(Backend.normalizeXtreamBase("ftp://example.test"))
        XCTAssertNil(Backend.normalizeXtreamBase("http://user:pw@example.test"))
        XCTAssertNil(Backend.normalizeXtreamBase("not a url"))
    }

    func testWrapKeepsProviderJsonVerbatim() {
        let r = Backend.wrap(action: "get_live_categories", body: Data("\u{FEFF} [{\"a\":1}] ".utf8))
        XCTAssertEqual(String(decoding: r.body, as: UTF8.self), "{\"action\":\"get_live_categories\",\"payload\":[{\"a\":1}]}")
    }

    func testWrapQuotesNonJson() {
        let r = Backend.wrap(action: nil, body: Data("hello".utf8))
        XCTAssertEqual(String(decoding: r.body, as: UTF8.self), "{\"action\":null,\"payload\":\"hello\"}")
    }

    func testQueryEncoding() {
        XCTAssertEqual(withQuery("http://x/p", [("a", "b c"), ("d", "é&")]), "http://x/p?a=b%20c&d=%C3%A9%26")
    }

    func testRequestParse() {
        let raw = "POST /api/provider-targets?x=1&y= HTTP/1.1\r\nHost: a\r\nContent-Length: 2\r\n\r\n{}"
        let req = LocalServer.parse(Data(raw.utf8))
        XCTAssertEqual(req?.method, "POST")
        XCTAssertEqual(req?.path, "/api/provider-targets")
        XCTAssertEqual(req?.query, ["x": "1"])
        XCTAssertEqual(req?.body, Data("{}".utf8))
        XCTAssertNil(LocalServer.parse(Data("GET / HTTP/1.1\r\nContent-Length: 5\r\n\r\nab".utf8)))
    }

    func testSiteInjection() {
        let html = "<head><base href=\"/x/\"><meta name=\"viewport\" content=\"a\"><script src=\"assets/app-config.js\"></script></head>"
        let out = Site.inject(html)
        XCTAssertTrue(out.contains("<base href=\"/\">"))
        XCTAssertTrue(out.contains("device-width"))
        XCTAssertTrue(out.range(of: "tvshell/tv.js")!.lowerBound < out.range(of: "assets/app-config.js")!.lowerBound)
    }
}
