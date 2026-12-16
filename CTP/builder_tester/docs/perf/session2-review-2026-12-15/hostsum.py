#!/usr/bin/env python3
"""One line per func45 bench run from its host samples (hostmon.py, one a second).
  hostsum.py LABEL=HOST_JSONL_GZ ...
cores busy = (user+nice+system+irq+softirq) jiffies / 100 per second; iowait the same way."""
import json, sys, zlib
MIB = 1048576.0
def load(p):
    with open(p, 'rb') as f:
        txt = zlib.decompressobj(31).decompress(f.read()).decode('utf-8', 'replace')
    out = []
    for l in txt.splitlines():
        try: out.append(json.loads(l))
        except ValueError: pass
    return out
print('%-12s %7s %6s %6s %9s %9s %9s %9s %9s %8s %8s' % ('run', 'seconds', 'busy', 'iowait', 'availMin', 'availMed', 'zramMax', 'zramMean', 'swapOutMiB', 'wrGiB', 'liveMax'))
for a in sys.argv[1:]:
    lab, p = a.split('=', 1); S = load(p)
    a0, a1 = S[0], S[-1]; dt = a1['t'] - a0['t']
    c0, c1 = a0['cpu'], a1['cpu']
    busy = sum(c1[i] - c0[i] for i in (0, 1, 2, 5, 6)) / 100.0 / dt
    iow = (c1[4] - c0[4]) / 100.0 / dt
    av = sorted(s['mem']['MemAvailable'] / MIB for s in S)
    z = [s['zram'][2] / MIB for s in S if 'zram' in s] or [0]
    swo = (a1['vm']['pswpout'] - a0['vm']['pswpout']) * 4096 / MIB
    wr = (a1['vda'][6] - a0['vda'][6]) * 512 / MIB / 1024
    live = max(s['cg'].get('n') or 0 for s in S)
    print('%-12s %7.0f %6.2f %6.2f %9.0f %9.0f %9.0f %9.0f %9.0f %8.1f %8d' % (lab, dt, busy, iow, av[0], av[len(av) // 2], max(z), sum(z) / len(z), swo, wr, live))
