#!/usr/bin/env python3
"""Behaves like a provider for the media tests: films with Range requests and a redirect to another address, and a channel
as a live HLS stream (a sliding window over ready-made pieces). Usage: media-server.py <folder> <port>"""
import os, re, sys, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ROOT, PORT, START = sys.argv[1], int(sys.argv[2]), time.time()
PIECES = sorted((f for f in os.listdir(ROOT) if re.fullmatch(r"live\d+\.ts", f)), key=lambda f: int(f[4:-3]))
open_films = 0

class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *a): pass
    def reply(self, code, kind, body, extra=()):
        self.send_response(code); self.send_header("Content-Type", kind); self.send_header("Content-Length", str(len(body)))
        for k, v in extra: self.send_header(k, v)
        self.end_headers(); self.wfile.write(body)
    def do_GET(self):
        global open_films
        path = self.path.split("?")[0]; name = os.path.basename(path)
        if path == "/live/u/p/1.m3u8":
            now = int((time.time() - START) / 2); n = 5
            lines = ["#EXTM3U", "#EXT-X-VERSION:3", "#EXT-X-TARGETDURATION:2", f"#EXT-X-MEDIA-SEQUENCE:{now}"]
            for i in range(now, now + n):
                if i % len(PIECES) == 0: lines.append("#EXT-X-DISCONTINUITY")
                lines += ["#EXTINF:2.0,", f"/hls/{PIECES[i % len(PIECES)]}"]
            return self.reply(200, "application/vnd.apple.mpegurl", ("\n".join(lines) + "\n").encode())
        if path.startswith("/movie/"):
            time.sleep(1.5) # a real provider's redirect takes this long
            self.send_response(302); self.send_header("Location", f"http://localhost:{PORT}/files/{name}"); self.send_header("Content-Length", "0"); self.end_headers(); return
        file = os.path.join(ROOT, name)
        if not (path.startswith("/files/") or path.startswith("/hls/")) or not os.path.isfile(file): return self.reply(404, "text/plain", b"no")
        size = os.path.getsize(file); a, b = 0, size - 1; m = re.match(r"bytes=(\d+)-(\d*)", self.headers.get("Range") or "")
        if m: a = int(m[1]); b = min(int(m[2]), size - 1) if m[2] else size - 1
        self.send_response(206 if m else 200); self.send_header("Content-Type", "video/mp2t" if name.endswith(".ts") else "video/x-matroska" if name.endswith(".mkv") else "video/mp4")
        self.send_header("Accept-Ranges", "bytes"); self.send_header("Content-Length", str(b - a + 1))
        if m: self.send_header("Content-Range", f"bytes {a}-{b}/{size}")
        self.end_headers()
        film = name.endswith(".mkv")
        if film: open_films += 1; print(f"{name} from {a} ({open_films} open)", flush=True)
        try:
            with open(file, "rb") as f:
                f.seek(a); left = b - a + 1
                while left > 0:
                    d = f.read(min(65536, left)); left -= len(d); self.wfile.write(d)
        except (BrokenPipeError, ConnectionResetError): self.close_connection = True
        finally:
            if film: open_films -= 1

ThreadingHTTPServer(("127.0.0.1", PORT), H).serve_forever()
