#!/usr/bin/env python3
"""Start-up memory of func45 bench runs: one line every STEP seconds for the first N seconds.
  startup.py N STEP LABEL=HOST_JSONL_GZ ...
Columns in GiB: avail = MemAvailable, rss/cache/shmem/swap = sums over live containers,
zram = device memory used, hCached/hShmem = host Cached and Shmem, swFree = host SwapFree."""
import json, sys, zlib
G = 1073741824.0
def load(p):
    with open(p, 'rb') as f:
        txt = zlib.decompressobj(31).decompress(f.read()).decode('utf-8', 'replace')
    out = []
    for l in txt.splitlines():
        try: out.append(json.loads(l))
        except ValueError: pass
    return out
N, STEP = int(sys.argv[1]), int(sys.argv[2])
for a in sys.argv[3:]:
    lab, p = a.split('=', 1); S = load(p)
    t0 = next((s['t'] for s in S if s['cg'].get('n')), S[0]['t'])
    print('%s (first container at sample t0)' % lab)
    print('%5s %3s %6s %6s %6s %6s %6s %6s %7s %7s %6s %5s' % ('t', 'n', 'avail', 'rss', 'cache', 'shmem', 'swap', 'zram', 'hCached', 'hShmem', 'swFree', 'busy'))
    last = None; prev = None
    for s in S:
        t = s['t'] - t0
        if t < -3 or t > N: prev = s; continue
        if last is not None and t - last < STEP: continue
        last = t
        lv = s['cg'].get('live', {}).values()
        sm = lambda i: sum(v[i] for v in lv) / G
        busy = 0
        if prev is not None and s['t'] > prev['t']:
            busy = sum(s['cpu'][i] - prev['cpu'][i] for i in (0, 1, 2, 5, 6)) / 100.0 / (s['t'] - prev['t'])
        prev = s
        m = s['mem']
        print('%5.0f %3d %6.1f %6.1f %6.1f %6.1f %6.1f %6.2f %7.1f %7.1f %6.1f %5.1f' % (t, s['cg'].get('n') or 0, m['MemAvailable'] / G, sm(2), sm(3), sm(5), sm(4), s.get('zram', [0, 0, 0])[2] / G, m['Cached'] / G, m['Shmem'] / G, m['SwapFree'] / G, busy))
