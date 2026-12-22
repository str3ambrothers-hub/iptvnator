#!/usr/bin/env python3
"""How fast the film server sends the newest .mkv films, compared with what the film needs. Prints speeds only (public log)."""
import importlib.util, os, time
os.environ["LINKS_FILE"] = "/tmp/links.txt"
spec = importlib.util.spec_from_file_location("probe", os.path.join(os.path.dirname(os.path.abspath(__file__)), "provider-probe.py"))
m = importlib.util.module_from_spec(spec)
try: spec.loader.exec_module(m)
except SystemExit: pass
def rate(url, off, secs=12, label=""):
    c, r, ch = m.connect(url, off); t = time.time(); n = 0; marks = []
    try:
        while time.time() - t < secs and n < 120 << 20:
            d = r.read(1 << 18)
            if not d: break
            n += len(d)
            if len(marks) < 4 and time.time() - t > (len(marks) + 1) * 2: marks.append(f"{n*8/1e6/(time.time()-t):.0f}")
    except Exception as e: marks.append(m.clean(e))
    dt = time.time() - t; print(f"   {label}: {n*8/1e6/dt:.1f} Mbit/s over {dt:.1f} s ({n>>20} MB, every 2 s: {marks})", flush=True); return c, r
mk = [v for v in m.newest if v.get("container_extension") == "mkv"][:4]
for k, v in enumerate(mk):
    url = f"{m.base.rstrip('/')}/movie/{m.USER}/{m.PASS}/{v['stream_id']}.mkv"
    c, r, ch = m.connect(url, 0); size = int((r.getheader("Content-Range") or "/0").split("/")[-1])
    print(f"[{k}] {size/1e9:.1f} GB", flush=True)
    # as the app: read 24 MB, stop reading for 10 s, then go on with the same connection
    t = time.time(); r.read(24 << 20); print(f"   first 24 MB in {time.time()-t:.1f} s"); time.sleep(10)
    t = time.time(); n = 0
    try:
        c.sock.settimeout(15)
        while time.time() - t < 10 and n < 60 << 20: n += len(r.read(1 << 18))
        print(f"   after a 10 s pause: {n*8/1e6/(time.time()-t):.1f} Mbit/s")
    except Exception as e: print("   after a 10 s pause:", m.clean(e), f"{n>>20} MB")
    c.close(); time.sleep(1)
    c, r = rate(url, size // 2, 10, "from the middle"); c.close(); time.sleep(1)
