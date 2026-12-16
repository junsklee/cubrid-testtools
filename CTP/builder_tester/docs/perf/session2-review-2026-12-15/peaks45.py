#!/usr/bin/env python3
"""Which cases were alive when the RAM device's memory was high, in a func45 bench run.
  peaks45.py HOST_JSONL_GZ EVENTS_JSONL_GZ [threshold MiB]"""
import gzip, json, re, sys, zlib
MIB = 1048576.0
NAME = re.compile(r'^tester_\w+?_req_\d+_\d+_[0-9a-f]+_[0-9a-f]+_(.+)_(\d+)_\d+$')
def lines(p):
    d = zlib.decompressobj(31); buf = b''
    with open(p, 'rb') as f:
        buf = d.decompress(f.read())
    return buf.decode('utf-8', 'replace').splitlines()
thr = float(sys.argv[3]) if len(sys.argv) > 3 else 500
S = []
for l in lines(sys.argv[1]):
    try: d = json.loads(l)
    except ValueError: continue
    if 'zram' in d: S.append((d['t'], d['zram'][0] / MIB, d['zram'][1] / MIB, d['zram'][2] / MIB, d['zram'][4] / MIB, d['mem']['MemAvailable'] / MIB, d['mem']['SwapFree'] / MIB, d['cg'].get('n')))
spans = {}
for l in lines(sys.argv[2]):
    try: d = json.loads(l)
    except ValueError: continue
    if d.get('Type') != 'container': continue
    n = d['Actor']['Attributes'].get('name', ''); m = NAME.match(n)
    if not m: continue
    s = spans.setdefault(n, {'case': m.group(1)}); s[d['Action']] = d['timeNano'] / 1e9
print('samples %d  %.0f s   used MiB: max %.0f  mean %.0f  median %.0f   maxUsedEver %.0f   minAvail %.0f MiB  swapFree %.0f -> %.0f' % (
    len(S), S[-1][0] - S[0][0], max(s[3] for s in S), sum(s[3] for s in S) / len(S), sorted(s[3] for s in S)[len(S) // 2], S[-1][4], min(s[5] for s in S), S[0][6], S[-1][6]))
for lim in (250, 500, 1000, 2000, 3000):
    print('  seconds above %d MiB: %d' % (lim, sum(1 for s in S if s[3] > lim)))
# episodes above threshold
ep = []; cur = None
for s in S:
    if s[3] > thr:
        if cur is None: cur = [s[0], s[0], s]
        cur[1] = s[0]
        if s[3] > cur[2][3]: cur[2] = s
    elif cur: ep.append(cur); cur = None
if cur: ep.append(cur)
print('episodes above %.0f MiB: %d' % (thr, len(ep)))
import collections
cnt = collections.Counter()
for a, b, pk in ep:
    alive = sorted(v['case'] for v in spans.values() if v.get('create', 9e99) <= pk[0] and v.get('destroy', 9e99) >= pk[0])
    born = sorted(v['case'] for v in spans.values() if a - 40 <= v.get('create', 0) <= pk[0])
    for c in alive: cnt[c] += 1
    print('%.0f +%3.0fs peak used %5.0f MiB orig %5.0f compr %5.0f  alive: %s' % (a - S[0][0], b - a, pk[3], pk[1], pk[2], ' '.join(alive)))
