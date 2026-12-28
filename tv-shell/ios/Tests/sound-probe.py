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

def streams(url):
    r = subprocess.run(["ffprobe", "-v", "error", "-user_agent", UA, "-rw_timeout", "25000000", "-show_entries", "stream=codec_type,codec_name,profile,width,height,pix_fmt,level,channels,sample_rate,color_transfer,r_frame_rate:stream_tags=language:stream_disposition=default:stream_side_data=side_data_type,dv_profile", "-of", "json", url], capture_output=True, text=True, timeout=120)
    try: return json.loads(r.stdout).get("streams", [])
    except Exception: return []

def word(x):
    return " ".join(str(x[k]) for k in ("codec_name", "profile", "level", "width", "height", "pix_fmt", "channels", "sample_rate", "color_transfer", "r_frame_rate") if x.get(k) not in (None, "unknown")) + "".join(" DV%s" % d["dv_profile"] for d in x.get("side_data_list", []) if d.get("dv_profile") is not None) + (" [%s]" % x["tags"]["language"] if x.get("tags", {}).get("language") else "") + (" default" if x.get("disposition", {}).get("default") else "")

link = lambda kind, i, ext: f"{base}/{kind}/{urllib.parse.quote(USER, safe='')}/{urllib.parse.quote(PASS, safe='')}/{i}.{ext}"
films = [f for f in api(base, action="get_vod_streams") if f.get("stream_id")]
print(len(films), "films")

def label(name):
    w = re.findall(r"[a-z0-9]+", (name or "").lower())
    for n in (1, 2):
        for k in range(len(w) - n + 1):
            l = WANT.get(hashlib.sha256(" ".join(w[k:k + n]).encode()).hexdigest()[:16])
            if l: return l
hits = sorted(((label(f.get("name")), f) for f in films if label(f.get("name"))), key=lambda x: x[0])
print("== the four", collections.Counter(l for l, _ in hits))
for l, f in hits[:30]:
    y = re.findall(r"(?:19|20)\d\d", f.get("name") or ""); ext = f.get("container_extension") or "mp4"; u = link("movie", f["stream_id"], ext)
    try: st = streams(u)
    except Exception as e: print(l, clean(e)); continue
    print(f"{l} year {y[-1] if y else '-'} words {len(re.findall('[a-z0-9]+', (f.get('name') or '').lower()))} .{ext}", "NO ANSWER" if not st else "")
    for x in st:
        if x.get("codec_type") in ("video", "audio"): print("     ", x["codec_type"], word(x))
    if st:
        try:
            for m in ("0:v:0", "0:a:0"):
                d = subprocess.run(["ffmpeg", "-v", "error", "-user_agent", UA, "-rw_timeout", "25000000", "-ss", "300", "-t", "8", "-i", u, "-map", m, "-f", "null", "-"], capture_output=True, text=True, timeout=150)
                print("      8 s from minute 5,", m, "exit", d.returncode, "complaints", len(d.stderr.splitlines()))
        except Exception as e: print("      ", clean(e))

def survey(name, urls):
    c, only, v, bad = collections.Counter(), collections.Counter(), collections.Counter(), 0
    for u in urls:
        try: st = streams(u)
        except Exception: st = []
        a = [x.get("codec_name", "?") for x in st if x.get("codec_type") == "audio"]
        if not st: bad += 1; continue
        c[(a or ["none"])[0]] += 1; only["+".join(sorted(set(a))) or "none"] += 1
        for x in [x for x in st if x.get("codec_type") == "video" and x.get("codec_name") not in ("mjpeg", "png")][:1]: v[f"{x.get('codec_name')} {x.get('pix_fmt')} {'4K' if (x.get('width') or 0) > 2000 else 'HD'}"] += 1
    print(f"== {name}: first sound {dict(c)} | all sounds {dict(only)} | picture {dict(v)} | no answer {bad}", flush=True)
random.seed(7)
fl = lambda fs: [link("movie", f["stream_id"], f.get("container_extension") or "mp4") for f in fs]
new = sorted(films, key=lambda f: int(f.get("added") or 0), reverse=True)
survey("newest 40 films", fl(new[:400:10])); survey("any 60 films", fl(random.sample(films, 60)))
eps = []
for s in random.sample(api(base, action="get_series"), 40):
    try:
        e = api(base, action="get_series_info", series_id=s["series_id"]).get("episodes") or {}
        e = [x for l in (e.values() if isinstance(e, dict) else e) for x in l]
        if e: x = random.choice(e); eps.append(link("series", x["id"], x.get("container_extension") or "mp4"))
    except Exception: pass
survey("episodes", eps[:35])
