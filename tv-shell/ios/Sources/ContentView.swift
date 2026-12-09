import AVKit
import SwiftUI
import WebKit

/// Full-screen web view showing the bundled web app from the local server, plus the "TvShell" bridge
/// the page's tv.js talks to (same message format as the Android app).
struct ContentView: View {
    @StateObject private var model = ShellModel()
    var body: some View {
        Group {
            if let url = model.url {
                WebView(url: url, model: model)
            } else {
                Color.black.overlay(Text("Starting StreamBros…").foregroundColor(.white))
            }
        }
        .background(Color.black)
    }
}

final class ShellModel: NSObject, ObservableObject, WKScriptMessageHandler {
    @Published var url: URL?
    private let server = LocalServer()
    weak var webView: WKWebView?

    override init() {
        super.init()
        server.start { [weak self] in
            guard let self = self else { return }
            self.url = self.server.baseUrl
        }
    }

    /// tv.js posts a JSON array: [method, args...].
    func userContentController(_ c: WKUserContentController, didReceive message: WKScriptMessage) {
        guard let text = message.body as? String,
              let data = text.data(using: .utf8),
              let array = try? JSONSerialization.jsonObject(with: data) as? [Any],
              let method = array.first as? String else { return }
        switch method {
        case "onSilentPlayback":
            // [method, url, title, resumeSeconds, nextLinks]
            guard array.count > 1, let link = array[1] as? String else { return }
            let resume = (array.count > 3 ? (array[3] as? NSNumber)?.doubleValue : nil) ?? 0
            DispatchQueue.main.async { Player.play(link, resumeSeconds: resume, webView: self.webView) }
        default:
            break // the other bridge calls (toast, keyboard, cast, ...) come in later stages
        }
    }
}

/// First-stage player: Apple's player (AVPlayer). It cannot open .mkv; that comes in a later stage.
enum Player {
    static func play(_ link: String, resumeSeconds: Double, webView: WKWebView?) {
        guard let url = URL(string: link) else { return }
        let path = url.path.lowercased()
        if path.hasSuffix(".mkv") || path.hasSuffix(".avi") {
            alert("This video format (.\(path.split(separator: ".").last ?? "")) can't be played on iPhone yet.")
            return
        }
        let controller = AVPlayerViewController()
        let player = AVPlayer(url: url)
        controller.player = player
        controller.allowsPictureInPicturePlayback = true
        top()?.present(controller, animated: true) {
            if resumeSeconds > 1 { player.seek(to: CMTime(seconds: resumeSeconds, preferredTimescale: 600)) }
            player.play()
        }
    }

    private static func alert(_ message: String) {
        let a = UIAlertController(title: "StreamBros", message: message, preferredStyle: .alert)
        a.addAction(UIAlertAction(title: "OK", style: .default))
        top()?.present(a, animated: true)
    }

    private static func top() -> UIViewController? {
        let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
        var vc = scene?.windows.first(where: { $0.isKeyWindow })?.rootViewController
        while let next = vc?.presentedViewController { vc = next }
        return vc
    }
}

struct WebView: UIViewRepresentable {
    let url: URL
    let model: ShellModel

    func makeUIView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        config.allowsInlineMediaPlayback = true
        // Same bridge name and shape as Android's window.TvShell.postMessage(json).
        let script = WKUserScript(
            source: "window.TvShell = { postMessage: function (s) { window.webkit.messageHandlers.TvShell.postMessage(String(s)); } };",
            injectionTime: .atDocumentStart, forMainFrameOnly: true)
        config.userContentController.addUserScript(script)
        config.userContentController.add(model, name: "TvShell")
        let view = WKWebView(frame: .zero, configuration: config)
        view.isOpaque = false
        view.backgroundColor = .black
        view.scrollView.contentInsetAdjustmentBehavior = .never
        model.webView = view
        view.load(URLRequest(url: url))
        return view
    }

    func updateUIView(_ uiView: WKWebView, context: Context) {}
}
