import SwiftUI
import WebKit

/// First-version shell: a full-screen web view. The real app will load the bundled
/// StreamBros web app and talk to a Swift backend (see tv-shell/ios/README.md).
struct ContentView: View {
    var body: some View { WebView() }
}

struct WebView: UIViewRepresentable {
    func makeUIView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        config.allowsInlineMediaPlayback = true
        let view = WKWebView(frame: .zero, configuration: config)
        view.loadHTMLString("<h1 style='font-family:sans-serif;color:#fff;background:#111;padding:40px'>StreamBros iPhone: first build</h1>", baseURL: nil)
        return view
    }
    func updateUIView(_ uiView: WKWebView, context: Context) {}
}
