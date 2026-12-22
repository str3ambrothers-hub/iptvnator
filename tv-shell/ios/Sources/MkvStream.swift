import Foundation

/// Reads a film over http for the repackager: one connection at a time, kept open while pieces are asked for in order,
/// a new one (Range request) only after a jump. Providers often allow a single connection per account.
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
    private var task: URLSessionDataTask?
    private var buffer = Data()
    private var bufferAt: Int64 = 0     // position in the film of buffer's first byte
    private var usedTo: Int64 = 0       // read up to here; what is before it is dropped in larger steps
    private var ended = false
    private var failure: String?
    private var paused = false
    private var closed = false
    private var aborted = false
    private var skip: Int64 = 0         // bytes to drop when the server ignored the Range request
    private(set) var total: Int64 = -1
    private(set) var lastError = ""

    private static let high: Int64 = 24 * 1024 * 1024, low: Int64 = 8 * 1024 * 1024

    private static let noJumps = "the server does not allow jumping"

    init(url: URL) { self.url = url }

    func close() {
        cond.lock(); closed = true; task?.cancel(); task = nil; cond.broadcast(); cond.unlock()
        session.invalidateAndCancel()
    }

    /// Makes a read that is under way give up (the viewer jumped elsewhere).
    func abort() { cond.lock(); aborted = true; cond.broadcast(); cond.unlock() }
    func clearAbort() { cond.lock(); aborted = false; cond.unlock() }

    private func open(at offset: Int64) { // cond is held
        task?.cancel()
        buffer = Data(); bufferAt = offset; usedTo = offset; ended = false; failure = nil; paused = false; skip = 0
        var r = URLRequest(url: url)
        r.setValue("VLC/3.0.20 LibVLC/3.0.20", forHTTPHeaderField: "User-Agent")
        r.setValue("bytes=\(offset)-", forHTTPHeaderField: "Range")
        r.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        let t = session.dataTask(with: r)
        task = t
        t.resume()
    }

    /// Blocks until len bytes at offset are there (or the film ends). Returns the count, -1 on failure.
    func read(_ offset: Int64, _ out: UnsafeMutablePointer<UInt8>, _ len: Int64) -> Int64 {
        cond.lock(); defer { cond.unlock() }
        if total >= 0, offset >= total { return 0 }
        var done: Int64 = 0, tries = 0
        while done < len {
            if closed || aborted { return -1 }
            let want = offset + done
            let have = bufferAt + Int64(buffer.count)
            // Not reachable from the open connection (behind it, or a jump of more than 2 MB ahead): open a new one there.
            if task == nil || want < bufferAt || want > have + 2 * 1024 * 1024 { open(at: want); continue }
            if want < have {
                let from = buffer.startIndex + Int(want - bufferAt)
                let n = min(Int(len - done), buffer.endIndex - from)
                buffer.copyBytes(to: out + Int(done), from: from..<(from + n))
                done += Int64(n)
                usedTo = want + Int64(n)
                if usedTo - bufferAt > 6 * 1024 * 1024 {
                    let drop = Int(usedTo - bufferAt) - 512 * 1024
                    buffer = buffer.subdata(in: (buffer.startIndex + drop)..<buffer.endIndex)
                    bufferAt += Int64(drop)
                }
                tries = 0
                if paused, have - usedTo < Self.low { paused = false; task?.resume() }
                continue
            }
            if ended { return done }
            if let f = failure {
                lastError = f
                tries += 1
                if tries > 3 || f == "HTTP 404" || f == Self.noJumps { task = nil; return -1 }
                // A dropped connection: go on from the same place after a short wait.
                _ = cond.wait(until: Date().addingTimeInterval(Double(tries)))
                if closed || aborted { return -1 }
                open(at: want)
                continue
            }
            if !cond.wait(until: Date().addingTimeInterval(40)) { failure = "no answer" }
        }
        return done
    }

    // MARK: URLSession (its own queue)

    func urlSession(_ s: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        var r = request // providers send films from another server: keep the wanted position
        for h in ["Range", "User-Agent", "Accept-Encoding"] { r.setValue(task.originalRequest?.value(forHTTPHeaderField: h), forHTTPHeaderField: h) }
        completionHandler(r)
    }

    func urlSession(_ s: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        cond.lock(); defer { cond.unlock() }
        guard dataTask === task, let http = response as? HTTPURLResponse else { completionHandler(.cancel); return }
        if http.statusCode == 206 {
            if let r = http.value(forHTTPHeaderField: "Content-Range"), let t = r.split(separator: "/").last, let n = Int64(t) { total = n }
        } else if http.statusCode == 200 {
            // The whole film from the start: usable when the wanted place is near the start.
            if bufferAt > 4 * 1024 * 1024 {
                failure = Self.noJumps; cond.broadcast(); completionHandler(.cancel); return
            }
            skip = bufferAt
            if http.expectedContentLength > 0 { total = http.expectedContentLength }
        } else {
            failure = "HTTP \(http.statusCode)"; cond.broadcast(); completionHandler(.cancel); return
        }
        completionHandler(.allow)
    }

    func urlSession(_ s: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        cond.lock(); defer { cond.unlock() }
        guard dataTask === task else { return }
        var d = data
        if skip > 0 {
            let n = min(Int64(d.count), skip)
            skip -= n
            d = d.subdata(in: (d.startIndex + Int(n))..<d.endIndex)
        }
        buffer.append(d)
        if bufferAt + Int64(buffer.count) - usedTo > Self.high, !paused { paused = true; dataTask.suspend() }
        cond.broadcast()
    }

    func urlSession(_ s: URLSession, task t: URLSessionTask, didCompleteWithError error: Error?) {
        cond.lock(); defer { cond.unlock() }
        guard t === task else { return }
        if let e = error as NSError? {
            if failure == nil { failure = "\(e.domain == NSURLErrorDomain ? "network" : e.domain) \(e.code)" }
        } else if total >= 0, bufferAt + Int64(buffer.count) < total {
            failure = "connection closed early"
        } else {
            ended = true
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
    private var closed = false

    init(url: URL) { source = HttpSource(url: url) }

    /// base: the phone's Wi-Fi address when a TV has to fetch the film from it; nil = only this phone.
    func playlistUrl(base: String?) -> URL { URL(string: "\(base ?? "http://127.0.0.1:\(LocalServer.port)")/hls/\(id)/index.m3u8")! }

    /// Reads the film's track list and index. Calls back on the main queue.
    func open(done: @escaping (Problem?) -> Void) {
        queue.async {
            var err = [CChar](repeating: 0, count: 256)
            let ctx = Unmanaged.passUnretained(self.source).toOpaque()
            let f = mkv_open({ ctx, off, buf, len in
                guard let ctx = ctx, let buf = buf else { return -1 }
                return Unmanaged<HttpSource>.fromOpaque(ctx).takeUnretainedValue().read(off, buf, len)
            }, ctx, &err, err.count)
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
            if building >= 0, abs(index - building) > 3 { source.abort() }
            lock.unlock()
            queue.async { done(self.piece(index)) }
            return
        }
        queue.async {
            guard let f = self.file else { done(gone); return }
            if name == "index.m3u8" {
                var p: UnsafeMutablePointer<CChar>?, n = 0
                guard mkv_playlist(f, &p, &n) == 0, let q = p else { done(gone); return }
                done(HttpResponse(status: 200, contentType: "application/vnd.apple.mpegurl", body: Data(bytes: q, count: n)))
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
        var p: UnsafeMutablePointer<UInt8>?, n = 0
        guard let f = file, mkv_segment(f, Int32(index), &p, &n) == 0, let q = p else {
            NSLog("StreamBrosPlayer: piece %d not made (%@)", index, source.lastError)
            return .text(503, "not available")
        }
        let data = Data(bytesNoCopy: q, count: n, deallocator: .free)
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
