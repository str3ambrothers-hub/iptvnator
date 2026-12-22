import AVFoundation
import WebKit
import XCTest
@testable import StreamBros

/// Plays made-up test films and a made-up channel through the same bridge messages the page sends.
/// Needs the test media server (Tests/media-server.py); skipped without it.
final class MediaTests: XCTestCase {
    private var base = ""

    override func setUpWithError() throws {
        base = ProcessInfo.processInfo.environment["MEDIA_BASE"] ?? ""
        try XCTSkipIf(base.isEmpty, "no test media server")
        continueAfterFailure = false
    }

    /// A failed test must not leave its player over the page.
    override func tearDown() {
        Player.shared.controller?.presentingViewController?.dismiss(animated: false)
        RunLoop.current.run(until: Date().addingTimeInterval(1))
        Player.shared.stopBackground()
    }

    private func wait(_ seconds: Double, _ what: String, until ok: () -> Bool) {
        let limit = Date().addingTimeInterval(seconds)
        while !ok() {
            if Date() > limit {
                let p = Player.shared.player ?? container()?.preview.player, i = p?.currentItem
                XCTFail("timed out: \(what) [player \(p == nil ? "none" : String(p!.timeControlStatus.rawValue)), waiting \(p?.reasonForWaitingToPlay?.rawValue ?? "-"), item status \(i?.status.rawValue ?? -1), at \(i?.currentTime().seconds ?? -1), loaded \(i?.loadedTimeRanges.count ?? -1), requests \(i?.accessLog()?.events.last?.numberOfMediaRequests ?? -1), \(Streams.reason(i))]")
                return
            }
            RunLoop.current.run(until: Date().addingTimeInterval(0.1))
        }
    }

    private func container() -> WebContainer? {
        func find(_ v: UIView) -> WebContainer? { (v as? WebContainer) ?? v.subviews.lazy.compactMap(find).first }
        let windows = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.flatMap { $0.windows }
        return windows.lazy.compactMap(find).first
    }

    private func send(_ message: [Any]) throws {
        wait(90, "web view") { self.container() != nil }
        let web = try XCTUnwrap(container()).web
        let json = String(decoding: try JSONSerialization.data(withJSONObject: message), as: UTF8.self)
        let quoted = String(decoding: try JSONSerialization.data(withJSONObject: [json]), as: UTF8.self).dropFirst().dropLast()
        var posted = false
        wait(90, "bridge") {
            web.evaluateJavaScript("typeof window.TvShell") { r, _ in
                if !posted, r as? String == "object" { posted = true; web.evaluateJavaScript("window.TvShell.postMessage(\(quoted))", completionHandler: nil) }
            }
            return posted
        }
    }

    /// Time runs, and real pictures come out of the decoder.
    private func assertPlays(_ player: AVPlayer, from: Double, _ name: String) {
        let out = AVPlayerItemVideoOutput(pixelBufferAttributes: nil)
        wait(60, "\(name): item") { player.currentItem != nil }
        player.currentItem?.add(out)
        wait(90, "\(name): running past \(from + 3) s, error \(Streams.reason(player.currentItem))") {
            player.currentTime().seconds > from + 3
        }
        var got = false
        wait(20, "\(name): a picture") {
            if out.copyPixelBuffer(forItemTime: player.currentTime(), itemTimeForDisplay: nil) != nil { got = true }
            return got
        }
        player.currentItem?.remove(out)
    }

    private func playFilm(_ file: String, resume: Double = 0, sound wantSound: Bool = true) throws {
        try send(["onSilentPlayback", base + "/movie/u/p/" + file, "Test", resume, ""])
        wait(30, "\(file): player opened") { Player.shared.controller != nil }
        let player = try XCTUnwrap(Player.shared.player)
        assertPlays(player, from: resume, file)
        let sound = player.currentItem?.tracks.filter { $0.assetTrack?.mediaType == .audio }.count ?? 0
        print("MEDIATEST \(file): plays, resume \(resume), sound tracks \(sound), length \(player.currentItem?.duration.seconds ?? 0)")
        if resume > 0 { XCTAssertLessThan(abs(player.currentTime().seconds - resume), 20, "\(file): begins at the resume point") }
        XCTAssertEqual(sound, wantSound ? 1 : 0, "\(file): sound tracks")
        // a jump by the viewer
        var landed = false
        player.seek(to: CMTime(seconds: 45, preferredTimescale: 600)) { _ in landed = true }
        wait(60, "\(file): jump") { landed }
        assertPlays(player, from: 45, file + " after a jump")
        XCTAssertEqual(player.currentItem?.duration.seconds ?? 0, 60, accuracy: 1)
        Player.shared.controller?.presentingViewController?.dismiss(animated: false)
        wait(20, "\(file): closed") { Player.shared.controller == nil }
        print("MEDIATEST \(file): PASS")
    }

    func testMkvH264Ac3() throws { try playFilm("h264_ac3.mkv") }
    func testMkvH265Eac3() throws { try playFilm("h265_eac3.mkv") }
    func testMkvH264AacResumes() throws { try playFilm("h264_aac.mkv", resume: 30) }
    func testMkvOpenGop() throws { try playFilm("opengop_ac3.mkv") }
    func testMkvFlac() throws { try playFilm("flac.mkv") }
    // sound that is turned into AC-3 on the phone
    func testMkvMp3HasSound() throws { try playFilm("mp3only.mkv") }
    func testMkvTrueHdHasSound() throws { try playFilm("truehd.mkv") }
    func testMkvOpusHasSound() throws { try playFilm("opus.mkv", resume: 20) }
    func testMkvWithUnknownSoundPlaysSilently() throws { try playFilm("wma.mkv", sound: false) }
    func testMkvDtsHasSound() throws { try playFilm("dtsonly.mkv") }
    func testMp4StillPlays() throws { try playFilm("plain.mp4") }

    func testLiveChannelInTheCornerThenFullScreen() throws {
        // The page may hand over the raw .ts address; only the .m3u8 form of it exists for Apple's player.
        let link = base + "/live/u/p/1.ts"
        try send(["previewStart", link, 10, 120, 300, 170, Double(try XCTUnwrap(container()).web.bounds.width)])
        let preview = try XCTUnwrap(container()).preview
        wait(30, "corner picture") { preview.player != nil }
        assertPlays(try XCTUnwrap(preview.player), from: 0, "live corner")
        XCTAssertFalse(preview.picture.isHidden)
        print("MEDIATEST live corner: PASS")
        try send(["previewStop"])
        wait(10, "corner closed") { preview.player == nil }
        try send(["onSilentPlayback", link, "Test", 0, ""])
        wait(30, "live full screen") { Player.shared.controller != nil }
        let player = try XCTUnwrap(Player.shared.player)
        assertPlays(player, from: player.currentTime().seconds.isFinite ? max(0, player.currentTime().seconds) : 0, "live full screen")
        Player.shared.controller?.presentingViewController?.dismiss(animated: false)
        wait(20, "live closed") { Player.shared.controller == nil }
        print("MEDIATEST live full screen: PASS")
    }

    /// Closing the player while it plays on a TV (pretended here): it goes on, the bar shows, another film can be chosen.
    func testCastGoesOnWhileBrowsing() throws {
        let real = Player.shared.onTV
        Player.shared.onTV = { _ in true }
        defer { Player.shared.onTV = real }
        try send(["onSilentPlayback", base + "/movie/u/p/h264_ac3.mkv", "First film", 0, ""])
        wait(30, "player opened") { Player.shared.controller != nil }
        let player = try XCTUnwrap(Player.shared.player)
        assertPlays(player, from: 0, "cast film")
        Player.shared.controller?.presentingViewController?.dismiss(animated: false)
        wait(20, "closed") { Player.shared.controller == nil }
        let bar = try XCTUnwrap(container()).bar
        XCTAssertTrue(Player.shared.inBackground)
        XCTAssertFalse(bar.isHidden)
        let at = player.currentTime().seconds
        wait(30, "goes on behind the page") { player.currentTime().seconds > at + 3 && player.timeControlStatus == .playing }
        XCTAssertEqual(container()?.bar.bounds.height, CastBar.height)
        // a channel in the guide does not disturb the TV
        try send(["previewStart", base + "/live/u/p/1.ts", 10, 120, 300, 170, 390])
        let preview = try XCTUnwrap(container()).preview
        wait(20, "note in the corner") { !preview.picture.isHidden }
        XCTAssertNil(preview.player)
        XCTAssertTrue(Player.shared.inBackground)
        // another film takes over the same player
        let firstItem = player.currentItem
        try send(["onSilentPlayback", base + "/movie/u/p/h264_aac.mkv", "Second film", 20, ""])
        wait(30, "player opened again") { Player.shared.controller != nil }
        XCTAssertTrue(Player.shared.player === player)
        wait(60, "second film loaded") { player.currentItem != nil && player.currentItem !== firstItem }
        assertPlays(player, from: 20, "second cast film")
        Player.shared.controller?.presentingViewController?.dismiss(animated: false)
        wait(20, "closed again") { Player.shared.controller == nil && Player.shared.inBackground }
        Player.shared.stopBackground()
        XCTAssertNil(Player.shared.player)
        XCTAssertTrue(bar.isHidden)
        print("MEDIATEST cast while browsing: PASS")
    }

    func testLiveAddresses() {
        XCTAssertEqual(Streams.playable("http://a.test/live/u/p/1.ts")?.absoluteString, "http://a.test/live/u/p/1.m3u8")
        XCTAssertEqual(Streams.playable("http://a.test/live/u/p/1.m3u8")?.absoluteString, "http://a.test/live/u/p/1.m3u8")
        XCTAssertEqual(Streams.playable("http://a.test/movie/u/p/1.mp4")?.absoluteString, "http://a.test/movie/u/p/1.mp4")
        XCTAssertFalse(Streams.isLive("http://a.test/series/u/p/1.mkv"))
    }
}
