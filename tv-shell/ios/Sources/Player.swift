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
    private let note = UILabel()

    func attach(to parent: UIView, over web: UIView) {
        self.web = web
        picture.backgroundColor = .black
        picture.isHidden = true
        picture.playerLayer.videoGravity = .resizeAspect
        spinner.color = .white
        spinner.hidesWhenStopped = true
        picture.addSubview(spinner)
        note.text = "Tap to play this channel on the TV"
        note.textColor = .white
        note.font = .systemFont(ofSize: 13)
        note.numberOfLines = 0
        note.textAlignment = .center
        note.isHidden = true
        picture.addSubview(note)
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
        if Player.shared.inBackground {
            // The TV keeps what it is showing until the viewer decides (and many accounts allow one stream at a time).
            note.frame = picture.bounds.insetBy(dx: 12, dy: 8)
            note.isHidden = false
            picture.isHidden = false
            return
        }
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
        note.isHidden = true
        link = ""
        spinner.stopAnimating()
    }

    private func closeAndTellPage() {
        stop()
        model?.js("window.__tvShell && window.__tvShell.previewStop && window.__tvShell.previewStop()")
    }

    @objc private func tapped() {
        guard let model = model, !link.isEmpty else { return }
        let link = self.link
        closeAndTellPage()
        Player.shared.play(link, title: "", resume: 0, queued: [], model: model)
    }
}

/// Finds out where the provider sends a film from, without loading it.
final class Redirect: NSObject, URLSessionTaskDelegate {
    private var target: URL?

    static func follow(_ url: URL, done: @escaping (URL?) -> Void) {
        let me = Redirect()
        let c = URLSessionConfiguration.ephemeral
        c.timeoutIntervalForRequest = 15
        c.httpShouldSetCookies = false
        let session = URLSession(configuration: c, delegate: me, delegateQueue: nil)
        var r = URLRequest(url: url)
        r.setValue("VLC/3.0.20 LibVLC/3.0.20", forHTTPHeaderField: "User-Agent")
        r.setValue("bytes=0-1", forHTTPHeaderField: "Range")
        session.dataTask(with: r) { _, _, _ in
            DispatchQueue.main.async { done(me.target) }
        }.resume()
        session.finishTasksAndInvalidate()
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        target = request.url
        completionHandler(nil)
    }
}

/// Full-screen player (Apple's) with the behaviour of the Android built-in player: starts where the page says (resume),
/// plays the queued next episodes, reports the position to the page when it closes, then tells the page it closed.
/// While it plays on a TV (AirPlay) it can be closed and goes on there: the app shows a small bar and stays usable.
final class Player: NSObject {
    static let shared = Player()
    private(set) var controller: PlayerController?
    private(set) var player: AVPlayer?
    /// Playing on a TV with the full-screen player closed.
    private(set) var inBackground = false
    /// The tests have no TV.
    var onTV: (AVPlayer) -> Bool = { $0.isExternalPlaybackActive }

    private weak var model: ShellModel?
    private var queue: [String] = []
    private var current = ""        // asked for
    private var loaded = ""         // in the player (the one before it, while a new film is still being opened)
    private var title = ""
    private var mkv: MkvStream?
    private var mkvOnNetwork = false
    private var watch: NSKeyValueObservation?
    private var tvWatch: NSKeyValueObservation?
    private var playWatch: NSKeyValueObservation?
    private var endObserver: NSObjectProtocol?
    private var observers: [NSObjectProtocol] = []

    func play(_ link: String, title: String, resume: Double, queued: [String], model: ShellModel) {
        guard controller == nil else { return }
        self.model = model
        model.container?.preview.stop()
        if inBackground { reportPosition() } // something new for the TV: keep the place in what was on
        queue = queued
        self.title = title
        if player == nil { setUp() }
        showFullScreen()
        open(link, resume: resume)
    }

    private func setUp() {
        let p = AVPlayer()
        player = p
        let center = NotificationCenter.default
        // Swiping the app away while a film runs must not lose the place.
        observers = [
            center.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main) { [weak self] _ in
                self?.reportPosition()
            },
            center.addObserver(forName: AVAudioSession.routeChangeNotification, object: nil, queue: .main) { [weak self] _ in
                self?.routeChanged()
            },
        ]
        tvWatch = p.observe(\.isExternalPlaybackActive) { [weak self] p, _ in
            DispatchQueue.main.async { self?.tvChanged() }
        }
        playWatch = p.observe(\.timeControlStatus) { [weak self] _, _ in
            DispatchQueue.main.async { self?.refreshBar() }
        }
    }

    // MARK: full screen and the bar

    func showFullScreen() {
        guard controller == nil, let player = player else { return }
        inBackground = false
        model?.container?.bar.hide()
        let c = PlayerController()
        c.player = player
        c.modalPresentationStyle = .fullScreen
        c.allowsPictureInPicturePlayback = false // not set up yet
        c.onClose = { [weak self] in self?.closed() }
        c.onLeave = { [weak self] in self?.close() }
        controller = c
        model?.js("window.__tvShell && window.__tvShell.setForeground && window.__tvShell.setForeground(false)")
        UIApplication.shared.isIdleTimerDisabled = true
        topController()?.present(c, animated: true)
    }

    private func closed() {
        guard let p = player else { return }
        let keep = onTV(p) && p.currentItem != nil && p.currentItem?.status != .failed
        let wasPlaying = p.timeControlStatus != .paused
        reportPosition()
        controller?.player = nil // the closing player screen must not pause what the TV shows
        controller = nil
        UIApplication.shared.isIdleTimerDisabled = false
        if keep {
            inBackground = true
            if wasPlaying { p.play() }
            refreshBar()
        } else {
            tearDown()
        }
        tellPageClosed()
    }

    private func tellPageClosed() {
        model?.js("window.__tvNativeClosed && window.__tvNativeClosed(0)")
        model?.js("window.__tvShell && window.__tvShell.setForeground && window.__tvShell.setForeground(true)")
    }

    /// Ends playback on the TV (the bar's Stop button, the end of the film, the TV going away).
    func stopBackground() {
        guard inBackground else { return }
        reportPosition()
        tearDown()
    }

    private func tearDown() {
        inBackground = false
        model?.container?.bar.hide()
        watch = nil; tvWatch = nil; playWatch = nil
        if let o = endObserver { NotificationCenter.default.removeObserver(o) }
        endObserver = nil
        observers.forEach { NotificationCenter.default.removeObserver($0) }
        observers = []
        player?.pause()
        player?.replaceCurrentItem(with: nil)
        player = nil
        loaded = ""
        queue = []
        if let old = mkv { MkvHub.shared.remove(old); mkv = nil }
    }

    private func refreshBar() {
        if player?.timeControlStatus == .playing { controller?.hideLoading() }
        guard inBackground, let p = player else { return }
        let tv = AVAudioSession.sharedInstance().currentRoute.outputs.first { $0.portType == .airPlay }?.portName ?? "TV"
        model?.container?.bar.show(title: title.isEmpty ? "Playing on \(tv)" : title, detail: "Playing on \(tv)", paused: p.timeControlStatus == .paused)
    }

    func togglePause() {
        guard let p = player else { return }
        if p.timeControlStatus == .paused { p.play() } else { p.pause() }
    }

    /// The TV was switched off or AirPlay ended while the app was showing something else: do not go on, heard only, on the phone.
    /// (It also drops out for a moment between two films.)
    private func tvChanged() {
        guard inBackground, let p = player, !onTV(p) else { refreshBar(); return }
        DispatchQueue.main.asyncAfter(deadline: .now() + 6) { [weak self] in
            guard let self = self, self.inBackground, let p = self.player, !self.onTV(p) else { return }
            self.stopBackground()
        }
    }

    // MARK: streams

    private func open(_ link: String, resume: Double) {
        current = link
        controller?.showLoading()
        let ending = Streams.ending(link)
        if let old = mkv { MkvHub.shared.remove(old); mkv = nil }
        if ending == "mkv", let url = URL(string: link) {
            let stream = MkvStream(url: url)
            mkv = stream
            stream.open { [weak self] problem in
                guard let self = self, self.mkv === stream else { return }
                if let p = problem { self.fail(p.message); return }
                MkvHub.shared.add(stream)
                self.startMkv(stream, resume: resume)
                if !stream.silentCodec.isEmpty { Toast.show("No sound: this film only has \(stream.silentCodec) sound, which this app can't play.", seconds: 7) }
            }
            return
        }
        if ending == "avi" || ending == "wmv" || ending == "flv" {
            fail("This video format (.\(ending)) can't be played on iPhone yet.")
            return
        }
        guard let url = Streams.playable(link) else { fail("This stream has no valid address."); return }
        player?.allowsExternalPlayback = true
        guard !Streams.isLive(link) else { start(Streams.item(url), link: link, resume: resume); return }
        // Apple's player asks for a film in many small requests and would take the provider's slow redirect each time
        // (11 to 26 s to start, measured): follow it once here and give the player the film server's address.
        Redirect.follow(url) { [weak self] direct in
            guard let self = self, self.current == link, self.player != nil, self.controller != nil || self.inBackground else { return }
            self.start(Streams.item(direct ?? url), link: link, resume: resume, fallback: direct == nil ? nil : url)
        }
    }

    /// The pieces of an .mkv come from this phone. A TV has to fetch them over the Wi-Fi, so with AirPlay chosen the film is
    /// given with the phone's Wi-Fi address; without it the address only this phone can reach.
    private func startMkv(_ stream: MkvStream, resume: Double) {
        let network = Self.airPlayChosen ? LocalServer.shareFilms() : nil
        mkvOnNetwork = network != nil
        player?.allowsExternalPlayback = network != nil
        start(AVPlayerItem(url: stream.playlistUrl(base: network, startAt: resume)), link: current, resume: resume)
    }

    private static var airPlayChosen: Bool { AVAudioSession.sharedInstance().currentRoute.outputs.contains { $0.portType == .airPlay } }

    private func routeChanged() {
        refreshBar()
        guard let stream = mkv, let item = player?.currentItem, item.status == .readyToPlay, Self.airPlayChosen != mkvOnNetwork else { return }
        let at = item.currentTime().seconds
        startMkv(stream, resume: at.isFinite ? at : 0)
    }

    private func start(_ item: AVPlayerItem, link: String, resume: Double, fallback: URL? = nil) {
        guard let player = player, current == link else { return }
        var ready = false
        watch = item.observe(\.status) { [weak self] item, _ in
            DispatchQueue.main.async {
                guard let self = self, self.player?.currentItem === item else { return }
                if item.status == .failed {
                    let why = Streams.reason(item)
                    NSLog("StreamBrosPlayer: failed %@", why)
                    if let url = fallback {
                        // The film server's address may have run out (a long pause): once more through the provider.
                        let at = ready ? item.currentTime().seconds : resume
                        self.start(Streams.item(url), link: link, resume: at.isFinite ? at : resume)
                        return
                    }
                    self.fail(Streams.isLive(link) ? "This channel would not play. (\(why))" : "This video would not play. (\(why))")
                } else if item.status == .readyToPlay, !ready {
                    ready = true
                    NSLog("StreamBrosPlayer: ready")
                    // an .mkv already begins there (the playlist says so)
                    if resume > 1, abs(item.currentTime().seconds - resume) > 12 {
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
        loaded = link
        player.replaceCurrentItem(with: item)
    }

    /// The film or episode ended: the next queued episode, otherwise back to the page.
    private func finished() {
        reportPosition()
        if !queue.isEmpty { open(queue.removeFirst(), resume: 0) }
        else if inBackground { tearDown() }
        else { close() }
    }

    /// Closes the full-screen player for good (also when it plays on a TV).
    private func close() {
        let c = controller
        player?.replaceCurrentItem(with: nil)
        c?.presentingViewController?.dismiss(animated: true)
    }

    private func fail(_ text: String) {
        let message = text + "\n\nApp build \(Shell.build)"
        controller?.hideLoading()
        guard let c = controller else { tearDown(); Toast.alert(message); return }
        let show: () -> Void = { [weak self] in
            let a = UIAlertController(title: "StreamBros", message: message, preferredStyle: .alert)
            a.addAction(UIAlertAction(title: "OK", style: .default) { _ in self?.close() })
            c.present(a, animated: true)
        }
        // The player may still be sliding in.
        if c.isBeingPresented { DispatchQueue.main.asyncAfter(deadline: .now() + 0.7, execute: show) } else { show() }
    }

    private func reportPosition() {
        guard !loaded.isEmpty, !Streams.isLive(loaded), let item = player?.currentItem, item.status == .readyToPlay else { return }
        let t = item.currentTime().seconds, d = item.duration.seconds
        guard t.isFinite, d.isFinite, d > 0,
              let data = try? JSONSerialization.data(withJSONObject: [loaded]), let list = String(data: data, encoding: .utf8) else { return }
        model?.js("window.__tvNativePosition && window.__tvNativePosition(\(list.dropFirst().dropLast()),\(t),\(d),\"\")")
    }
}

final class PlayerController: AVPlayerViewController {
    var onClose: (() -> Void)?
    var onLeave: (() -> Void)?
    private var loading: UIView?
    private var timer: Timer?

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        if isBeingDismissed || presentingViewController == nil { timer?.invalidate(); let f = onClose; onClose = nil; f?() }
    }

    /// Providers take several seconds to start a film: say so instead of a black screen, with a way out.
    func showLoading() {
        guard loading == nil else { return }
        let cover = UIView(frame: view.bounds)
        cover.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        cover.backgroundColor = .black
        let spinner = UIActivityIndicatorView(style: .large)
        spinner.color = .white
        spinner.startAnimating()
        let text = UILabel()
        text.text = "Loading…"
        text.textColor = .white
        text.font = .systemFont(ofSize: 17)
        text.numberOfLines = 0
        text.textAlignment = .center
        let stack = UIStackView(arrangedSubviews: [spinner, text])
        stack.axis = .vertical
        stack.spacing = 16
        let leave = UIButton(type: .system)
        leave.setImage(UIImage(systemName: "xmark"), for: .normal)
        leave.tintColor = .white
        leave.accessibilityLabel = "Close"
        leave.addTarget(self, action: #selector(left), for: .touchUpInside)
        for v in [stack, leave] { v.translatesAutoresizingMaskIntoConstraints = false; cover.addSubview(v) }
        let safe = cover.safeAreaLayoutGuide
        NSLayoutConstraint.activate([
            stack.centerXAnchor.constraint(equalTo: cover.centerXAnchor),
            stack.centerYAnchor.constraint(equalTo: cover.centerYAnchor),
            stack.widthAnchor.constraint(lessThanOrEqualTo: safe.widthAnchor, constant: -48),
            leave.topAnchor.constraint(equalTo: safe.topAnchor, constant: 8),
            leave.leadingAnchor.constraint(equalTo: safe.leadingAnchor, constant: 8),
            leave.widthAnchor.constraint(equalToConstant: 48),
            leave.heightAnchor.constraint(equalToConstant: 48),
        ])
        view.addSubview(cover)
        loading = cover
        timer = Timer.scheduledTimer(withTimeInterval: 12, repeats: false) { _ in text.text = "Still loading, the server is slow to answer…" }
    }

    func hideLoading() { timer?.invalidate(); timer = nil; loading?.removeFromSuperview(); loading = nil }

    @objc private func left() { onLeave?() }
}

/// "Playing on the TV" bar under the page: tap it for the full player, or pause / stop from here.
final class CastBar: UIView {
    static let height: CGFloat = 56
    private let name = UILabel(), detail = UILabel()
    private let pause = UIButton(type: .system), stop = UIButton(type: .system)
    var onVisible: ((Bool) -> Void)?

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = UIColor(red: 0.11, green: 0.24, blue: 0.40, alpha: 1)
        clipsToBounds = true
        name.font = .systemFont(ofSize: 15, weight: .semibold)
        name.textColor = .white
        detail.font = .systemFont(ofSize: 12)
        detail.textColor = UIColor(white: 1, alpha: 0.75)
        stop.setImage(UIImage(systemName: "stop.fill"), for: .normal)
        stop.accessibilityLabel = "Stop on the TV"
        for b in [pause, stop] {
            b.tintColor = .white
            b.widthAnchor.constraint(equalToConstant: 48).isActive = true
        }
        let texts = UIStackView(arrangedSubviews: [name, detail])
        texts.axis = .vertical
        let row = UIStackView(arrangedSubviews: [texts, pause, stop])
        row.alignment = .center
        row.translatesAutoresizingMaskIntoConstraints = false
        addSubview(row)
        NSLayoutConstraint.activate([
            row.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 16),
            row.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -4),
            row.topAnchor.constraint(equalTo: topAnchor),
            row.heightAnchor.constraint(equalToConstant: Self.height),
        ])
        addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(opened)))
        pause.addTarget(self, action: #selector(paused), for: .touchUpInside)
        stop.addTarget(self, action: #selector(stopped), for: .touchUpInside)
        isHidden = true
    }
    required init?(coder: NSCoder) { fatalError() }

    func show(title: String, detail text: String, paused: Bool) {
        name.text = title
        detail.text = title == text ? "Tap to open the player" : text
        pause.setImage(UIImage(systemName: paused ? "play.fill" : "pause.fill"), for: .normal)
        pause.accessibilityLabel = paused ? "Play" : "Pause"
        if isHidden { isHidden = false; onVisible?(true) }
    }
    func hide() { if !isHidden { isHidden = true; onVisible?(false) } }

    @objc private func opened() { Player.shared.showFullScreen() }
    @objc private func paused() { Player.shared.togglePause() }
    @objc private func stopped() { Player.shared.stopBackground() }
}
