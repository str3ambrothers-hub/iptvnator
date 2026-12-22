#!/usr/bin/env python3
"""Checks real films and episodes of the test account (TEST_USER / TEST_PASS) against the iPhone app's .mkv code, on Linux.
The log is public: it prints only counts, formats, http status codes and times. Never titles, ids, addresses or the login."""
import collections, ctypes, json, os, random, re, subprocess, sys, time, urllib.parse, http.client, tempfile

ROOT = os.path.dirname(os.path.abspath(__file__)); REPO = os.path.join(ROOT, "../../..")
USER, PASS = os.environ["TEST_USER"].strip(), os.environ["TEST_PASS"].strip()
src = open(os.path.join(REPO, "libs/shared/interfaces/src/lib/xtream-server-failover.ts")).read()
SERVERS = re.findall(r"STREAMBROS_(?:MAIN|BACKUP)_SERVER = '([^']+)'", src)
UA = "VLC/3.0.20 LibVLC/3.0.20"
lib = ctypes.CDLL(sys.argv[1] if len(sys.argv) > 1 else None)
READ = ctypes.CFUNCTYPE(ctypes.c_int64, ctypes.c_void_p, ctypes.c_int64, ctypes.POINTER(ctypes.c_uint8), ctypes.c_int64)
if len(sys.argv) > 1:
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
        d = api(b); ui = d.get("user_info", {})
        print(f"server {i}: auth {ui.get('auth')} status {ui.get('status')} connections {ui.get('active_cons')}/{ui.get('max_connections')} formats {ui.get('allowed_output_formats')}")
        if str(ui.get("auth")) == "1" and base is None: base = b
    except Exception as e: print(f"server {i}: no answer ({clean(e)})")
if not base: sys.exit("no working server for this login from here")
vod = api(base, action="get_vod_streams"); print("films", len(vod), collections.Counter(str(v.get("container_extension")) for v in vod).most_common(8))
ser = api(base, action="get_series"); print("series", len(ser))
random.seed(int(time.time())); newest = sorted(vod, key=lambda v: int(v.get("added") or 0), reverse=True)
pick = newest[:6] + random.sample(vod, min(8, len(vod)))
if os.environ.get("NEWEST_MKV"): pick = [v for v in newest if v.get("container_extension") == "mkv"][:int(os.environ["NEWEST_MKV"])]; ser = []
jobs = [("film", v["stream_id"], v.get("container_extension")) for v in pick]
kinds = collections.Counter()
for v in random.sample(ser, min(10, len(ser))):
    try:
        e = api(base, action="get_series_info", series_id=v["series_id"]).get("episodes") or {}
        eps = [x for s in (e.values() if isinstance(e, dict) else e) for x in s]
        kinds.update(str(x.get("container_extension")) for x in eps)
        if eps: x = random.choice(eps); jobs.append(("series", x["id"], x.get("container_extension")))
    except Exception as x: print("series info failed", clean(x))
print("episodes of those series", kinds.most_common(6))
if os.environ.get("LINKS_FILE"):  # for the simulator test: a few of each kind, written to a file on the build machine only
    jobs = jobs + [j for j in jobs if j[2] == "mkv"][:1]
    want = {("film", "mkv"): 4, ("film", "mp4"): 2, ("series", "mkv"): 3, ("series", "mp4"): 1}

    with open(os.environ["LINKS_FILE"], "w") as o:
        for kind, sid, ext in jobs:
            if want.get((kind, ext), 0) > 0:
                want[(kind, ext)] -= 1; o.write(f"{kind} {ext} {base.rstrip('/')}/{'movie' if kind == 'film' else 'series'}/{USER}/{PASS}/{sid}.{ext}\n")
    sys.exit(0)
good = 0
for k, (kind, sid, ext) in enumerate(jobs):
    url = f"{base.rstrip('/')}/{'movie' if kind == 'film' else 'series'}/{USER}/{PASS}/{sid}.{ext}"; tag = f"[{k} {kind} {ext}]"
    try:
        if ext == "mkv": good += bool(check_mkv(url, tag))
        else:
            c, r, ch = connect(url, 0); h = r.read(16); print(f"{tag} http {'>'.join(ch)} type {r.getheader('Content-Type')} range {bool(r.getheader('Content-Range'))} starts {h[4:12]!r}"); c.close()
            time.sleep(1); info, errs = probe_file(url, ("-user_agent", UA)); print(f"{tag}   {info}"); good += bool(info)
    except Exception as e: print(f"{tag} FAILED {clean(e)}")
    sys.stdout.flush(); time.sleep(1.5)
print(f"RESULT {good} of {len(jobs)} fine")
