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


import hashlib
from concurrent.futures import ThreadPoolExecutor
SALT = os.urandom(8) # so that the short names below say nothing about the servers
a = api(base).get("user_info", {}); print("connections allowed", a.get("max_connections"), "in use", a.get("active_cons"), flush=True)
def link(kind, i, ext): return f"{base}/{kind}/{urllib.parse.quote(USER, safe='')}/{urllib.parse.quote(PASS, safe='')}/{i}.{ext}"
# The log says A, B and C (the rest) for the groups of titles.
GROUPS = {k: {t: set(map(str, l)) for t, l in v.items()} for k, v in json.load(open(os.path.join(ROOT, "groups.json"))).items()}
def label(f, kind): t = str(f.get("tmdb") or f.get("tmdb_id") or ""); return next((k for k, v in GROUPS.items() if t in v[kind]), "C")

def reach2(url, off):
    """Opens at off, following redirects. Where it came from is a made-up name."""
    where = url; t = time.time()
    for _ in range(6):
        u = urllib.parse.urlsplit(where); c = (http.client.HTTPSConnection if u.scheme == "https" else http.client.HTTPConnection)(u.netloc, timeout=30)
        c.request("GET", u.path + ("?" + u.query if u.query else ""), headers={"User-Agent": UA, "Range": f"bytes={off}-", "Accept": "*/*", "Accept-Encoding": "identity"})
        r = c.getresponse()
        if r.status in (301, 302, 303, 307, 308): where = urllib.parse.urljoin(where, r.getheader("Location") or ""); c.close(); continue
        b = r.read(1) if r.status in (200, 206) else b""
        return c, r, hashlib.sha256(SALT + u.netloc.encode()).hexdigest()[:3], time.time() - t
    raise OSError("redirect loop")
def facts(url):
    r = subprocess.run(["ffprobe", "-v", "error", "-user_agent", UA, "-rw_timeout", "25000000", "-show_entries", "format=duration:stream=codec_type,codec_name,width,pix_fmt,channels,color_transfer:stream_side_data=dv_profile", "-of", "json", url], capture_output=True, text=True, timeout=90)
    try: j = json.loads(r.stdout); dur = float(j["format"]["duration"])
    except Exception: return 0, "?", ""
    v = next((x for x in j["streams"] if x.get("codec_type") == "video" and x.get("codec_name") not in ("mjpeg", "png")), {}); au = [x for x in j["streams"] if x.get("codec_type") == "audio"]
    dv = [d.get("dv_profile") for d in v.get("side_data_list", []) if d.get("dv_profile") is not None]
    return dur, f"{v.get('codec_name')} {v.get('width')}{' 10bit' if '10' in str(v.get('pix_fmt')) else ''}{' HDR' if v.get('color_transfer') in ('smpte2084', 'arib-std-b67') else ''}{' DV' + str(dv[0]) if dv else ''}", ",".join(sorted({f"{x.get('codec_name')}{x.get('channels')}" for x in au}))[:50]

rows = []
def look(g, kind, url, ext):
    try:
        dur, v, au = facts(url); time.sleep(1.5)
        c, r, host, t0 = reach2(url, 0); size = int((re.search(r"/(\d+)$", r.getheader("Content-Range") or "") or [0, 0])[1] or r.getheader("Content-Length") or 0); st = r.status; c.close()
        if st not in (200, 206) or not size: print(f"{g} {kind} {ext} HTTP {st} from {host} after {t0:.1f} s", flush=True); rows.append((g, kind, ext, v, host, None, None, t0)); return
        # what a player does first: the start, the index near the end, back again
        c, r, h2, t1 = reach2(url, max(0, size - (2 << 20))); c.close()
        c, r, h3, t2 = reach2(url, size // 3); s0 = time.time(); got = 0; mark = (s0, 0); parts = []
        while time.time() - s0 < 8 and got < 220 << 20:
            d = r.read(1 << 17)
            if not d: break
            got += len(d)
            if time.time() - mark[0] >= 2: parts.append((got - mark[1]) * 8e-6 / (time.time() - mark[0])); mark = (time.time(), got)
        c.close(); has = got * 8e-6 / (time.time() - s0); need = size * 8e-6 / dur if dur else 0
        print(f"{g} {kind} {ext} {v} | {au} | needs {need:.1f}, gets {has:.0f} Mbit/s (slowest 2 s: {min(parts or [has]):.0f}) = {has / need if need else 0:.1f}x | first bytes {t0:.1f}+{t1:.1f}+{t2:.1f} s | {host}{'' if host == h2 == h3 else '/' + h2 + '/' + h3}", flush=True)
        rows.append((g, kind, ext, v, h3, need, has, t0 + t1 + t2))
    except Exception as e: print(f"{g} {kind} {ext} {clean(e)}", flush=True); rows.append((g, kind, ext, "?", "?", None, None, 0))
    time.sleep(2)

import gzip
def ask(action, **q):
    """One question to the service, as an app asks it: seconds to the first byte, seconds in all, kilobytes sent and unpacked, the answer."""
    u = urllib.parse.urlsplit(base); t = time.time()
    c = (http.client.HTTPSConnection if u.scheme == "https" else http.client.HTTPConnection)(u.netloc, timeout=90)
    c.request("GET", "/player_api.php?" + urllib.parse.urlencode({"username": USER, "password": PASS, "action": action, **q}), headers={"User-Agent": UA, "Accept-Encoding": "gzip"})
    r = c.getresponse(); b = r.read(1); t1 = time.time() - t; b += r.read(); t2 = time.time() - t; c.close()
    raw = gzip.decompress(b) if (r.getheader("Content-Encoding") or "") == "gzip" else b
    try: j = json.loads(raw)
    except Exception: j = None
    return t1, t2, len(b) / 1024, len(raw) / 1024, j
med = lambda v: sorted(v)[len(v) // 2] if v else 0
def show(name, l): print(f"{name}: {len(l)} asked | first byte median {med([x[0] for x in l]):.2f} worst {max(x[0] for x in l):.2f} s | in all median {med([x[1] for x in l]):.2f} worst {max(x[1] for x in l):.2f} s, over 3 s: {sum(x[1] > 3 for x in l)} | unpacked median {med([x[3] for x in l]):.0f} largest {max(x[3] for x in l):.0f} kB", flush=True)
lists = {}
for a in ("get_live_streams", "get_vod_streams", "get_series_categories", "get_series"):
    x = ask(a); lists[a] = x[4] or []; print(f"{a}: first byte {x[0]:.1f}, in all {x[1]:.1f} s, {x[2] / 1024:.1f} MB sent, {x[3] / 1024:.1f} MB unpacked, {len(lists[a])} entries", flush=True)
random.seed(53); series = [f for f in lists["get_series"] if f.get("series_id")]; films = [f for f in lists["get_vod_streams"] if f.get("stream_id")]
new = sorted(series, key=lambda f: int(f.get("last_modified") or 0), reverse=True)
def eps(j): e = (j or {}).get("episodes") or {}; return [x for s in (e.values() if isinstance(e, dict) else e) for x in s]
picked = []; again = []
for name, l in (("series, any", random.sample(series, 30)), ("series, newest", random.sample(new[:150], 15))):
    r = []
    for f in l:
        x = ask("get_series_info", series_id=f["series_id"]); r.append(x); e = eps(x[4])
        if e: picked.append((f, e))
        if len(again) < 12: again.append(ask("get_series_info", series_id=f["series_id"]))
        time.sleep(.5)
    show(name, r); print("   episodes: median", med([len(eps(x[4])) for x in r]), "most", max(len(eps(x[4])) for x in r), "none", sum(not eps(x[4]) for x in r), flush=True)
    slow = sorted(r, key=lambda x: -x[1])[:4]; print("   slowest:", [(round(x[0], 1), round(x[1], 1), round(x[3]), len(eps(x[4]))) for x in slow], flush=True)
show("the same series again", again)
show("films", [ask("get_vod_info", vod_id=f["stream_id"]) for f in random.sample(films, 20)])
# while the big list is on its way, as when an app reads its lists again and somebody opens a series
with ThreadPoolExecutor(2) as ex:
    big = ex.submit(ask, "get_series"); r = []
    for f in random.sample(series, 6): r.append(ask("get_series_info", series_id=f["series_id"]))
    show("series while the list loads", r); print("   the list then took", round(big.result()[1], 1), flush=True)
for f in random.sample(films, 8): look("C", "film", link("movie", f["stream_id"], f.get("container_extension") or "mp4"), f.get("container_extension") or "mp4")
for f, e in random.sample(picked, min(18, len(picked))): x = random.choice(e); look("C", "episode", link("series", x["id"], x.get("container_extension") or "mp4"), x.get("container_extension") or "mp4")
print("\ntitles, failed, median need, median gets, under 1.3x, under 2x, median time to first bytes, worst")
for k in ("film", "episode"):
    r = [x for x in rows if x[1] == k]; ok = [x for x in r if x[5]]
    print(k, len(r), len(r) - len(ok), f"{med([x[5] for x in ok]):.1f} {med([x[6] for x in ok]):.0f}", sum(x[6] < 1.3 * x[5] for x in ok), sum(x[6] < 2 * x[5] for x in ok), f"{med([x[7] for x in ok]):.1f} {max([x[7] for x in ok] or [0]):.1f}")
