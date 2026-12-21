import Foundation

/// Serves the bundled web app (the `www` folder inside the app) like the Android ShellSite:
/// tv.js is injected into index.html, app-config.js points the page at the local backend,
/// and the Angular service worker is not served.
final class Site {
    private let backendUrl: String
    private let root: URL?
    private let shellRoot: URL?   // the bundle's "tvshell" folder (tv.js, phone.js) sits next to "www", not inside it

    init(backendUrl: String) {
        self.backendUrl = backendUrl
        self.root = Bundle.main.resourceURL?.appendingPathComponent("www", isDirectory: true)
        self.shellRoot = Bundle.main.resourceURL?.appendingPathComponent("tvshell", isDirectory: true)
    }

    private static let mime: [String: String] = [
        "html": "text/html; charset=utf-8", "js": "application/javascript; charset=utf-8",
        "mjs": "application/javascript; charset=utf-8", "css": "text/css; charset=utf-8",
        "json": "application/json; charset=utf-8", "webmanifest": "application/manifest+json",
        "svg": "image/svg+xml", "png": "image/png", "jpg": "image/jpeg", "jpeg": "image/jpeg",
        "gif": "image/gif", "webp": "image/webp", "ico": "image/x-icon", "woff": "font/woff",
        "woff2": "font/woff2", "ttf": "font/ttf", "otf": "font/otf", "txt": "text/plain; charset=utf-8",
        "map": "application/json", "wasm": "application/wasm", "mp3": "audio/mpeg", "mp4": "video/mp4",
        "webm": "video/webm",
    ]

    private func read(_ relative: String) -> Data? {
        var base = root
        var relative = relative
        if relative.hasPrefix("tvshell/") { base = shellRoot; relative = String(relative.dropFirst("tvshell/".count)) }
        guard let root = base else { return nil }
        let url = root.appendingPathComponent(relative)
        guard url.standardizedFileURL.path.hasPrefix(root.standardizedFileURL.path) else { return nil }
        var isDir: ObjCBool = false
        guard FileManager.default.fileExists(atPath: url.path, isDirectory: &isDir), !isDir.boolValue else { return nil }
        return try? Data(contentsOf: url)
    }

    func serve(_ rawPath: String) -> HttpResponse {
        var path = rawPath.isEmpty ? "/" : rawPath
        if let q = path.firstIndex(of: "?") { path = String(path[..<q]) }
        if path.contains("..") { return .text(403, "forbidden") }

        func noStore(_ type: String, _ data: Data) -> HttpResponse {
            HttpResponse(status: 200, contentType: type, body: data, headers: ["Cache-Control": "no-store"])
        }
        if path == "/tvshell/tv.js" || path == "/tvshell/phone.js" {
            let name = String(path.dropFirst("/tvshell/".count))
            guard let js = read("tvshell/" + name) else { return .text(404, name + " missing") }
            return noStore(Site.mime["js"]!, js)
        }
        if path == "/assets/app-config.js" {
            let js = "window.__IPTVNATOR_CONFIG__ = {\"BACKEND_URL\":\"\(backendUrl)\"};\n"
            return noStore(Site.mime["js"]!, Data(js.utf8))
        }
        if ["/ngsw-worker.js", "/ngsw.json", "/safety-worker.js", "/worker-basic.min.js"].contains(path) {
            return .text(404, "service worker disabled in the app")
        }
        let relative = path == "/" ? "index.html" : String(path.dropFirst())
        if relative != "index.html", !relative.hasSuffix("/"), let data = read(relative) {
            let ext = (relative as NSString).pathExtension.lowercased()
            return HttpResponse(status: 200, contentType: Site.mime[ext] ?? "application/octet-stream", body: data,
                                headers: ["Cache-Control": "no-store"])
        }
        // Single-page app: every unknown route is the app itself.
        guard let index = read("index.html"), let html = String(data: index, encoding: .utf8) else {
            return .text(503, "The web app is missing from the app (www/index.html)")
        }
        return noStore(Site.mime["html"]!, Data(Site.inject(html).utf8))
    }

    /// Same changes as ShellSite.injectTvLayer for the phone: tv.js and phone.js (as on Android), a device-width viewport, base href "/".
    static func inject(_ htmlIn: String) -> String {
        var html = htmlIn
        let tags = "<script src=\"tvshell/tv.js\" defer></script><script src=\"tvshell/phone.js\" defer></script>"
        html = html.replacingOccurrences(of: "<base href=\"[^\"]*\"\\s*/?>", with: "<base href=\"/\">", options: .regularExpression)
        html = html.replacingOccurrences(of: "<meta name=\"viewport\"[^>]*>",
                                         with: "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">",
                                         options: .regularExpression)
        if let r = html.range(of: "<script src=\"assets/app-config.js\"") {
            html.replaceSubrange(r.lowerBound..<r.lowerBound, with: tags + "\n        ")
        } else if let r = html.range(of: "</head>") {
            html.replaceSubrange(r.lowerBound..<r.lowerBound, with: tags)
        }
        return html
    }
}
