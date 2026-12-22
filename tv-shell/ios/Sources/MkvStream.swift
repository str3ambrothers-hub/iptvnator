import Foundation

/// One http connection reading a film from a position on, with what it has fetched so far. HttpSource's lock guards it.
private final class Line {
    let task: URLSessionDataTask
    let since = Date()
    var buffer = Data()
    var bufferAt: Int64             // position in the film of buffer's first byte
    var usedTo: Int64               // read up to here; what is before it is dropped in larger steps
    var skip: Int64 = 0             // bytes to drop when the server ignored the Range request
    var ended = false, paused = false
    var failure: String?
    var end: Int64 { bufferAt + Int64(buffer.count) }
    let direct: Bool                // asked at the film server's own address, not through the provider's redirect
    init(task: URLSessionDataTask, at: Int64, direct: Bool) { self.task = task; self.direct = direct; bufferAt = at; usedTo = at }
    func reaches(_ want: Int64) -> Bool { want >= bufferAt && want <= end + 2 * 1024 * 1024 }
}

/// Reads a film over http for the repackager. Pieces are asked for in order, so one connection stays open; a jump opens a
/// new one (Range request). Providers take seconds to answer and often count connections, so there is one at a time, except
/// while the film is opened: the index is at the end of the file, and the connection at the start is kept for the first
/// pieces meanwhile. If the server refuses the second one, the first is closed and it is asked again.
final class HttpSource: NSObject, URLSessionDataDelegate {
    private let url: URL
    private let cond = NSCondition()
    private lazy var session: URLSession = {
        let c = URLSessionConfiguration.ephemeral
        c.timeoutIntervalForRequest = 30
        c.timeoutIntervalForResource = 6 * 3600
        c.httpShouldSetCookies = false
        c.urlCache = nil
        let q = OperationQueue()
        q.maxConcurrentOperationCount = 1
        return URLSession(configuration: c, delegate: self, delegateQueue: q)
    }()
    private var lines: [Line] = []      // the one in use is last
    /// Where the provider's redirect led. The redirect takes 1.5 to 2.5 s, the film server under 1 s, and its address can be
    /// used again (measured 2026-12-22), so only the first connection goes through the redirect.
    private var direct: URL?
    private var opening = true
    private var closed = false
    private var aborted = false
    private(set) var total: Int64 = -1
    private(set) var lastError = ""

    private static let high: Int64 = 24 * 1024 * 1024, low: Int64 = 8 * 1024 * 1024
    private static let noJumps = "the server does not allow jumping"

    init(url: URL) { self.url = url }

    func close() {
        cond.lock(); closed = true; lines.forEach { $0.task.cancel() }; lines = []; cond.broadcast(); cond.unlock()
        session.invalidateAndCancel()
    }

    /// The film's index has been read: only the connection at the start of the film is still wanted.
    func openingDone() {
        cond.lock(); defer { cond.unlock() }
        opening = false
        if lines.count > 1 { lines.dropFirst().forEach { $0.task.cancel() }; lines = [lines[0]] }
    }

    /// Makes a read that is under way give up (the viewer jumped elsewhere).
    func abort() { cond.lock(); aborted = true; cond.broadcast(); cond.unlock() }
    func clearAbort() { cond.lock(); aborted = false; cond.unlock() }

    private func open(at offset: Int64) { // cond is held
        var r = URLRequest(url: direct ?? url)
        r.setValue("VLC/3.0.20 LibVLC/3.0.20", forHTTPHeaderField: "User-Agent")
        r.setValue("bytes=\(offset)-", forHTTPHeaderField: "Range")
        r.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        let line = Line(task: session.dataTask(with: r), at: offset, direct: direct != nil)
        lines.append(line)
        NSLog("StreamBrosPlayer: connection %@ at %lld MB, %d open", direct == nil ? "through the provider" : "to the film server", offset >> 20, lines.count)
        line.task.resume()
    }

    private func drop(_ line: Line) { line.task.cancel(); lines.removeAll { $0 === line } }

    /// Blocks until len bytes at offset are there (or the film ends). Returns the count, -1 on failure.
    func read(_ offset: Int64, _ out: UnsafeMutablePointer<UInt8>, _ len: Int64) -> Int64 {
        cond.lock(); defer { cond.unlock() }
        if total >= 0, offset >= total { return 0 }
        var done: Int64 = 0, tries = 0
        var silentAt: Int64 = -1, silentSince = ProcessInfo.processInfo.systemUptime
        var trickleFrom: (time: Double, end: Int64)?
        while done < len {
            if closed || aborted { return -1 }
            let want = offset + done
            guard let line = lines.last(where: { $0.reaches(want) }) else {
                // No open connection leads there: a new one. The one at the start of the film is kept while opening.
                let keep = opening ? lines.first : nil
                lines.filter { $0 !== keep }.forEach { $0.task.cancel() }
                lines = keep.map { [$0] } ?? []
                open(at: want)
                continue
            }
            if want < line.end {
                let from = line.buffer.startIndex + Int(want - line.bufferAt)
                let n = min(Int(len - done), line.buffer.endIndex - from)
                line.buffer.copyBytes(to: out + Int(done), from: from..<(from + n))
                done += Int64(n)
                line.usedTo = max(line.usedTo, want + Int64(n))
                // While opening, the start of the film is kept whole: the first pieces need it again.
                if !opening, line.usedTo - line.bufferAt > 6 * 1024 * 1024 {
                    let gone = Int(want + Int64(n) - line.bufferAt) - 512 * 1024
                    if gone > 0 {
                        line.buffer = line.buffer.subdata(in: (line.buffer.startIndex + gone)..<line.buffer.endIndex)
                        line.bufferAt += Int64(gone)
                    }
                }
                tries = 0
                if line.paused, line.end - line.usedTo < Self.low { line.paused = false; line.task.resume() }
                continue
            }
            if line.ended { return done }
            if let f = line.failure {
                lastError = f
                NSLog("StreamBrosPlayer: connection failed (%@), try %d, %d open", f, tries + 1, lines.count)
                drop(line)
                if line.direct, f != Self.noJumps, direct != nil {
                    // The film server's address is no longer good: through the redirect again, at once.
                    direct = nil
                    lines.forEach { $0.task.cancel() }; lines = []
                    open(at: want)
                    continue
                }
                if !lines.isEmpty { lines.forEach { $0.task.cancel() }; lines = [] } // perhaps one connection too many
                tries += 1
                if tries > 3 || f == "HTTP 404" || f == Self.noJumps { return -1 }
                // A dropped connection: go on from the same place after a short wait.
                _ = cond.wait(until: Date().addingTimeInterval(Double(tries)))
                if closed || aborted { return -1 }
                open(at: want)
                continue
            }
            if line.paused { line.paused = false; line.task.resume() }
            // Usually answered within 3 s; one that stays silent this long is given up and asked again.
            // (By the clock that never jumps: the phone's own time can be corrected while a film plays.)
            let now = ProcessInfo.processInfo.systemUptime
            if line.end != silentAt { silentAt = line.end; silentSince = now; trickleFrom = trickleFrom ?? (now, line.end) }
            if let t = trickleFrom, now - t.time > 5 {
                NSLog("StreamBrosPlayer: waiting for data at %lld KB, %lld KB came in %.0f s, state %d", want >> 10, (line.end - t.end) >> 10, now - t.time, line.task.state.rawValue)
                trickleFrom = (now, line.end)
            }
            if now - silentSince > 12, line.end <= want, !line.ended, line.failure == nil { line.failure = "no answer"; continue }
            _ = cond.wait(until: Date().addingTimeInterval(1))
        }
        return done
    }

    // MARK: URLSession (its own queue)

    private func line(_ t: URLSessionTask) -> Line? { lines.first { $0.task === t } }

    func urlSession(_ s: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        var r = request // providers send films from another server: keep the wanted position
        for h in ["Range", "User-Agent", "Accept-Encoding"] { r.setValue(task.originalRequest?.value(forHTTPHeaderField: h), forHTTPHeaderField: h) }
        completionHandler(r)
    }

    func urlSession(_ s: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        cond.lock(); defer { cond.unlock() }
        guard let line = line(dataTask), let http = response as? HTTPURLResponse else { completionHandler(.cancel); return }
        if http.statusCode == 206 || http.statusCode == 200, !line.direct, let to = http.url, to != url { direct = to }
        if http.statusCode == 206 {
            if let r = http.value(forHTTPHeaderField: "Content-Range"), let t = r.split(separator: "/").last, let n = Int64(t) { total = n }
        } else if http.statusCode == 200 {
            // The whole film from the start: usable when the wanted place is near the start.
            if line.bufferAt > 4 * 1024 * 1024 {
                line.failure = Self.noJumps; cond.broadcast(); completionHandler(.cancel); return
            }
            line.skip = line.bufferAt
            if http.expectedContentLength > 0 { total = http.expectedContentLength }
        } else {
            line.failure = "HTTP \(http.statusCode)"; cond.broadcast(); completionHandler(.cancel); return
        }
        NSLog("StreamBrosPlayer: connection answered %d after %.1f s", http.statusCode, Date().timeIntervalSince(line.since))
        completionHandler(.allow)
    }

    func urlSession(_ s: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        cond.lock(); defer { cond.unlock() }
        guard let line = line(dataTask) else { return }
        var d = data
        if line.skip > 0 {
            let n = min(Int64(d.count), line.skip)
            line.skip -= n
            d = d.subdata(in: (d.startIndex + Int(n))..<d.endIndex)
        }
        line.buffer.append(d)
        if line.end - line.usedTo > Self.high, !line.paused { line.paused = true; dataTask.suspend() }
        cond.broadcast()
    }

    func urlSession(_ s: URLSession, task t: URLSessionTask, didCompleteWithError error: Error?) {
        cond.lock(); defer { cond.unlock() }
        guard let line = line(t) else { return }
        if let e = error as NSError? {
            if line.failure == nil { line.failure = "\(e.domain == NSURLErrorDomain ? "network" : e.domain) \(e.code)" }
        } else if total >= 0, line.end < total {
            line.failure = "connection closed early"
        } else {
            line.ended = true
        }
        cond.broadcast()
    }
}

/// One .mkv film being played: Apple's player asks our local server for a playlist and pieces, mkvhls.c makes them.
final class MkvStream {
    struct Problem: Error { let message: String }

    let id = UUID().uuidString.lowercased()
    /// The film's only sound is in a format Apple cannot play ("DTS", "Dolby TrueHD"): it plays without sound.
    private(set) var silentCodec = ""
    private(set) var summary = ""
    private let source: HttpSource
    private let queue = DispatchQueue(label: "streambros.mkv", qos: .userInitiated)
    private var file: OpaquePointer?
    private var pieces: [(index: Int, data: Data)] = [] // the last few, the player sometimes asks again
    private let lock = NSLock()
    private var building = -1
    private var lastAsked = -10
    private var closed = false
    /// Where the player should begin (seconds): it then asks for the piece there at once, not for the first ones.
    private var startAt = 0.0

    init(url: URL) { source = HttpSource(url: url) }

    /// base: the phone's Wi-Fi address when a TV has to fetch the film from it; nil = only this phone.
    func playlistUrl(base: String?, startAt: Double) -> URL {
        lock.lock(); self.startAt = startAt; lock.unlock()
        return URL(string: "\(base ?? "http://127.0.0.1:\(LocalServer.port)")/hls/\(id)/index.m3u8")!
    }

    /// Reads the film's track list and index. Calls back on the main queue.
    func open(done: @escaping (Problem?) -> Void) {
        queue.async {
            var err = [CChar](repeating: 0, count: 256)
            let ctx = Unmanaged.passUnretained(self.source).toOpaque()
            let f = mkv_open({ ctx, off, buf, len in
                guard let ctx = ctx, let buf = buf else { return -1 }
                return Unmanaged<HttpSource>.fromOpaque(ctx).takeUnretainedValue().read(off, buf, len)
            }, ctx, &err, err.count)
            self.source.openingDone()
            var problem: Problem?
            if let f = f {
                self.file = f
                self.silentCodec = String(cString: mkv_silent_codec(f))
                self.summary = String(cString: mkv_summary(f))
                NSLog("StreamBrosPlayer: mkv %@", self.summary)
            } else {
                let why = self.source.lastError
                problem = Problem(message: String(cString: err) + (why.isEmpty ? "" : " (\(why))"))
            }
            DispatchQueue.main.async { done(problem) }
        }
    }

    func close() {
        lock.lock(); closed = true; lock.unlock()
        source.close()
        queue.async { if let f = self.file { mkv_close(f); self.file = nil }; self.pieces = [] }
    }

    func handle(_ name: String, done: @escaping (HttpResponse) -> Void) {
        let gone = HttpResponse.text(404, "not here")
        if name.hasPrefix("seg-"), let index = Int(name.dropFirst(4).prefix { $0 != "." }) {
            // A jump: the piece being made is not wanted any more.
            lock.lock()
            let jump = abs(index - lastAsked) > 3
            lastAsked = index
            if building >= 0, abs(index - building) > 3 { source.abort() }
            lock.unlock()
            if jump { NSLog("StreamBrosPlayer: asked for piece %d", index) }
            queue.async {
                // Asked for before a jump and not wanted any more: do not let it hold up the piece the viewer waits for.
                self.lock.lock(); let stale = abs(index - self.lastAsked) > 8; self.lock.unlock()
                done(stale ? .text(503, "not wanted any more") : self.piece(index))
            }
            return
        }
        queue.async {
            guard let f = self.file else { done(gone); return }
            if name == "index.m3u8" {
                var p: UnsafeMutablePointer<CChar>?, n = 0
                guard mkv_playlist(f, &p, &n) == 0, let q = p else { done(gone); return }
                var text = String(decoding: Data(bytes: q, count: n), as: UTF8.self)
                self.lock.lock(); let at = self.startAt; self.lock.unlock()
                if at > 1 { text = text.replacingOccurrences(of: "#EXT-X-MEDIA-SEQUENCE", with: String(format: "#EXT-X-START:TIME-OFFSET=%.2f,PRECISE=YES\n#EXT-X-MEDIA-SEQUENCE", at)) }
                done(HttpResponse(status: 200, contentType: "application/vnd.apple.mpegurl", body: Data(text.utf8)))
                free(q)
            } else if name == "init.mp4" {
                var p: UnsafeMutablePointer<UInt8>?, n = 0
                guard mkv_init_segment(f, &p, &n) == 0, let q = p else { done(gone); return }
                done(HttpResponse(status: 200, contentType: "video/mp4", body: Data(bytes: q, count: n)))
                free(q)
            } else { done(gone) }
        }
    }

    private func piece(_ index: Int) -> HttpResponse {
        if let have = pieces.first(where: { $0.index == index }) { return HttpResponse(status: 200, contentType: "video/iso.segment", body: have.data) }
        lock.lock()
        if closed { lock.unlock(); return .text(404, "closed") }
        building = index
        source.clearAbort()
        lock.unlock()
        defer { lock.lock(); building = -1; lock.unlock() }
        let since = Date()
        var p: UnsafeMutablePointer<UInt8>?, n = 0
        guard let f = file, mkv_segment(f, Int32(index), &p, &n) == 0, let q = p else {
            NSLog("StreamBrosPlayer: piece %d not made (%@)", index, source.lastError)
            return .text(503, "not available")
        }
        let data = Data(bytesNoCopy: q, count: n, deallocator: .free)
        let took = Date().timeIntervalSince(since)
        if took > 2 || index < 2 { NSLog("StreamBrosPlayer: piece %d (%.1f MB) took %.1f s", index, Double(n) / 1e6, took) }
        pieces.append((index, data))
        if pieces.count > 3 { pieces.removeFirst() }
        return HttpResponse(status: 200, contentType: "video/iso.segment", body: data)
    }
}

/// The films the local server may serve under /hls/<id>/.
final class MkvHub {
    static let shared = MkvHub()
    private let lock = NSLock()
    private var streams: [String: MkvStream] = [:]

    func add(_ s: MkvStream) { lock.lock(); streams[s.id] = s; lock.unlock() }
    func remove(_ s: MkvStream) { lock.lock(); streams[s.id] = nil; lock.unlock(); s.close() }

    func handle(_ path: String, done: @escaping (HttpResponse) -> Void) {
        let parts = path.split(separator: "/").map(String.init) // hls, id, name
        lock.lock(); let s = parts.count == 3 ? streams[parts[1]] : nil; lock.unlock()
        guard let stream = s else { done(.text(404, "not here")); return }
        stream.handle(parts[2], done: done)
    }
}
