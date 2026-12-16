#!/usr/bin/env python3
"""Attribute RAM-device memory to cases in a multi-slot func45 run: the fall of mem_used in the
seconds after each container is destroyed (its scratch layer is deleted then).
  drops45.py HOST_JSONL_GZ EVENTS_JSONL_GZ [min MiB]"""
import bisect, json, re, sys, zlib
MIB = 1048576.0
NAME = re.compile(r'^tester_\w+?_req_\d+_\d+_[0-9a-f]+_[0-9a-f]+_(.+)_(\d+)_\d+$')
def lines(p):
    with open(p, 'rb') as f:
        return zlib.decompressobj(31).decompress(f.read()).decode('utf-8', 'replace').splitlines()
T, U, O = [], [], []
for l in lines(sys.argv[1]):
    try: d = json.loads(l)
    except ValueError: continue
    if 'zram' in d: T.append(d['t']); U.append(d['zram'][2] / MIB); O.append(d['zram'][0] / MIB)
spans = {}
for l in lines(sys.argv[2]):
    try: d = json.loads(l)
    except ValueError: continue
    if d.get('Type') != 'container': continue
    n = d['Actor']['Attributes'].get('name', ''); m = NAME.match(n)
    if not m: continue
    s = spans.setdefault(n, {'case': m.group(1)}); s[d['Action']] = d['timeNano'] / 1e9
mn = float(sys.argv[3]) if len(sys.argv) > 3 else 100
rows = []
for s in spans.values():
    if 'destroy' not in s or 'create' not in s: continue
    i = bisect.bisect_left(T, s['destroy'])
    if i < 3 or i + 8 >= len(T): continue
    before = max(U[i - 3:i + 1]); after = min(U[i:i + 8])
    ob = max(O[i - 3:i + 1]); oa = min(O[i:i + 8])
    others = sum(1 for v in spans.values() if v is not s and abs(v.get('destroy', -99) - s['destroy']) < 6)
    rows.append((before - after, ob - oa, s['destroy'] - s['create'], s['destroy'] - T[0], others, s['case']))
rows.sort(reverse=True)
print('%9s %9s %8s %7s %s' % ('used fall', 'orig fall', 'seconds', 'at s', 'case (other containers destroyed within 6 s)'))
for r in rows:
    if r[0] >= mn: print('%9.0f %9.0f %8.1f %7.0f %s (%d)' % (r[0], r[1], r[2], r[3], r[5], r[4]))
print('finished cases %d; with a fall >= %.0f MiB: %d' % (len(rows), mn, sum(1 for r in rows if r[0] >= mn)))
