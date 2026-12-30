"""Makes people/<two letters>.tsv: which films and series an actor is in, from Wikidata (CC0: free for any use).
One line each: name, tab, TMDB numbers ("m603 s1399"). A name is in the file of each of its words: "Keanu Reeves" in ke and re.
The app fetches the one file that fits what is typed, and compares its numbers with the viewer's own titles on the phone."""
import collections, concurrent.futures, csv, io, os, sys, threading, time, unicodedata, urllib.parse, urllib.request
OUT = sys.argv[1]; AGENT = os.environ.get("AGENT", "TitleLists/1.0 (https://github.com/str3ambrothers-hub/iptvnator)")
def ask(q):
    for n in range(8):
        wait = 10 * (n + 1)
        try:
            r = urllib.request.Request("https://query.wikidata.org/sparql", data=urllib.parse.urlencode({"query": q}).encode(), headers={"User-Agent": AGENT, "Accept": "text/csv"})
            with urllib.request.urlopen(r, timeout=100) as a: b = a.read().decode()
            if "java." in b[-3000:]: raise OSError("cut off")
            return list(csv.reader(io.StringIO(b)))[1:]
        except Exception as e:
            if getattr(e, "code", 0) == 429: wait = max(wait, int(e.headers.get("Retry-After") or 0) + 1)
            print("again:", type(e).__name__, str(e)[:100], flush=True); time.sleep(wait)
    raise SystemExit("Wikidata did not answer")
def key(s): # as the apps fold a name
    s = "".join(c for c in unicodedata.normalize("NFKD", s.casefold()) if not unicodedata.combining(c))
    return "".join(c if c.isalnum() else " " for c in s.replace("'", "").replace("’", "")).split()
def part(kind, prop, end):
    pick = f'VALUES ?m {{ {" ".join(chr(34) + str(n) + chr(34) for n in range(1, 10))} }}' if end == "" else ""
    keep = "" if end == "" else f'FILTER(STRENDS(?m, "{end}"))'
    return kind, ask(f"""SELECT ?m ?p (SAMPLE(?l) AS ?n) WHERE {{ {pick} ?i wdt:{prop} ?m . {keep} ?i wdt:P161|wdt:P725 ?p .
      ?p rdfs:label ?l FILTER(LANG(?l) IN ("en", "mul")) }} GROUP BY ?m ?p""")
jobs = [("m", "P4947", f"{n:02d}") for n in range(100)] + [("m", "P4947", "")] + [("s", "P4983", f"{n:02d}") for n in range(0, 100)] + [("s", "P4983", "")]
who, names, t0 = collections.defaultdict(set), {}, time.time()
with concurrent.futures.ThreadPoolExecutor(3) as pool:
    for i, (kind, rows) in enumerate(pool.map(lambda j: part(*j), jobs)):
        for m, p, n in rows:
            n = " ".join(n.split())
            if m.isdigit() and int(m) > 0 and key(n): who[p].add((kind, int(m))); names[p] = n
        if i % 25 == 0: print("PART", i, len(rows), f"{time.time() - t0:.0f} s", flush=True)
files = collections.defaultdict(list)
for p, titles in who.items():
    line = names[p] + "\t" + " ".join(k + str(n) for k, n in sorted(titles))
    for w in {w[:2] for w in key(names[p]) if len(w) > 1 and w[:2].isascii()}: files[w].append(line)
os.makedirs(OUT, exist_ok=True)
for w, ls in files.items(): open(f"{OUT}/{w}.tsv", "w", encoding="utf-8").write("\n".join(sorted(ls)) + "\n")
print("COUNT people", len(who), "titles", len({t for s in who.values() for t in s}), "credits", sum(map(len, who.values())), "files", len(files), f"{time.time() - t0:.0f} s")
