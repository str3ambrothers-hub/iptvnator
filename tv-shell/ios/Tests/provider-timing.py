#!/usr/bin/env python3
"""Where the seconds go when a real film starts: the redirect, the film server, and whether the redirected address can be used
again. Prints times and status codes only (the log is public)."""
import importlib.util, os, random, sys, time, urllib.parse, http.client
os.environ["LINKS_FILE"] = "/tmp/links.txt"
spec = importlib.util.spec_from_file_location("probe", os.path.join(os.path.dirname(os.path.abspath(__file__)), "provider-probe.py"))
try: spec.loader.exec_module(importlib.util.module_from_spec(spec))
except SystemExit: pass
UA = "VLC/3.0.20 LibVLC/3.0.20"
def one(url, off):
    t = time.time(); u = urllib.parse.urlsplit(url)
    c = (http.client.HTTPSConnection if u.scheme == "https" else http.client.HTTPConnection)(u.netloc, timeout=30); c.connect(); a = time.time() - t
    c.request("GET", u.path + ("?" + u.query if u.query else ""), headers={"User-Agent": UA, "Range": f"bytes={off}-"}); r = c.getresponse(); b = time.time() - t
    loc = r.getheader("Location"); n = 0
    if r.status in (200, 206): n = len(r.read(1 << 16))
    return c, r.status, loc and urllib.parse.urljoin(url, loc), f"connect {a:.2f} answer {b:.2f} data {time.time()-t:.2f}"
for k, l in enumerate(open("/tmp/links.txt")):
    kind, ext, url = l.split()
    c, st, loc, t = one(url, 0); print(f"[{k} {kind} {ext}] first server {st}: {t}"); c.close()
    if not loc: continue
    c1, st, _, t = one(loc, 0); print(f"    film server {st}: {t}")
    c2, st2, _, t = one(loc, 50_000_000); print(f"    same address again, second connection beside it {st2}: {t}")
    d = len(c1.sock.recv(65536)) if c1.sock else -1; print(f"    first connection still gives data: {d > 0}")
    c2.close(); c1.close(); time.sleep(1)
    c3, st3, _, t = one(loc, 90_000_000); print(f"    same address after closing {st3}: {t}"); c3.close(); time.sleep(1)
