import AVFoundation
import WebKit
import XCTest
@testable import StreamBros

/// Plays real films and episodes of the test account the way the page starts them (window.__tvOpenNative), with the real page.
/// Needs PROVIDER_LINKS (a file with one "kind ending link" per line, made on the build machine); skipped without it.
/// The log is public: only kinds, times and error codes are printed.
final class ProviderTests: XCTestCase {
    private func spin(_ seconds: Double, until ok: () -> Bool) -> Bool {
        let limit = Date().addingTimeInterval(seconds)
        while !ok() { if Date() > limit { return false }; RunLoop.current.run(until: Date().addingTimeInterval(0.1)) }
        return true
    }
    private func say(_ s: String) { print("PROVIDER \(s)") }

    func testRealFilmsPlay() throws {
        let path = ProcessInfo.processInfo.environment["PROVIDER_LINKS"] ?? ""
        try XCTSkipIf(path.isEmpty, "no provider links")
        let jobs = try String(contentsOfFile: path, encoding: .utf8).split(separator: "\n").map { $0.split(separator: " ", maxSplits: 2).map(String.init) }
        func find(_ v: UIView) -> WebContainer? { (v as? WebContainer) ?? v.subviews.lazy.compactMap(find).first }
        var web: WKWebView?
        _ = spin(120) {
            web = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.flatMap { $0.windows }.lazy.compactMap(find).first?.web
            return web != nil
        }
        let page = try XCTUnwrap(web)
        var hook = ""
        XCTAssertTrue(spin(240) { page.evaluateJavaScript("typeof window.__tvOpenNative") { r, _ in hook = r as? String ?? "" }; return hook == "function" }, "page hook")
        say("page ready")
        // a simulator that has just started is busy for a while and would blur the times
        let warm = Date(); _ = spin(45) { false }
        say("warm-up of 45 s took \(Int(Date().timeIntervalSince(warm))) s")
        var good = 0
        for (n, job) in jobs.enumerated() {
            let tag = "[\(n) \(job[0]) \(job[1])]", start = Date()
            func t() -> String { String(format: "%.1fs", Date().timeIntervalSince(start)) }
            let quoted = String(decoding: try JSONSerialization.data(withJSONObject: [job[2]]), as: UTF8.self).dropFirst().dropLast()
            var taken = "?"
            page.evaluateJavaScript("String(window.__tvOpenNative(\(quoted), 'Test'))") { r, e in taken = r as? String ?? "error \(String(describing: (e as NSError?)?.code))" }
            guard spin(30, until: { Player.shared.controller != nil }) else { say("\(tag) FAIL player did not open, page said \(taken)"); continue }
            let out = AVPlayerItemVideoOutput(pixelBufferAttributes: nil)
            var item: AVPlayerItem?, alert: String?, ready = "", first = ""
            let played = spin(90) {
                let p = Player.shared.player
                if let i = p?.currentItem, i !== item { item = i; i.add(out); say("\(tag) item after \(t())") }
                if ready.isEmpty, item?.status == .readyToPlay { ready = t() }
                if first.isEmpty, let i = item, out.copyPixelBuffer(forItemTime: i.currentTime(), itemTimeForDisplay: nil) != nil { first = t() }
                if let a = topController() as? UIAlertController { alert = a.message; return true }
                return !first.isEmpty && (item?.currentTime().seconds ?? 0) > 12
            }
            let secs = item?.currentTime().seconds ?? -1
            let ok = played && alert == nil
            say("\(tag) \(ok ? "PASS" : "FAIL") ready \(ready) first picture \(first) at \(String(format: "%.1f", secs)) s after \(t()); message: \(alert ?? "none"); item \(Streams.reason(item)); waiting: \(Player.shared.player?.reasonForWaitingToPlay?.rawValue ?? "-")")
            if ok {
                good += 1
                // a jump to the middle
                let mid = (item?.duration.seconds ?? 0) / 2, s = Date()
                if mid.isFinite, mid > 60 {
                    Player.shared.player?.seek(to: CMTime(seconds: mid, preferredTimescale: 600))
                    let jumped = spin(60) { (item?.currentTime().seconds ?? 0) > mid + 3 && Player.shared.player?.timeControlStatus == .playing }
                    // (3 s of it are playing time)
                    say("\(tag) jump to the middle: \(jumped ? "ok" : "FAIL") \(String(format: "%.1fs", Date().timeIntervalSince(s)))")
                }
            }
            if alert != nil { topController()?.dismiss(animated: false); _ = spin(1) { false } }
            Player.shared.controller?.presentingViewController?.dismiss(animated: false)
            say("\(tag) closed: \(spin(10) { Player.shared.controller == nil })")
            _ = spin(2) { false }
        }
        say("RESULT \(good) of \(jobs.count)")
        XCTAssertEqual(good, jobs.count)
    }
}
