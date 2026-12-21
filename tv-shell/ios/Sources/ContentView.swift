import AVKit
import SwiftUI
import WebKit

/// Full-screen web view showing the bundled web app from the local server, plus the "TvShell" bridge
/// the page's tv.js and phone.js talk to (same message format as the Android app, see TvShellBridge.java).
struct ContentView: View {
    @StateObject private var model = ShellModel()
    var body: some View {
        ZStack {
            Color(Shell.pageBackground).ignoresSafeArea()
            if let url = model.url {
                WebView(url: url, model: model)
            } else {
                Text("Starting StreamBros…").foregroundColor(.secondary)
            }
        }
        .preferredColorScheme(.dark)
    }
}

enum Shell {
    /// Behind the status bar and the home indicator: the page's own background, light or dark.
    /// The StreamBros layer (tv-shell) is dark, like the Android phone app.
    static let pageBackground = UIColor(red: 0.055, green: 0.086, blue: 0.125, alpha: 1)
}

final class ShellModel: NSObject, ObservableObject, WKScriptMessageHandler, WKNavigationDelegate {
    @Published var url: URL?
    private let server = LocalServer()
    weak var webView: WKWebView?

    override init() {
        super.init()
        try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback)
        try? AVAudioSession.sharedInstance().setActive(true)
        server.start { [weak self] in
            guard let self = self else { return }
            self.url = self.server.baseUrl
        }
    }

    func webView(_ w: WKWebView, didFinish n: WKNavigation!) {
        NSLog("StreamBrosPage: didFinish %@", w.url?.absoluteString ?? "")
        // Check that the same layers as on the Android phone app are running (tv.js, phone.js).
        DispatchQueue.main.asyncAfter(deadline: .now() + 6) {
            w.evaluateJavaScript("document.documentElement.className + ' | native=' + (typeof window.__tvOpenNative) + ' | tvShell=' + (typeof window.__tvShell) + ' | scripts=' + Array.from(document.scripts).map(function (x) { return x.src.split('/').pop(); }).filter(Boolean).slice(0, 4).join(',')") { r, e in
                NSLog("StreamBrosPage: state %@ %@", String(describing: r ?? "nil"), String(describing: e?.localizedDescription ?? ""))
            }
        }
    }
    func webView(_ w: WKWebView, didFail n: WKNavigation!, withError e: Error) { NSLog("StreamBrosPage: didFail %@", e.localizedDescription) }
    func webView(_ w: WKWebView, didFailProvisionalNavigation n: WKNavigation!, withError e: Error) {
        NSLog("StreamBrosPage: didFailProvisional %@", e.localizedDescription)
        // The local server may not be listening yet: try again shortly.
        DispatchQueue.main.asyncAfter(deadline: .now() + 1) { if let u = self.url { w.load(URLRequest(url: u)) } }
    }
    func webViewWebContentProcessDidTerminate(_ w: WKWebView) { NSLog("StreamBrosPage: web process ended, reloading"); w.reload() }

    func js(_ script: String) {
        DispatchQueue.main.async { self.webView?.evaluateJavaScript(script, completionHandler: nil) }
    }

    /// tv.js posts a JSON array: [method, args...]. Same calls as TvShellBridge.java; the ones that only make sense on an
    /// Android TV or phone (exit, soft keyboard, update, corner preview, layout width, native Live TV) are ignored here.
    func userContentController(_ c: WKUserContentController, didReceive message: WKScriptMessage) {
        if message.name == "Log" { NSLog("StreamBrosPage: %@", String(describing: message.body)); return }
        guard let text = message.body as? String,
              let data = text.data(using: .utf8),
              let array = try? JSONSerialization.jsonObject(with: data) as? [Any],
              let method = array.first as? String else { return }
        func str(_ i: Int) -> String? { i < array.count ? array[i] as? String : nil }
        func num(_ i: Int) -> Double { i < array.count ? ((array[i] as? NSNumber)?.doubleValue ?? 0) : 0 }
        switch method {
        case "onSilentPlayback":
            // [method, url, title, resumeSeconds, nextLinks (newline separated)]
            guard let link = str(1) else { return }
            let queued = (str(4) ?? "").split(separator: "\n").map(String.init).filter { !$0.isEmpty }
            DispatchQueue.main.async { Player.shared.play(link, title: str(2) ?? "", resume: num(3), queued: queued, model: self) }
        case "openExternal":
            if let link = str(1), let url = URL(string: link) {
                DispatchQueue.main.async { UIApplication.shared.open(url) }
            }
        case "setKeepScreenOn":
            if array.count > 1, let on = array[1] as? Bool {
                DispatchQueue.main.async { UIApplication.shared.isIdleTimerDisabled = on }
            }
        case "toast":
            if let t = str(1) { DispatchQueue.main.async { Toast.show(t) } }
        default:
            break
        }
    }
}

/// Apple's player (AVPlayer) with the same behaviour as the Android built-in player: starts where the page says
/// (resume), plays the queued next episodes, reports the position to the page when it closes, then tells the page it closed.
/// It cannot open .mkv / .avi; that conversion is a separate piece of work (see MKV-PLAN.md).
final class Player: NSObject {
    static let shared = Player()
    private var controller: PlayerController?
    private var urls: [String] = []
    private var model: ShellModel?
    private var timeObserver: Any?
    private var itemObserver: NSKeyValueObservation?
    private var lastIndex = 0

    func play(_ link: String, title: String, resume: Double, queued: [String], model: ShellModel) {
        guard controller == nil else { return }
        let all = [link] + queued
        let playable = all.filter { u in
            guard let p = URL(string: u)?.path.lowercased() else { return false }
            return !(p.hasSuffix(".mkv") || p.hasSuffix(".avi"))
        }
        if let first = URL(string: link)?.path.lowercased(), first.hasSuffix(".mkv") || first.hasSuffix(".avi") {
            Toast.alert("This video format (.\(first.split(separator: ".").last ?? "")) can't be played on iPhone yet.")
            model.js("window.__tvNativeClosed && window.__tvNativeClosed(0)")
            return
        }
        self.model = model
        urls = playable
        lastIndex = 0
        let items = playable.compactMap { URL(string: $0) }.map { AVPlayerItem(url: $0) }
        let player = AVQueuePlayer(items: items)
        let c = PlayerController()
        c.player = player
        c.modalPresentationStyle = .fullScreen
        c.allowsPictureInPicturePlayback = true
        c.entersFullScreenWhenPlaybackBegins = false
        c.onClose = { [weak self] in self?.closed() }
        controller = c
        model.js("window.__tvShell && window.__tvShell.setForeground && window.__tvShell.setForeground(false)")
        itemObserver = player.observe(\.currentItem, options: [.old, .new]) { [weak self] p, change in
            guard let self = self else { return }
            // An episode ended and the next one started: report the finished one.
            if let old = change.oldValue ?? nil, let idx = self.urls.indices.contains(self.lastIndex) ? self.lastIndex : nil {
                let dur = old.duration.seconds
                self.report(self.urls[idx], seconds: dur.isFinite ? dur : 0, duration: dur.isFinite ? dur : 0)
                self.lastIndex += 1
            }
        }
        topController()?.present(c, animated: true) {
            if resume > 1 { player.seek(to: CMTime(seconds: resume, preferredTimescale: 600)) }
            player.play()
        }
    }

    private func report(_ url: String, seconds: Double, duration: Double) {
        let quoted = (try? JSONSerialization.data(withJSONObject: [url], options: [])).flatMap { String(data: $0, encoding: .utf8) }
            .map { String($0.dropFirst().dropLast()) } ?? "\"\""
        model?.js("window.__tvNativePosition && window.__tvNativePosition(\(quoted),\(seconds),\(duration),\"\")")
    }

    private func closed() {
        if let p = controller?.player as? AVQueuePlayer, urls.indices.contains(lastIndex) {
            let t = p.currentTime().seconds
            let d = p.currentItem?.duration.seconds ?? 0
            report(urls[lastIndex], seconds: t.isFinite ? t : 0, duration: d.isFinite ? d : 0)
            p.pause()
        }
        itemObserver = nil
        controller = nil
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

func topController() -> UIViewController? {
    let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
    var vc = scene?.windows.first(where: { $0.isKeyWindow })?.rootViewController
    while let next = vc?.presentedViewController { vc = next }
    return vc
}

enum Toast {
    static func alert(_ message: String) {
        let a = UIAlertController(title: "StreamBros", message: message, preferredStyle: .alert)
        a.addAction(UIAlertAction(title: "OK", style: .default))
        topController()?.present(a, animated: true)
    }
    static func show(_ text: String) {
        guard let view = topController()?.view else { return }
        let label = UILabel()
        label.text = "  \(text)  "
        label.numberOfLines = 0
        label.textColor = .white
        label.backgroundColor = UIColor(white: 0.1, alpha: 0.92)
        label.layer.cornerRadius = 14
        label.clipsToBounds = true
        label.font = .systemFont(ofSize: 15)
        label.textAlignment = .center
        label.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(label)
        NSLayoutConstraint.activate([
            label.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            label.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -90),
            label.widthAnchor.constraint(lessThanOrEqualTo: view.widthAnchor, constant: -48),
        ])
        DispatchQueue.main.asyncAfter(deadline: .now() + 2.5) { label.removeFromSuperview() }
    }
}

/// The web view sits inside the safe area (status bar, notch, home indicator), like the Android phone app's window.
final class WebContainer: UIView {
    let web: WKWebView
    init(web: WKWebView) {
        self.web = web
        super.init(frame: .zero)
        backgroundColor = Shell.pageBackground
        web.translatesAutoresizingMaskIntoConstraints = false
        addSubview(web)
        NSLayoutConstraint.activate([
            web.topAnchor.constraint(equalTo: safeAreaLayoutGuide.topAnchor),
            web.bottomAnchor.constraint(equalTo: safeAreaLayoutGuide.bottomAnchor),
            web.leadingAnchor.constraint(equalTo: safeAreaLayoutGuide.leadingAnchor),
            web.trailingAnchor.constraint(equalTo: safeAreaLayoutGuide.trailingAnchor),
        ])
    }
    required init?(coder: NSCoder) { fatalError() }
}

struct WebView: UIViewRepresentable {
    let url: URL
    let model: ShellModel

    func makeUIView(context: Context) -> WebContainer {
        let config = WKWebViewConfiguration()
        config.allowsInlineMediaPlayback = true
        // Same bridge name and shape as Android's window.TvShell.postMessage(json). The extra style hides phone.js's Cast
        // button (it talks to the Android DLNA code; AirPlay comes later).
        let script = WKUserScript(
            source: """
            window.TvShell = { postMessage: function (s) { window.webkit.messageHandlers.TvShell.postMessage(String(s)); } };
            window.__STREAMBROS_IOS = true;
            window.addEventListener('error', function (e) { try { window.webkit.messageHandlers.Log.postMessage('error: ' + e.message + ' @ ' + (e.filename || '') + ':' + e.lineno); } catch (x) {} });
            window.addEventListener('unhandledrejection', function (e) { try { window.webkit.messageHandlers.Log.postMessage('rejection: ' + String(e.reason)); } catch (x) {} });
            document.addEventListener('DOMContentLoaded', function () {
              var s = document.createElement('style');
              s.textContent = '#sb-cast-btn,#sb-cast-panel{display:none!important}';
              document.head.appendChild(s);
            });
            """,
            injectionTime: .atDocumentStart, forMainFrameOnly: true)
        config.userContentController.addUserScript(script)
        config.userContentController.add(model, name: "TvShell")
        config.userContentController.add(model, name: "Log")
        let view = WKWebView(frame: .zero, configuration: config)
        view.isOpaque = false
        view.backgroundColor = .clear
        view.scrollView.backgroundColor = .clear
        view.scrollView.contentInsetAdjustmentBehavior = .never
        model.webView = view
        view.navigationDelegate = model
        view.load(URLRequest(url: url))
        return WebContainer(web: view)
    }

    func updateUIView(_ uiView: WebContainer, context: Context) {}
}
