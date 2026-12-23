#!/usr/bin/env python3
"""Per-case seconds and peak process memory in a func45 bench run.
  cases.py HOST_JSONL_GZ EVENTS_JSONL_GZ [top N]
Container seconds = create to destroy; peak rss = largest cgroup total_rss seen in the
one-second host samples for that container (cg.live is keyed by container id prefix)."""
import json, re, sys, zlib
G = 1073741824.0
NAME = re.compile(r'^tester_\w+?_req_\d+_\d+_[0-9a-f]+_[0-9a-f]+_(.+)_(\d+)_\d+$')
def lines(p):
    with open(p, 'rb') as f:
        return zlib.decompressobj(31).decompress(f.read()).decode('utf-8', 'replace').splitlines()
sp = {}
for l in lines(sys.argv[2]):
    try: d = json.loads(l)
    except ValueError: continue
    if d.get('Type') != 'container' or d.get('Action') not in ('create', 'destroy'): continue
    m = NAME.match(d['Actor']['Attributes'].get('name', ''))
    if not m: continue
    s = sp.setdefault(d['Actor']['ID'], {'case': m.group(1)}); s[d['Action']] = d['timeNano'] / 1e9
peak = {}; first = {}
for l in lines(sys.argv[1]):
    try: d = json.loads(l)
    except ValueError: continue
    for k, v in d['cg'].get('live', {}).items():
        r = (v[2] or 0) / G
        if r > peak.get(k, 0): peak[k] = r
def pk(cid):
    for k, v in peak.items():
        if cid.startswith(k) or k.startswith(cid[:12]): return v
    return 0.0
rows = [(s['destroy'] - s['create'], pk(c), s['create'], s['case']) for c, s in sp.items() if 'create' in s and 'destroy' in s]
t0 = min(r[2] for r in rows)
secs = sorted(r[0] for r in rows); pks = sorted(r[1] for r in rows)
print('containers %d; container-seconds %.0f; longest %.0f s; median %.0f s' % (len(rows), sum(secs), secs[-1], secs[len(secs) // 2]))
print('peak rss GiB: sum %.1f; median %.2f; >=0.5: %d; >=1: %d; >=2: %d; max %.1f' % (sum(pks), pks[len(pks) // 2], sum(p >= .5 for p in pks), sum(p >= 1 for p in pks), sum(p >= 2 for p in pks), pks[-1]))
n = int(sys.argv[3]) if len(sys.argv) > 3 else 12
print('largest peak rss:'); 
for r in sorted(rows, key=lambda r: -r[1])[:n]: print('  %5.2f GiB %6.0f s  start %5.0f  %s' % (r[1], r[0], r[2] - t0, r[3]))
print('longest:')
for r in sorted(rows, key=lambda r: -r[0])[:6]: print('  %5.2f GiB %6.0f s  start %5.0f  %s' % (r[1], r[0], r[2] - t0, r[3]))
