#!/usr/bin/env python3
"""Memory of func45 bench runs over the time containers were live, GiB.
  memsum.py LABEL=HOST_JSONL_GZ ...
base = MemAvailable just before the first container; rss/cache = sums over live containers
(cgroup total_rss, total_cache); rss+zram adds the RAM device's memory."""
import json, sys, zlib
G = 1073741824.0
def load(p):
    txt = zlib.decompressobj(31).decompress(open(p, 'rb').read()).decode('utf-8', 'replace')
    o = []
    for l in txt.splitlines():
        try: o.append(json.loads(l))
        except ValueError: pass
    return o
sm = lambda s, i: sum((v[i] or 0) for v in s['cg']['live'].values()) / G
print('run    base rssMax rssMed rss+zramMax cacheMed availMin atSec secsBelow8 swapFreeMin')
for a in sys.argv[1:]:
    lab, p = a.split('=', 1); S = load(p)
    t0 = next(s['t'] for s in S if s['cg'].get('n'))
    base = [s for s in S if s['t'] < t0][-1]['mem']['MemAvailable'] / G
    R = [s for s in S if s['cg'].get('n')]
    rss = [sm(s, 2) for s in R]; ca = sorted(sm(s, 3) for s in R)
    rz = [r + s['zram'][2] / G for r, s in zip(rss, R)]
    am = min(R, key=lambda s: s['mem']['MemAvailable'])
    print('%-5s %5.1f %6.1f %6.1f %11.1f %8.1f %8.1f %5.0f %10d %11.1f' % (lab, base, max(rss), sorted(rss)[len(rss) // 2], max(rz), ca[len(ca) // 2], am['mem']['MemAvailable'] / G, am['t'] - t0, sum(1 for s in R if s['mem']['MemAvailable'] < 8 * G), min(s['mem']['SwapFree'] for s in R) / G))
