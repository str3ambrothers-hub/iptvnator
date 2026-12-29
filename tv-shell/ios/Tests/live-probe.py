#!/usr/bin/env python3
"""Checks real films and episodes of the test account (TEST_USER / TEST_PASS) against the iPhone app's .mkv code, on Linux.
The log is public: it prints only counts, formats, http status codes and times. Never titles, ids, addresses or the login."""
import collections, ctypes, json, os, random, re, subprocess, sys, time, urllib.parse, http.client, tempfile

ROOT = os.path.dirname(os.path.abspath(__file__)); REPO = os.path.join(ROOT, "../../..")
USER, PASS = os.environ["TEST_USER"].strip(), os.environ["TEST_PASS"].strip()
src = open(os.path.join(REPO, "libs/shared/interfaces/src/lib/xtream-server-failover.ts")).read()
SERVERS = re.findall(r"STREAMBROS_(?:MAIN|BACKUP)_SERVER = '([^']+)'", src)
UA = "VLC/3.0.20 LibVLC/3.0.20"
lib = ctypes.CDLL(None)
READ = ctypes.CFUNCTYPE(ctypes.c_int64, ctypes.c_void_p, ctypes.c_int64, ctypes.POINTER(ctypes.c_uint8), ctypes.c_int64)
if False:
    lib.mkv_open.restype = ctypes.c_void_p; lib.mkv_summary.restype = lib.mkv_silent_codec.restype = ctypes.c_char_p
    lib.mkv_duration.restype = ctypes.c_double
    for f in ("mkv_summary", "mkv_silent_codec", "mkv_duration", "mkv_segment_count", "mkv_close"): getattr(lib, f).argtypes = [ctypes.c_void_p]
libc = ctypes.CDLL(None); libc.free.argtypes = [ctypes.c_void_p]

def clean(e):
    return type(e).__name__ + (f" {e.errno}" if getattr(e, "errno", None) else "")

def connect(url, off, hops=None):
    """GET with Range, following redirects by hand. Returns (connection, response, chain)."""
    chain = []
    for _ in range(6):
        u = urllib.parse.urlsplit(url)
        c = (http.client.HTTPSConnection if u.scheme == "https" else http.client.HTTPConnection)(u.netloc, timeout=30)
        c.request("GET", u.path + ("?" + u.query if u.query else ""), headers={"User-Agent": UA, "Range": f"bytes={off}-", "Accept": "*/*", "Accept-Encoding": "identity"})
        r = c.getresponse(); chain.append(f"{r.status}{'s' if u.scheme == 'https' else ''}")
        if r.status in (301, 302, 303, 307, 308):
            url = urllib.parse.urljoin(url, r.getheader("Location") or ""); c.close(); continue
        return c, r, chain
    raise OSError("redirect loop")

class Source:
    budget = 0 # bytes one piece may read, 0 = no limit
    def __init__(self, url): self.spent = 0; self.url, self.c, self.r, self.at, self.log, self.total = url, None, None, -1, [], -1
    def close(self):
        if self.c: self.c.close(); self.c = None
    def read(self, off, n):
        out = b""; tries = 0; self.spent += n
        if self.budget and self.spent > self.budget: self.log.append("RUNAWAY"); return None
        while len(out) < n:
            want = off + len(out)
            if self.total >= 0 and want >= self.total: break
            try:
                if self.c is None or self.at != want:
                    if self.c and 0 < want - self.at < 2 << 20: self.r.read(want - self.at); self.at = want; continue
                    self.close(); self.c, self.r, ch = connect(self.url, want)
                    cr = self.r.getheader("Content-Range") or ""
                    self.log.append(">".join(ch) + ("" if want == 0 else "@jump"))
                    if self.r.status == 206:
                        m = re.search(r"/(\d+)$", cr); self.total = int(m[1]) if m else -1
                    elif self.r.status == 200 and want == 0: self.total = int(self.r.getheader("Content-Length") or -1)
                    else: self.close(); raise OSError("status")
                    self.at = want
                d = self.r.read(min(n - len(out), 1 << 20))
                if not d: self.close(); raise OSError("short")
                out += d; self.at += len(d); tries = 0
            except Exception as e:
                self.close(); tries += 1; self.log.append("ERR " + clean(e))
                if tries > 3: return None
                time.sleep(tries)
        return out

def probe_file(path_or_url, extra=()):
    r = subprocess.run(["ffprobe", "-v", "error", *extra, "-show_entries", "stream=codec_type,codec_name,profile,codec_tag_string,width,height,pix_fmt,level,channels,color_transfer:stream_side_data=side_data_type,dv_profile", "-of", "json", path_or_url], capture_output=True, text=True, timeout=90)
    try: s = json.loads(r.stdout).get("streams", [])
    except Exception: s = []
    return " ; ".join(",".join(str(x.get(k)) for k in ("codec_name", "codec_tag_string", "profile", "level", "width", "height", "pix_fmt", "channels", "color_transfer") if x.get(k) is not None) + ("".join(" DV" + str(d.get("dv_profile")) for d in x.get("side_data_list", []) if d.get("dv_profile") is not None)) for x in s if x.get("codec_type") in ("video", "audio"))[:600], len(r.stderr.splitlines())

def check_mkv(url, tag):
    s = Source(url); t0 = time.time()
    @READ
    def cb(ctx, off, buf, n):
        d = s.read(off, n)
        if d is None: return -1
        ctypes.memmove(buf, d, len(d)); return len(d)
    err = ctypes.create_string_buffer(256)
    f = lib.mkv_open(cb, None, err, ctypes.c_size_t(256))
    opened = time.time() - t0
    if not f:
        print(f"{tag} OPEN FAIL after {opened:.1f}s: {err.value.decode()} | http {s.log[:8]}"); s.close(); return False
    n = lib.mkv_segment_count(f); ok = True
    print(f"{tag} opened {opened:.1f}s: {lib.mkv_summary(f).decode()} | {lib.mkv_duration(f)/60:.0f} min | silent '{lib.mkv_silent_codec(f).decode()}' | http {s.log[:6]}")
    p, ln = ctypes.c_void_p(), ctypes.c_size_t()
    lib.mkv_playlist(ctypes.c_void_p(f), ctypes.byref(p), ctypes.byref(ln)); pl = ctypes.string_at(p, ln.value).decode(); libc.free(p)
    longest = max(float(x) for x in re.findall(r"EXTINF:([\d.]+)", pl))
    lib.mkv_init_segment(ctypes.c_void_p(f), ctypes.byref(p), ctypes.byref(ln)); data = ctypes.string_at(p, ln.value); libc.free(p)
    sizes = []
    for i in (0, 1, 2, 3, n // 2, n // 2 + 1, n - 1):
        if i >= n: continue
        k = len(s.log); t = time.time(); s.spent = 0; s.budget = 300 << 20
        r = lib.mkv_segment(ctypes.c_void_p(f), i, ctypes.byref(p), ctypes.byref(ln))
        if r: ok = False; print(f"{tag}   piece {i} FAILED | http {s.log[k:]}"); continue
        d = ctypes.string_at(p, ln.value); libc.free(p); sizes.append(f"{i}:{len(d)/1e6:.1f}MB/{time.time()-t:.1f}s")
        if i < 2: data += d
    with tempfile.NamedTemporaryFile(suffix=".mp4") as o:
        o.write(data); o.flush(); info, errs = probe_file(o.name)
        dec = subprocess.run(["ffmpeg", "-v", "error", "-i", o.name, "-map", "0", "-f", "null", "-"], capture_output=True, text=True)
    print(f"{tag}   pieces {sizes} longest {longest:.1f}s | {info} | decoder complaints {len(dec.stderr.splitlines())}")
    lib.mkv_close(f); s.close(); return ok

def api(base, **q):
    u = f"{base.rstrip('/')}/player_api.php?" + urllib.parse.urlencode(dict(username=USER, password=PASS, **q))
    c, r, ch = connect(u, 0); d = r.read(); c.close()
    return json.loads(d)

import hashlib
WANT = {'1c3186c9d8b2c487': 'A (works)', 'db4d1557c0e7bc3f': 'B (works)', '5188d6140974086a': 'C (fails)', 'e09d09211db984b7': 'D (fails)'}
base = None
for i, b in enumerate(SERVERS):
    try:
        a = api(b)
        if str(a.get("user_info", {}).get("auth")) == "1": base = b.rstrip("/"); print("signed in, server", i + 1); break
        print("server", i + 1, "said no")
    except Exception as e: print("server", i + 1, clean(e))
if not base: sys.exit("no server")


import http.client, subprocess, tempfile
link = lambda i, ext, b=None: f"{(b or base)}/live/{urllib.parse.quote(USER, safe='')}/{urllib.parse.quote(PASS, safe='')}/{i}.{ext}"
AGENTS = {"player": UA, "unknown app": "Testplayer/1.0.0 (Android)"}

def fetch(url, agent, seconds, most=60_000_000, hops=0):
    """Reads like a player: status of every step, time to the first byte, bytes at 2 s, 5 s, 10 s."""
    t0 = time.time(); u = urllib.parse.urlsplit(url); C = http.client.HTTPSConnection if u.scheme == "https" else http.client.HTTPConnection
    c = C(u.hostname, u.port, timeout=15); c.request("GET", u.path + ("?" + u.query if u.query else ""), headers={"User-Agent": agent, "Accept-Encoding": "identity", "Connection": "keep-alive"})
    r = c.getresponse()
    if r.status in (301, 302, 303, 307, 308) and hops < 5:
        l = urllib.parse.urljoin(url, r.getheader("Location")); c.close(); a = fetch(l, agent, seconds, most, hops + 1); a["chain"] = [r.status] + a["chain"]; a["first"] += time.time() - t0 - a["took"]; return a
    out = {"chain": [r.status], "type": r.getheader("Content-Type"), "first": 0, "at": {}, "data": b"", "url": url}; first = None
    try:
        while time.time() - t0 < seconds and len(out["data"]) < most:
            b = r.read1(65536)
            if not b: out["ended"] = round(time.time() - t0, 1); break
            if first is None: first = time.time() - t0
            out["data"] += b
            for m in (2, 5, 10):
                if time.time() - t0 <= m: out["at"][m] = len(out["data"])
    except Exception as e: out["broke"] = type(e).__name__
    out["first"] = first if first is not None else 999; out["took"] = time.time() - t0; c.close(); return out

def media(data):
    with tempfile.NamedTemporaryFile(suffix=".ts") as f:
        f.write(data); f.flush()
        r = subprocess.run(["ffprobe", "-v", "error", "-show_entries", "stream=codec_type,codec_name,profile,width,height,r_frame_rate,duration", "-of", "json", f.name], capture_output=True, text=True, timeout=60)
        try: st = json.loads(r.stdout).get("streams", [])
        except Exception: st = []
        k = subprocess.run(["ffprobe", "-v", "error", "-select_streams", "v:0", "-skip_frame", "nokey", "-show_entries", "frame=pts_time", "-of", "csv=p=0", f.name], capture_output=True, text=True, timeout=60).stdout.split()
    return [f"{x.get('codec_name')} {x.get('profile','')} {x.get('width','')}x{x.get('height','')} {x.get('r_frame_rate','')} {float(x.get('duration') or 0):.1f}s" for x in st if x.get("codec_type") in ("video", "audio")], len(k)

for i, b in enumerate(SERVERS):
    try: a = api(b).get("user_info", {}); print(f"server {i+1}: auth {a.get('auth')} status {a.get('status')} in use {a.get('active_cons')} of {a.get('max_connections')} formats {a.get('allowed_output_formats')}")
    except Exception as e: print(f"server {i+1}: {type(e).__name__}")
live = [c for c in api(base, action="get_live_streams") if c.get("stream_id")]
print(len(live), "channels"); random.seed(3)
pick = live[:3] + random.sample(live, 9); ok = collections.Counter()
for n, ch in enumerate(pick):
    for ext, agent in (("ts", "player"), ("ts", "unknown app"), ("m3u8", "unknown app")):
        tag = f"[{n} {ext} {agent}]"
        try:
            r = fetch(link(ch["stream_id"], ext), AGENTS[agent], 14 if ext == "ts" else 15)
            d = r["data"]
            if ext == "ts":
                m, keys = media(d) if d[:1] == b"G" or len(d) > 5000 else ([], 0)
                print(f"{tag} {r['chain']} {r['type']} first byte {r['first']:.1f}s, MB at 2/5/10 s {[round(r['at'].get(x, 0) / 1e6, 2) for x in (2, 5, 10)]} {'ended ' + str(r['ended']) if 'ended' in r else ''} {r.get('broke', '')} {m} keyframes {keys}")
                ok[ext + " " + agent] += bool(m)
            else:
                lines = d.decode("utf8", "replace").splitlines(); segs = [l for l in lines if l and not l.startswith("#")]; dur = [float(x) for x in re.findall(r"#EXTINF:([\d.]+)", d.decode("utf8", "replace"))]
                s = fetch(urllib.parse.urljoin(r["url"], segs[0]), AGENTS[agent], 12) if segs else None
                print(f"{tag} {r['chain']} {r['type']} pieces {len(segs)} of {dur} s; first piece {s and (s['chain'], round(s['took'], 1), len(s['data']) // 1000, media(s['data'])[0])}")
                ok[ext + " " + agent] += bool(s and media(s["data"])[0])
        except Exception as e: print(tag, type(e).__name__, clean(e))
        sys.stdout.flush(); time.sleep(3)
print("== RESULT of", len(pick), dict(ok))
