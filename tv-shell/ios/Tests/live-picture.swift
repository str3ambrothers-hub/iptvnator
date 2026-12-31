// Plays live channels of the test account with Apple's own player and looks whether a picture comes along.
// The log is public: only counts, formats, sizes and error codes. Never names, ids, addresses or the login.
import AVFoundation
import Foundation

setvbuf(stdout, nil, _IOLBF, 0)
let env = ProcessInfo.processInfo.environment
let user = env["TEST_USER"]!.trimmingCharacters(in: .whitespacesAndNewlines), pass = env["TEST_PASS"]!.trimmingCharacters(in: .whitespacesAndNewlines)
let src = try! String(contentsOfFile: "libs/shared/interfaces/src/lib/xtream-server-failover.ts", encoding: .utf8)
let base = String(src[src.range(of: "STREAMBROS_MAIN_SERVER = '[^']+'", options: .regularExpression)!].split(separator: "'")[1])
let agent = "VLC/3.0.20 LibVLC/3.0.20"
func e(_ s: String) -> String { s.addingPercentEncoding(withAllowedCharacters: .alphanumerics)! }
func get(_ u: String) -> Data? {
    var r = URLRequest(url: URL(string: u)!); r.timeoutInterval = 60; r.setValue(agent, forHTTPHeaderField: "User-Agent")
    var out: Data?; let w = DispatchSemaphore(value: 0)
    URLSession.shared.dataTask(with: r) { d, _, _ in out = d; w.signal() }.resume(); w.wait(); return out
}
func list(_ a: String) -> [[String: Any]] { (get("\(base)/player_api.php?username=\(e(user))&password=\(e(pass))&action=\(a)").flatMap { try? JSONSerialization.jsonObject(with: $0) } as? [[String: Any]]) ?? [] }
struct Seeded: RandomNumberGenerator { var s: UInt64; mutating func next() -> UInt64 { s = s &* 6364136223846793005 &+ 1442695040888963407; return s ^ (s >> 29) } }
var dice = Seeded(s: 83)
let names = Dictionary(list("get_live_categories").map { ("\($0["category_id"] ?? "")", "\($0["category_name"] ?? "")") }, uniquingKeysWith: { a, _ in a })
func has(_ s: String, _ p: String) -> Bool { s.range(of: p, options: [.regularExpression, .caseInsensitive]) != nil }
let all = list("get_live_streams").filter { has(names["\($0["category_id"] ?? "")"] ?? "", "\\b(US|USA|CA|CAN|CANADA|UK|EN|ENGLISH)\\b") && !"\($0["name"] ?? "")".contains("#") }
let high = all.filter { has("\($0["name"] ?? "")", "4K|UHD|HEVC|H ?265|3840") }, plain = all.filter { !has("\($0["name"] ?? "")", "4K|UHD|HEVC|H ?265|3840") }
print("macOS \(ProcessInfo.processInfo.operatingSystemVersionString), channels \(all.count), of them with 4K, UHD or HEVC in the name \(high.count)")
func fourcc(_ d: CMFormatDescription) -> String { let c = CMFormatDescriptionGetMediaSubType(d); return String(bytes: [24, 16, 8, 0].map { UInt8(c >> $0 & 255) }, encoding: .ascii) ?? "?" }
var sum: [String: Int] = [:]
func look(_ kind: String, _ c: [String: Any]) {
    let u = URL(string: "\(base)/live/\(e(user))/\(e(pass))/\(c["stream_id"] ?? "").m3u8")!
    let i = AVPlayerItem(asset: AVURLAsset(url: u, options: ["AVURLAssetHTTPUserAgentKey": agent])), p = AVPlayer(playerItem: i); p.volume = 0
    let o = AVPlayerItemVideoOutput(pixelBufferAttributes: nil); i.add(o); p.play()
    var frames = 0, first = 0.0; let t0 = Date(); var played = 0.0
    while Date().timeIntervalSince(t0) < 35 {
        RunLoop.main.run(until: Date().addingTimeInterval(0.05))
        let t = i.currentTime()
        if i.status == .failed { break }
        if p.timeControlStatus == .playing { if first == 0 { first = Date().timeIntervalSince(t0) }; played = Date().timeIntervalSince(t0) - first }
        if o.hasNewPixelBuffer(forItemTime: t), o.copyPixelBuffer(forItemTime: t, itemTimeForDisplay: nil) != nil { frames += 1 }
        if played > 7 { break }
    }
    let tracks = i.tracks.compactMap { x -> String? in guard let a = x.assetTrack else { return nil }; return a.mediaType.rawValue + ":" + (a.formatDescriptions as! [CMFormatDescription]).map(fourcc).joined(separator: "/") }.sorted()
    let err = (i.error as NSError?).map { "\($0.domain) \($0.code)" } ?? "", last = i.errorLog()?.events.last.map { "\($0.errorDomain) \($0.errorStatusCode)" } ?? ""
    let word = i.status == .failed ? "failed" : played < 2 ? "never ran" : frames > 5 ? "picture" : "SOUND ONLY"
    print("\(kind): \(word), frames \(frames), size \(Int(i.presentationSize.width))x\(Int(i.presentationSize.height)), tracks \(tracks), began after \(String(format: "%.1f", first)) s \(err) \(last)")
    sum["\(kind) \(word)", default: 0] += 1
    p.replaceCurrentItem(with: nil); RunLoop.main.run(until: Date().addingTimeInterval(2.5))
}
for c in plain.shuffled(using: &dice).prefix(22) { look("plain", c) }
for c in high.shuffled(using: &dice).prefix(14) { look("high", c) }
print("\nsum: \(sum.sorted { $0.key < $1.key }.map { "\($0.key) \($0.value)" })")
