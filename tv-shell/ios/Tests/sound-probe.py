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


# Live channels in pieces (HLS), as a phone gets them: which sound they carry, and whether it changes while they run.
def get(url, limit=40 << 20):
    for _ in range(6):
        u = urllib.parse.urlsplit(url); c = (http.client.HTTPSConnection if u.scheme == "https" else http.client.HTTPConnection)(u.netloc, timeout=20)
        c.request("GET", u.path + ("?" + u.query if u.query else ""), headers={"User-Agent": UA, "Accept-Encoding": "identity"}); r = c.getresponse()
        if r.status in (301, 302, 303, 307, 308): url = urllib.parse.urljoin(url, r.getheader("Location") or ""); c.close(); continue
        b = r.read(limit); c.close(); return r.status, b, url
    return 0, b"", url
def pieces(url):
    st, b, at = get(url)
    if st != 200: return st, [], at, 0, ""
    t = b.decode("utf-8", "replace")
    if "#EXT-X-STREAM-INF" in t:
        v = [l for l in t.splitlines() if l and l[0] != "#"]; extra = " groups:" + str(len(re.findall(r"TYPE=AUDIO", t))) if "TYPE=AUDIO" in t else ""
        r = pieces(urllib.parse.urljoin(at, v[0])); return r[0], r[1], r[2], r[3], extra + r[4]
    seq = int((re.search(r"MEDIA-SEQUENCE:(\d+)", t) or [0, 0])[1]); out = []; cut = False
    for l in t.splitlines():
        if l.startswith("#EXT-X-DISCONTINUITY") and "SEQ" not in l: cut = True
        elif l and l[0] != "#": out.append((seq + len(out), urllib.parse.urljoin(at, l), cut)); cut = False
    return st, out, at, float((re.search(r"TARGETDURATION:(\d+)", t) or [0, 0])[1]), ""
def sound(b):
    """Codec, profile, rate, channels of every sound in a piece, how long sound and picture are, and how loud."""
    f = tempfile.NamedTemporaryFile(suffix=".ts", delete=False); f.write(b); f.close()
    try:
        r = subprocess.run(["ffprobe", "-v", "error", "-show_entries", "stream=codec_type,codec_name,profile,sample_rate,channels,start_time,duration,id,codec_tag_string:stream_tags=language", "-of", "json", f.name], capture_output=True, text=True, timeout=60)
        x = json.loads(r.stdout or "{}").get("streams", []); au = [a for a in x if a.get("codec_type") == "audio"]; v = next((a for a in x if a.get("codec_type") == "video"), {})
        l = subprocess.run(["ffmpeg", "-hide_banner", "-nostats", "-i", f.name, "-map", "0:a:0", "-af", "volumedetect", "-f", "null", "-"], capture_output=True, text=True, timeout=60).stderr
        m = re.search(r"mean_volume: (-?[\d.]+|-inf)", l); loud = m[1] if m else "none"
        bad = len(re.findall(r"rror|nvalid|orrupt", l))
        return [f"{a.get('codec_name')}/{a.get('profile')}/{a.get('sample_rate')}/{a.get('channels')}" for a in au], [a.get("id") for a in au], [(a.get("tags") or {}).get("language", "-") for a in au], tuple(round(float(q.get("duration") or 0), 1) for q in (au[:1] + [{}])[:1] + [v]), loud, bad, v.get("codec_name")
    finally: os.unlink(f.name)
MODE = os.environ.get('MODE', 'many')
random.seed(61); cats = {str(c.get("category_id")): c.get("category_name") or "" for c in api(base, action="get_live_categories")}
live = [c for c in api(base, action="get_live_streams") if c.get("stream_id")]
eng = [c for c in live if re.search(r"(?i)\b(US|USA|CA|CAN|CANADA|UK|EN|ENGLISH)\b", cats.get(str(c.get("category_id")), "")) and "#" not in (c.get("name") or "")]
print("channels", len(live), "English groups", len(eng), flush=True)
def m3u(c): return f"{base}/live/{urllib.parse.quote(USER, safe='')}/{urllib.parse.quote(PASS, safe='')}/{c['stream_id']}.m3u8"
count = collections.Counter(); good = []; T0 = time.time()
for c in random.sample(eng, min(110, len(eng))):
    if time.time() - T0 > 540 or MODE == 'long' and len(good) >= 4: break
    try:
        st, l, at, dur, extra = pieces(m3u(c))
        if not l: count[f"no list, HTTP {st}"] += 1; time.sleep(1.5); continue
        b = b"".join(get(u)[1] for _, u, _ in l[-2:]); a = sound(b)
        k = " + ".join(a[0]) or "NO SOUND TRACK"; count[k] += 1; quiet = a[4] in ("none", "-inf") or (a[4] != "none" and float(a[4]) < -60)
        if quiet or len(a[0]) != 1 or not k.startswith("aac"): print("  ", k, "| ids", a[1], a[2], "| sound, picture", a[3], "s | loud", a[4], "| errors", a[5], "|", a[6], "| pieces of", dur, extra, flush=True)
        if a[0]: good.append(c)
    except Exception as e: count["ERR " + clean(e)] += 1
    time.sleep(1.5)
print("\nsounds:"); [print("  ", n, k) for k, n in count.most_common()]; sys.stdout.flush()
# three to five channels for a while: every piece, does the sound change?
for n, c in enumerate(good[:4] if MODE == 'long' else []):
    seen = set(); last = None; t = time.time(); changes = []; cuts = 0; parts = 0; short = 0; holes = 0; top = None; quiet = 0
    while time.time() - t < 270:
        try: st, l, at, dur, extra = pieces(m3u(c))
        except Exception as e: changes.append(clean(e)); time.sleep(4); continue
        for q, u, cut in l:
            if q in seen: continue
            if top is not None and q > top + 1: holes += 1
            seen.add(q); top = max(top or q, q); cuts += cut
            try: st2, b, _ = get(u)
            except Exception as e: changes.append("piece " + clean(e)); continue
            if st2 != 200: changes.append(f"piece HTTP {st2}"); continue
            a = sound(b); parts += 1; now = (tuple(a[0]), tuple(a[1]))
            if a[3][1] > 1 and a[3][0] < a[3][1] - 1: short += 1
            quiet += a[4] in ("none", "-inf")
            if last and now != last: changes.append(f"after {time.time() - t:.0f} s{' at a cut' if cut else ', NO cut marked'}: {last} -> {now}")
            last = now
        time.sleep(max(2, dur / 2))
    print(f"watched {n + 1}: {parts} pieces, {cuts} cuts, {holes} holes, {short} with too little sound, {quiet} silent | {last} | changes {len(changes)}: {changes[:6]}", flush=True)
