import AVKit
import UIKit

/// Turns the page's stream addresses into something Apple's player can open, and its errors into plain text.
enum Streams {
    /// Live channels: Apple's player only takes HLS (.m3u8), not the raw .ts form of the same channel.
    static func playable(_ link: String) -> URL? {
        guard isLive(link), var comps = URLComponents(string: link) else { return URL(string: link) }
        var path = comps.percentEncodedPath
        if path.lowercased().hasSuffix(".ts") { path = String(path.dropLast(3)) + ".m3u8" }
        else if !path.lowercased().hasSuffix(".m3u8"), !(path as NSString).lastPathComponent.contains(".") { path += ".m3u8" }
        comps.percentEncodedPath = path
        return comps.url
    }

    static func isLive(_ link: String) -> Bool {
        guard let path = URLComponents(string: link)?.path.lowercased() else { return false }
        if path.contains("/movie/") || path.contains("/series/") { return false }
        return path.contains("/live/") || path.hasSuffix(".m3u8") || path.hasSuffix(".ts")
    }

    static func ending(_ link: String) -> String { ((URLComponents(string: link)?.path ?? "") as NSString).pathExtension.lowercased() }

    /// Same player name as the Android app's built-in player sends (some providers refuse unknown ones).
    static func item(_ url: URL) -> AVPlayerItem {
        AVPlayerItem(asset: AVURLAsset(url: url, options: [AVURLAssetHTTPUserAgentKey: "VLC/3.0.20 LibVLC/3.0.20"]))
    }

    /// Why an item failed, for a screenshot: codes only, never an address (it holds the login).
    static func reason(_ item: AVPlayerItem?) -> String {
        var parts: [String] = []
        if let e = item?.error as NSError? {
            parts.append("\(e.domain) \(e.code)")
            if let u = e.userInfo[NSUnderlyingErrorKey] as? NSError { parts.append("\(u.domain) \(u.code)") }
        }
        if let last = item?.errorLog()?.events.last { parts.append("\(last.errorDomain) \(last.errorStatusCode)") }
        return parts.isEmpty ? "no reason given" : parts.joined(separator: ", ")
    }
}

/// The small live picture on the Live TV page (same job as PreviewPlayer.java): drawn over the page at the rectangle the
/// page names. Tapping it, like tapping the channel again, goes full screen.
final class PreviewPlayer: NSObject {
    final class Picture: UIView {
        override class var layerClass: AnyClass { AVPlayerLayer.self }
        var playerLayer: AVPlayerLayer { layer as! AVPlayerLayer }
    }
    let picture = Picture()
    private let spinner = UIActivityIndicatorView(style: .medium)
    private weak var web: UIView?
    private weak var model: ShellModel?
    private(set) var player: AVPlayer?
    private var watch: NSKeyValueObservation?
    private var link = ""

    func attach(to parent: UIView, over web: UIView) {
        self.web = web
        picture.backgroundColor = .black
        picture.isHidden = true
        picture.playerLayer.videoGravity = .resizeAspect
        spinner.color = .white
        spinner.hidesWhenStopped = true
        picture.addSubview(spinner)
        picture.addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(tapped)))
        parent.addSubview(picture)
    }

    func start(_ link: String, rect: CGRect, pageWidth: Double, model: ShellModel) {
        guard let web = web, pageWidth >= 1, rect.width >= 8, let url = Streams.playable(link) else { return }
        stop()
        self.link = link
        self.model = model
        let scale = web.bounds.width / pageWidth
        picture.frame = CGRect(x: web.frame.minX + rect.minX * scale, y: web.frame.minY + rect.minY * scale,
                               width: rect.width * scale, height: rect.height * scale)
        spinner.center = CGPoint(x: picture.bounds.midX, y: picture.bounds.midY)
        spinner.startAnimating()
        let item = Streams.item(url)
        let p = AVPlayer(playerItem: item)
        p.allowsExternalPlayback = false
        watch = item.observe(\.status) { [weak self] item, _ in
            DispatchQueue.main.async {
                guard let self = self, self.player?.currentItem === item else { return }
                if item.status == .readyToPlay { self.spinner.stopAnimating(); NSLog("StreamBrosPlayer: preview ready") }
                if item.status == .failed {
                    let why = Streams.reason(item)
                    NSLog("StreamBrosPlayer: preview failed %@", why)
                    self.closeAndTellPage()
                    Toast.alert("This channel would not play. (\(why))")
                }
            }
        }
        picture.playerLayer.player = p
        picture.isHidden = false
        player = p
        p.play()
    }

    func stop() {
        watch = nil
        player?.pause()
        player?.replaceCurrentItem(with: nil)
        player = nil
        picture.playerLayer.player = nil
        picture.isHidden = true
        spinner.stopAnimating()
    }

    private func closeAndTellPage() {
        stop()
        model?.js("window.__tvShell && window.__tvShell.previewStop && window.__tvShell.previewStop()")
    }

    @objc private func tapped() {
        guard let model = model, player != nil else { return }
        let link = self.link
        closeAndTellPage()
        Player.shared.play(link, title: "", resume: 0, queued: [], model: model)
    }
}

/// Full-screen player (Apple's) with the behaviour of the Android built-in player: starts where the page says (resume),
/// plays the queued next episodes, reports the position to the page when it closes, then tells the page it closed.
final class Player: NSObject {
    static let shared = Player()
    private(set) var controller: PlayerController?
    private weak var model: ShellModel?
    private var queue: [String] = []
    private var current = ""
    private var mkv: MkvStream?
    private var watch: NSKeyValueObservation?
    private var endObserver: NSObjectProtocol?
    private var backgroundObserver: NSObjectProtocol?

    func play(_ link: String, title: String, resume: Double, queued: [String], model: ShellModel) {
        guard controller == nil else { return }
        self.model = model
        model.container?.preview.stop()
        queue = queued
        let c = PlayerController()
        c.player = AVPlayer()
        c.modalPresentationStyle = .fullScreen
        c.allowsPictureInPicturePlayback = false // needs the background audio permission; not set up yet
        c.onClose = { [weak self] in self?.closed() }
        controller = c
        model.js("window.__tvShell && window.__tvShell.setForeground && window.__tvShell.setForeground(false)")
        UIApplication.shared.isIdleTimerDisabled = true
        // Swiping the app away while a film runs must not lose the place.
        backgroundObserver = NotificationCenter.default.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main) { [weak self] _ in
            self?.reportPosition()
        }
        topController()?.present(c, animated: true)
        open(link, resume: resume)
    }

    private func open(_ link: String, resume: Double) {
        current = link
        let ending = Streams.ending(link)
        if let old = mkv { MkvHub.shared.remove(old); mkv = nil }
        if ending == "mkv", let url = URL(string: link) {
            let stream = MkvStream(url: url)
            mkv = stream
            stream.open { [weak self] problem in
                guard let self = self, self.mkv === stream else { return }
                if let p = problem { self.fail(p.message); return }
                MkvHub.shared.add(stream)
                // The pieces come from this phone, so an AirPlay TV could not fetch them (screen mirroring still works).
                self.controller?.player?.allowsExternalPlayback = false
                self.start(AVPlayerItem(url: stream.playlistUrl), link: link, resume: resume)
                if !stream.silentCodec.isEmpty { Toast.show("No sound: this film only has \(stream.silentCodec) sound, which the iPhone can't play yet.", seconds: 7) }
            }
            return
        }
        controller?.player?.allowsExternalPlayback = true
        if ending == "avi" || ending == "wmv" || ending == "flv" {
            fail("This video format (.\(ending)) can't be played on iPhone yet.")
            return
        }
        guard let url = Streams.playable(link) else { fail("This stream has no valid address."); return }
        start(Streams.item(url), link: link, resume: resume)
    }

    private func start(_ item: AVPlayerItem, link: String, resume: Double) {
        guard let player = controller?.player, current == link else { return }
        var ready = false
        watch = item.observe(\.status) { [weak self] item, _ in
            DispatchQueue.main.async {
                guard let self = self, self.controller?.player?.currentItem === item else { return }
                if item.status == .failed {
                    let why = Streams.reason(item)
                    NSLog("StreamBrosPlayer: failed %@", why)
                    self.fail(Streams.isLive(link) ? "This channel would not play. (\(why))" : "This video would not play. (\(why))")
                } else if item.status == .readyToPlay, !ready {
                    ready = true
                    NSLog("StreamBrosPlayer: ready")
                    if resume > 1 {
                        player.seek(to: CMTime(seconds: resume, preferredTimescale: 600)) { _ in player.play() }
                    } else {
                        player.play()
                    }
                }
            }
        }
        if let o = endObserver { NotificationCenter.default.removeObserver(o) }
        endObserver = NotificationCenter.default.addObserver(forName: .AVPlayerItemDidPlayToEndTime, object: item, queue: .main) { [weak self] _ in
            self?.finished()
        }
        player.replaceCurrentItem(with: item)
    }

    /// The film or episode ended: the next queued episode, otherwise back to the page.
    private func finished() {
        reportPosition()
        if queue.isEmpty { controller?.presentingViewController?.dismiss(animated: true) } else { open(queue.removeFirst(), resume: 0) }
    }

    private func fail(_ message: String) {
        guard let c = controller else { Toast.alert(message); return }
        let show: () -> Void = {
            let a = UIAlertController(title: "StreamBros", message: message, preferredStyle: .alert)
            a.addAction(UIAlertAction(title: "OK", style: .default) { _ in c.presentingViewController?.dismiss(animated: true) })
            c.present(a, animated: true)
        }
        // The player may still be sliding in.
        if c.isBeingPresented { DispatchQueue.main.asyncAfter(deadline: .now() + 0.7, execute: show) } else { show() }
    }

    private func reportPosition() {
        guard !Streams.isLive(current), let item = controller?.player?.currentItem, item.status == .readyToPlay else { return }
        let t = item.currentTime().seconds, d = item.duration.seconds
        guard t.isFinite, d.isFinite, d > 0,
              let data = try? JSONSerialization.data(withJSONObject: [current]), let list = String(data: data, encoding: .utf8) else { return }
        model?.js("window.__tvNativePosition && window.__tvNativePosition(\(list.dropFirst().dropLast()),\(t),\(d),\"\")")
    }

    private func closed() {
        reportPosition()
        watch = nil
        if let o = endObserver { NotificationCenter.default.removeObserver(o) }
        if let o = backgroundObserver { NotificationCenter.default.removeObserver(o) }
        endObserver = nil
        backgroundObserver = nil
        controller?.player?.pause()
        controller?.player?.replaceCurrentItem(with: nil)
        controller = nil
        if let old = mkv { MkvHub.shared.remove(old); mkv = nil }
        UIApplication.shared.isIdleTimerDisabled = false
        model?.js("window.__tvNativeClosed && window.__tvNativeClosed(0)")
        model?.js("window.__tvShell && window.__tvShell.setForeground && window.__tvShell.setForeground(true)")
    }
}

final class PlayerController: AVPlayerViewController {
    var onClose: (() -> Void)?
    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        if isBeingDismissed || presentingViewController == nil { let f = onClose; onClose = nil; f?() }
    }
}
