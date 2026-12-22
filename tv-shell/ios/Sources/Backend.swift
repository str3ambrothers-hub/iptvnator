import Foundation

/// The embedded web backend (Swift version of the Android WebBackend), Xtream only.
/// First stage: sign-in test, catalogue calls, posters. The TV guide, native Live TV data and
/// streaming lists answer "not available yet" until a later stage.
final class Backend {
    private var targets: [String: String] = [:]
    private let lock = NSLock()
    private let session: URLSession

    init() {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 60
        config.timeoutIntervalForResource = 180
        config.httpShouldSetCookies = false
        session = URLSession(configuration: config)
    }

    func handle(_ req: HttpRequest, done: @escaping (HttpResponse) -> Void) {
        var cors = req.method == "OPTIONS"
        func finish(_ r: HttpResponse) {
            var out = r
            if cors { out.headers["Access-Control-Allow-Origin"] = "*" }
            done(out)
        }
        switch (req.method, req.path) {
        case ("OPTIONS", _):
            cors = true
            var r = HttpResponse.text(200, "")
            r.headers["Access-Control-Allow-Headers"] = "*"
            r.headers["Access-Control-Allow-Methods"] = "GET, POST, OPTIONS"
            finish(r)
        case ("GET", "/"), ("GET", "/health"):
            finish(.json(200, ["status": "ok", "service": "streambros-ios-backend"]))
        case ("GET", "/config.js"):
            finish(HttpResponse(status: 200, contentType: "application/javascript; charset=utf-8",
                                body: Data("window.__IPTVNATOR_CONFIG__ = Object.assign({}, window.__IPTVNATOR_CONFIG__, {\"BACKEND_URL\":\"/api\"});\n".utf8)))
        case ("POST", "/provider-targets"):
            finish(registerTarget(req.body))
        case ("POST", "/connectivity-guard/reset"):
            finish(.json(200, ["reset": false]))
        case ("GET", "/guide-status"):
            finish(.json(200, ["state": "ready"]))
        case ("GET", "/streaming-lists"):
            finish(.error("No streaming lists saved yet", 404))
        case ("GET", "/parse-xml"):
            finish(.error("EPG (XMLTV) is not available in the app yet", 501))
        case ("GET", "/image"):
            image(req.query, done: finish)
        case ("GET", "/xtream"):
            xtream(req.query, done: finish)
        default:
            finish(.error("Not found", 404))
        }
    }

    // MARK: routes

    private func registerTarget(_ body: Data) -> HttpResponse {
        guard let obj = try? JSONSerialization.jsonObject(with: body) as? [String: Any],
              let raw = (obj["url"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty
        else { return .error("Missing url", 400) }
        guard let url = URL(string: raw), let scheme = url.scheme?.lowercased(), url.host != nil else {
            return .error("Provider URL is not valid", 400)
        }
        guard scheme == "http" || scheme == "https" else {
            return .error("Only http and https provider URLs are supported", 400)
        }
        let id = sha256Hex(url.absoluteString)
        lock.lock(); targets[id] = url.absoluteString; lock.unlock()
        return .json(200, ["targetId": id])
    }

    private func target(_ query: [String: String]) -> String? {
        guard let id = query["targetId"] else { return nil }
        lock.lock(); defer { lock.unlock() }
        return targets[id]
    }

    /// Server base URL: origin + path without trailing slashes or a trailing API endpoint.
    static func normalizeXtreamBase(_ value: String) -> String? {
        guard var comps = URLComponents(string: value.trimmingCharacters(in: .whitespaces)),
              let scheme = comps.scheme?.lowercased(), scheme == "http" || scheme == "https",
              comps.host != nil, comps.user == nil else { return nil }
        var path = comps.path
        while path.hasSuffix("/") { path.removeLast() }
        for ending in ["/player_api.php", "/get.php", "/xmltv.php", "/panel_api.php"] where path.hasSuffix(ending) {
            path = String(path.dropLast(ending.count))
        }
        comps.path = path
        comps.query = nil
        comps.fragment = nil
        var out = comps.string ?? value
        while out.hasSuffix("/") { out.removeLast() }
        return out
    }

    private func xtream(_ query: [String: String], done: @escaping (HttpResponse) -> Void) {
        guard let registered = target(query) else {
            done(query["targetId"] == nil ? .error("Missing targetId", 400) : .error("Provider target not found", 404)); return
        }
        let action = query["action"]
        let connectionTest = query["connectionTest"] == "true"
        guard let base = Backend.normalizeXtreamBase(registered) else {
            if connectionTest {
                done(.json(200, ["connectionFailure": ["kind": "unknown", "canTryHttp": false]]))
            } else {
                done(.error("Bad Gateway", 502))
            }
            return
        }
        if let a = action, a.hasPrefix("xmltv_guide") {
            done(.json(200, ["action": a, "payload": ["state": "ready", "programmes": [String: Any]()]])); return
        }
        let params = query.filter { !["targetId", "connectionTest", "userAgent"].contains($0.key) }
            .sorted { $0.key < $1.key }.map { ($0.key, $0.value) }
        guard let url = URL(string: withQuery(base + "/player_api.php", params)) else { done(.error("Bad Gateway", 502)); return }
        var request = URLRequest(url: url)
        if let ua = query["userAgent"] { request.setValue(ua, forHTTPHeaderField: "User-Agent") }
        session.dataTask(with: request) { data, response, error in
            if let error = error as NSError? {
                let code = Backend.nodeCode(error)
                if connectionTest {
                    done(.json(200, ["connectionFailure": ["kind": code == "ENOTFOUND" ? "dns" : "unknown", "canTryHttp": false, "code": code ?? ""]]))
                } else {
                    var body: [String: Any] = ["message": code == nil ? "Bad Gateway" : "Bad Gateway (\(code!))", "status": 502]
                    if let c = code { body["code"] = c }
                    done(.json(200, body))
                }
                return
            }
            let status = (response as? HTTPURLResponse)?.statusCode ?? 502
            if status >= 400 {
                if connectionTest {
                    done(.json(200, ["connectionFailure": ["kind": "http", "status": status, "canTryHttp": false]]))
                } else {
                    done(.json(200, ["message": HTTPURLResponse.localizedString(forStatusCode: status).capitalized, "status": status]))
                }
                return
            }
            // The sign-in check reads the provider's real account answer (user_info / auth), so a connection test returns it too.
            done(Backend.wrap(action: action, body: data ?? Data()))
        }.resume()
    }

    /// {"action": ..., "payload": <the provider's JSON, verbatim>} without re-encoding a big catalogue.
    static func wrap(action: String?, body: Data) -> HttpResponse {
        var text = String(decoding: body, as: UTF8.self)
        if text.hasPrefix("\u{FEFF}") { text.removeFirst() }
        text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        let isJson = (try? JSONSerialization.jsonObject(with: Data(text.utf8), options: [.fragmentsAllowed])) != nil
        var out = Data("{\"action\":".utf8)
        out.append((try? JSONSerialization.data(withJSONObject: action ?? NSNull(), options: [.fragmentsAllowed])) ?? Data("null".utf8))
        out.append(Data(",\"payload\":".utf8))
        if isJson {
            out.append(Data(text.utf8))
        } else {
            out.append((try? JSONSerialization.data(withJSONObject: text, options: [.fragmentsAllowed])) ?? Data("\"\"".utf8))
        }
        out.append(Data("}".utf8))
        return HttpResponse(status: 200, contentType: "application/json; charset=utf-8", body: out)
    }

    static func nodeCode(_ error: NSError) -> String? {
        guard error.domain == NSURLErrorDomain else { return nil }
        switch error.code {
        case NSURLErrorCannotFindHost, NSURLErrorDNSLookupFailed: return "ENOTFOUND"
        case NSURLErrorCannotConnectToHost: return "ECONNREFUSED"
        case NSURLErrorTimedOut: return "ETIMEDOUT"
        case NSURLErrorNetworkConnectionLost: return "ECONNRESET"
        default: return nil
        }
    }

    private func image(_ query: [String: String], done: @escaping (HttpResponse) -> Void) {
        guard let raw = query["url"], let url = URL(string: raw), let scheme = url.scheme?.lowercased(),
              scheme == "http" || scheme == "https" else { done(.text(400, "bad url")); return }
        session.dataTask(with: url) { data, response, error in
            guard error == nil, let data = data, let http = response as? HTTPURLResponse, http.statusCode == 200 else {
                done(.text(502, "image unavailable")); return
            }
            var r = HttpResponse(status: 200, contentType: http.mimeType ?? "image/jpeg", body: data)
            r.headers["Cache-Control"] = "public, max-age=604800"
            r.headers["X-Content-Type-Options"] = "nosniff"
            done(r)
        }.resume()
    }
}
