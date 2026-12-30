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

base = None
for i, b in enumerate(SERVERS):
    try:
        a = api(b)
        if str(a.get("user_info", {}).get("auth")) == "1": base = b.rstrip("/"); print("signed in, server", i + 1); break
        print("server", i + 1, "said no")
    except Exception as e: print("server", i + 1, clean(e))
if not base: sys.exit("no server")

def info(url):
    r = subprocess.run(["ffprobe", "-v", "error", "-user_agent", UA, "-rw_timeout", "25000000", "-show_entries", "format=duration:stream=codec_type,codec_name,width", "-of", "json", url], capture_output=True, text=True, timeout=120)
    try: j = json.loads(r.stdout); return float(j["format"]["duration"]), " ".join(str(x.get("codec_name")) + (str(x.get("width")) if x.get("width") else "") for x in j["streams"] if x.get("codec_type") in ("video", "audio"))[:80]
    except Exception: return 0, "?"
def reach(url, off):
    """Opens at off; the time until the first byte."""
    t = time.time(); c, r, ch = connect(url, off); b = r.read(1); return c, r, ">".join(ch), time.time() - t, len(b)
def watch(tag, url, secs):
    """Like the iPhone app: 24 MB ahead, then nothing more is taken until 8 MB are left. When the server ends the connection meanwhile, how long until there is data again?"""
    dur, what = info(url); time.sleep(2)
    try: c, r, ch, t, n = reach(url, 0)
    except Exception as e: print(tag, "no start", clean(e)); return
    size = int((re.search(r"/(\d+)$", r.getheader("Content-Range") or "") or [0, 0])[1] or r.getheader("Content-Length") or 0)
    if r.status not in (200, 206) or not size or not dur: print(f"{tag} start {ch}, size {size >> 20} MB, {dur:.0f} s"); c.close(); return
    need = size / dur
    print(f"{tag} {what} | {dur / 60:.0f} min, {size >> 20} MB: needs {need * 8 / 1e6:.1f} Mbit/s | begins after {t:.1f} s ({ch})", flush=True)
    # as fast as it goes for ten seconds, from the middle
    c.close(); time.sleep(1); at = size // 2
    try:
        c, r, ch, t, n = reach(url, at); t0 = time.time(); got = 0; worst = 1e9; mark = (t0, 0)
        while time.time() - t0 < 12 and got < 400 << 20:
            d = r.read(1 << 18)
            if not d: break
            got += len(d)
            if time.time() - mark[0] > 2: worst = min(worst, (got - mark[1]) / (time.time() - mark[0])); mark = (time.time(), got)
        print(f"{tag}   full speed {got * 8 / 1e6 / (time.time() - t0):.0f} Mbit/s, slowest two seconds {worst * 8 / 1e6 if worst < 1e9 else -1:.0f}; a jump takes {t:.1f} s ({ch})", flush=True)
    except Exception as e: print(tag, "  full speed:", clean(e))
    # a second connection while the first is open, and right after it was closed
    try: c2, r2, ch2, t2, n2 = reach(url, at + (50 << 20)); print(f"{tag}   second connection: {ch2} after {t2:.1f} s, {n2} byte"); c2.close()
    except Exception as e: print(f"{tag}   second connection: {clean(e)}")
    c.close()
    try: c, r, ch, t, n = reach(url, at); print(f"{tag}   again right after closing: {ch} after {t:.1f} s, {n} byte", flush=True)
    except Exception as e: print(f"{tag}   again right after closing: {clean(e)}"); return
    begun = time.time(); have = 0; used = 0; pauses = []; drops = []; dry = 0.0; paused = False; psince = 0
    while time.time() - begun < secs:
        used = need * (time.time() - begun - dry); ahead = have - used
        if paused:
            if ahead < 8 << 20: paused = False; pauses.append(time.time() - psince)
            else: time.sleep(.2); continue
        elif ahead > 24 << 20: paused = True; psince = time.time(); continue
        try:
            d = r.read(1 << 18)
            if not d: raise OSError("closed")
            have += len(d)
        except Exception as e:
            t1 = time.time(); after = pauses[-1] if pauses else 0; how = clean(e); tries = 0; c.close()
            while tries < 5:
                try:
                    c, r, ch, t, n = reach(url, at + have)
                    if r.status == 206 and n: have += 1; break
                    c.close(); how += " " + ch
                except Exception as x: how += " " + clean(x)
                tries += 1; time.sleep(tries)
            gone = time.time() - t1; left = max(0, ahead) / need; drops.append(f"{how}: after a pause of {after:.0f} s, back in {gone:.1f} s, {left:.0f} s were left"); dry += max(0, gone - left)
            if tries >= 5: break
    print(f"{tag}   {time.time() - begun:.0f} s watched: {len(pauses)} pauses of {min(pauses or [0]):.0f} to {max(pauses or [0]):.0f} s, {len(drops)} drops, dry for {dry:.0f} s | {drops[:6]}", flush=True)
    c.close(); time.sleep(3)

a = api(base).get("user_info", {}); print("connections allowed", a.get("max_connections"), "in use", a.get("active_cons"))
link = lambda kind, i, ext: f"{base}/{kind}/{urllib.parse.quote(USER, safe='')}/{urllib.parse.quote(PASS, safe='')}/{i}.{ext}"
films = [f for f in api(base, action="get_vod_streams") if f.get("stream_id")]
c = collections.Counter((f.get("container_extension") or "mp4") for f in films); print(len(films), "films", c.most_common(5))
random.seed(11)
new = sorted(films, key=lambda f: int(f.get("added") or 0), reverse=True)[:600]

import hashlib, threading
SALT = os.urandom(8) # so that the short names below say nothing about the servers
def reach2(url, off):
    """As reach, but says where the film came from: a made-up letter for the server, and its address for using it again."""
    where = url; t = time.time()
    for _ in range(6):
        u = urllib.parse.urlsplit(where); c = (http.client.HTTPSConnection if u.scheme == "https" else http.client.HTTPConnection)(u.netloc, timeout=30)
        c.request("GET", u.path + ("?" + u.query if u.query else ""), headers={"User-Agent": UA, "Range": f"bytes={off}-", "Accept": "*/*", "Accept-Encoding": "identity"})
        r = c.getresponse()
        if r.status in (301, 302, 303, 307, 308): where = urllib.parse.urljoin(where, r.getheader("Location") or ""); c.close(); continue
        return c, r, where, hashlib.sha256(SALT + u.netloc.encode()).hexdigest()[:3], time.time() - t
def speed(url, off, secs=9):
    c, r, where, name, t = reach2(url, off)
    if r.status not in (200, 206): c.close(); return where, f"{name} HTTP {r.status}"
    t0 = time.time(); got = 0; half = None
    while time.time() - t0 < secs and got < 150 << 20:
        d = r.read(1 << 17)
        if not d: break
        got += len(d)
        if half is None and time.time() - t0 > secs / 2: half = (time.time() - t0, got)
    e = time.time() - t0; late = (got - half[1]) * 8e-6 / max(.1, e - half[0]) if half else -1
    c.close(); return where, f"{name} {got * 8e-6 / e:.0f} (later {late:.0f}) in {t:.1f}s"

every = [f for f in films if (f.get("container_extension") or "") in ("mkv", "mp4")]
def once(where, off, n=200000):
    try:
        t = time.time(); c, r, _, _, _ = reach2(where, off); b = len(r.read(n)) if r.status in (200, 206) else 0; c.close(); return f"{r.status}" + ("" if b == n or r.status not in (200, 206) else f" only {b >> 10} KB") + f" {time.time() - t:.1f}s"
    except Exception as x: return clean(x)
done = 0
for k in range(12):
    if done == 4: break
    f = random.choice(every); e = f["container_extension"]; u = link("movie", f["stream_id"], e)
    try:
        c, r, w, n, t = reach2(u, 0); size = int((re.search(r"/(\d+)$", r.getheader("Content-Range") or "") or [0, 0])[1]); r.read(1000); c.close()
        if r.status != 206 or size < 200 << 20: print("film", k + 1, "status", r.status); continue
        done += 1; out = []
        for j in range(6): out.append(once(w, size // 9 * (j + 1)))
        print(f"film {k + 1} .{e} {n} lifetime words in the address: {len(re.findall('expires|token|ttl|sign', w))} | six times at once after another: {out}", flush=True)
        c, r, _, _, _ = reach2(w, size // 2); a = r.status; r.read(100000); b = once(w, size // 3); more = len(r.read(3000000)); c.close(); print(f"   while one is open ({a}): {b}; the open one goes on: {more >> 10} KB", flush=True)
        for wait in (20, 40, 90): time.sleep(wait); print(f"   {wait} s later: {once(w, size // 5)}", flush=True)
        c, r, w2, _, _ = reach2(u, 0); r.read(1000); print(f"   a new address was given ({'the same' if w2 == w else 'another'}), the old one while the new is open: {once(w, size // 4)}", end=""); c.close(); time.sleep(1); print(f", after it: {once(w, size // 4)}, the new one again: {once(w2, size // 4)}", flush=True)
    except Exception as x: print("film", k + 1, clean(x))
