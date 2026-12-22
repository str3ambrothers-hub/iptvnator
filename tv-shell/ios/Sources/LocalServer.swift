import Foundation
import Network

/// A tiny HTTP/1.1 server on 127.0.0.1 (the web view needs a real origin, like the Android app's NanoHTTPD).
/// "/api/*" goes to the Backend, everything else to the Site.
final class LocalServer {
    static let port: UInt16 = 43330
    private var listener: NWListener?
    private let backend = Backend()
    private let site = Site(backendUrl: "/api")
    private let queue = DispatchQueue(label: "streambros.server", attributes: .concurrent)

    var baseUrl: URL { URL(string: "http://127.0.0.1:\(LocalServer.port)/")! }

    func start(ready: @escaping () -> Void) {
        let params = NWParameters.tcp
        params.requiredInterfaceType = .loopback
        params.allowLocalEndpointReuse = true
        guard let port = NWEndpoint.Port(rawValue: LocalServer.port), let l = try? NWListener(using: params, on: port) else { return }
        listener = l
        l.stateUpdateHandler = { state in
            if case .ready = state { DispatchQueue.main.async(execute: ready) }
        }
        l.newConnectionHandler = { [weak self] conn in self?.accept(conn) }
        l.start(queue: queue)
    }

    /// iOS can take the listening socket away while the phone is locked: check it when the app comes back, and listen again.
    func revive() {
        var r = URLRequest(url: baseUrl.appendingPathComponent("api/health"))
        r.timeoutInterval = 3
        r.cachePolicy = .reloadIgnoringLocalCacheData
        URLSession.shared.dataTask(with: r) { [weak self] _, response, _ in
            if (response as? HTTPURLResponse)?.statusCode == 200 { return }
            NSLog("StreamBrosPage: local server gone, starting it again")
            DispatchQueue.main.async { self?.listener?.cancel(); self?.start {} }
        }.resume()
    }

    private func accept(_ conn: NWConnection) {
        conn.start(queue: queue)
        receive(conn, Data())
    }

    private func receive(_ conn: NWConnection, _ buffer: Data) {
        conn.receive(minimumIncompleteLength: 1, maximumLength: 256 * 1024) { [weak self] data, _, isComplete, error in
            guard let self = self else { conn.cancel(); return }
            var buf = buffer
            if let d = data { buf.append(d) }
            if let req = Self.parse(buf) {
                self.respond(conn, req)
            } else if error != nil || isComplete || buf.count > 8 * 1024 * 1024 {
                conn.cancel()
            } else {
                self.receive(conn, buf)
            }
        }
    }

    /// Returns a request once the header and the whole body have arrived.
    static func parse(_ data: Data) -> HttpRequest? {
        guard let end = data.range(of: Data("\r\n\r\n".utf8)) else { return nil }
        let head = String(decoding: data[data.startIndex..<end.lowerBound], as: UTF8.self)
        let lines = head.components(separatedBy: "\r\n")
        let first = lines[0].split(separator: " ")
        guard first.count >= 2 else { return nil }
        var length = 0
        for line in lines.dropFirst() {
            let parts = line.split(separator: ":", maxSplits: 1)
            if parts.count == 2, parts[0].lowercased() == "content-length" {
                length = Int(parts[1].trimmingCharacters(in: .whitespaces)) ?? 0
            }
        }
        let bodyStart = end.upperBound
        guard data.count - bodyStart >= length else { return nil }
        let body = data.subdata(in: bodyStart..<(bodyStart + length))
        let target = String(first[1])
        var path = target
        var query: [String: String] = [:]
        if let q = target.firstIndex(of: "?") {
            path = String(target[..<q])
            var comps = URLComponents()
            comps.query = String(target[target.index(after: q)...])
            for item in comps.queryItems ?? [] {
                let value = (item.value ?? "").trimmingCharacters(in: .whitespaces)
                if query[item.name] == nil, !value.isEmpty { query[item.name] = value }
            }
        }
        return HttpRequest(method: String(first[0]).uppercased(), path: path, query: query, body: body)
    }

    private func respond(_ conn: NWConnection, _ req: HttpRequest) {
        if req.path == "/api" || req.path.hasPrefix("/api/") {
            var sub = String(req.path.dropFirst(4))
            if sub.isEmpty { sub = "/" }
            var inner = req
            inner.path = sub
            backend.handle(inner) { [weak self] r in self?.send(conn, r) }
        } else if req.path.hasPrefix("/hls/") {
            MkvHub.shared.handle(req.path) { [weak self] r in self?.send(conn, r) }
        } else {
            send(conn, site.serve(req.path))
        }
    }

    private func send(_ conn: NWConnection, _ r: HttpResponse) {
        var head = "HTTP/1.1 \(r.status) \(HTTPURLResponse.localizedString(forStatusCode: r.status).capitalized)\r\n"
        head += "Content-Type: \(r.contentType)\r\nContent-Length: \(r.body.count)\r\nConnection: close\r\n"
        for (k, v) in r.headers { head += "\(k): \(v)\r\n" }
        head += "\r\n"
        var out = Data(head.utf8)
        out.append(r.body)
        conn.send(content: out, completion: .contentProcessed { _ in conn.cancel() })
    }
}
