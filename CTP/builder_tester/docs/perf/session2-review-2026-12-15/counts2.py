#!/usr/bin/env python3
"""Threshold counts with the estimate the code really uses (see wcheck.py), beside the simple one.
usage: counts2.py WRITE_VOLUME_CSV TEST_STATS_SNAPSHOT_GZ [THRESHOLD ...]"""
import csv, gzip, json, math, sys
cases = {}
for r in csv.DictReader(open(sys.argv[1], encoding='utf-8')):
    def num(k):
        try: return float(r[k])
        except (ValueError, KeyError): return None
    cases[r['case']] = {'w': num('prod1214_write_GiB') or 0.0, 's': num('prod1214_seconds') or 0.0}
stats = json.load(gzip.open(sys.argv[2], 'rt', encoding='utf-8'))['tests']
thrs = [float(x) for x in sys.argv[3:]] or [8192, 4096, 3072, 2500, 2048, 2000, 1900, 1800, 1500, 1024]
def est(v):
    n = min(v.get('observationCount', 0), (v.get('sampleCounts') or {}).get('memMean', 0))
    if v.get('observationCount', 0) == 0:
        return int(5.0 * 30.0), 0.0, 0, 'bootstrap'       # 10 MB/s / 2 x 30 s defaults
    conf = 1 - math.exp(-n / 20.0) if n > 0 else 0.0
    m0 = v.get('avgIoMbPerSecMean', 0); mean = m0 if m0 > 0 else 10.0; mx = v.get('maxIoMbPerSec', 0)
    iov = mean + (mx - mean) * max(0.0, min(0.5, (1 - conf) * 0.5)) if mx > mean else mean
    d = v.get('durationEwmaMs', 0)
    t = round(d) if d > 0 else (round(v.get('durationP50Ms', 0)) or 30000)
    if conf < 0.8:
        m = 1 + 0.25 * (1 - conf); t = round(t * m); iov *= m
    real = int((int(iov / 2.0 * 1048576) / 1048576.0) * (t / 1000.0))
    return real, m0 / 2.0 * d / 1000.0, n, ('default rate' if m0 <= 0 else ('few runs' if conf < 0.8 else ''))
nostat = 0
for p, c in cases.items():
    v = stats.get(p)
    if v is None: nostat += 1; c['real'] = c['simple'] = None; c['n'] = 0; c['why'] = 'no statistics'; continue
    c['real'], c['simple'], c['n'], c['why'] = est(v)
tw = sum(c['w'] for c in cases.values()); ts = sum(c['s'] for c in cases.values())
print('suite: %d cases, %.0f GiB written, %.0f case-seconds (production, 14 December); without statistics %d' % (len(cases), tw, ts, nostat))
print('cases with fewer than 33 runs (confidence under 0.8: estimate raised up to 1.56x): %d; learned rate 0 (10 MB/s default used): %d'
      % (sum(1 for c in cases.values() if c['why'] == 'few runs'), sum(1 for c in cases.values() if c['why'] == 'default rate')))
g10 = [p for p, c in cases.items() if c['w'] >= 10]; g5 = [p for p, c in cases.items() if c['w'] >= 5]
print('%9s | %-44s | %-44s | %s' % ('threshold', 'code formula: on disk, >=10 GiB, >=5 GiB, volume, case-s', 'simple estimate: the same', 'moved by the formula (to disk / to RAM)'))
for thr in thrs:
    out = []
    for key in ('real', 'simple'):
        k = set(p for p, c in cases.items() if c[key] is not None and c[key] > thr)
        out.append((k, '%5d  %2d/%d  %2d/%d  %3.0f%%  %3.0f%%' % (len(k), sum(1 for p in g10 if p in k), len(g10), sum(1 for p in g5 if p in k), len(g5),
                    100 * sum(cases[p]['w'] for p in k) / tw, 100 * sum(cases[p]['s'] for p in k) / ts)))
    a, b = out[0][0], out[1][0]
    print('%9d | %-44s | %-44s | +%d / -%d' % (thr, out[0][1], out[1][1], len(a - b), len(b - a)))
thr = 1900.0
a = [p for p, c in cases.items() if c['real'] is not None and c['real'] > thr and not (c['simple'] > thr)]
print('\nat %d: cases the code keeps on disk that the simple estimate left on the RAM device: %d' % (thr, len(a)))
for p in sorted(a, key=lambda p: -cases[p]['real'])[:40]:
    c = cases[p]
    print('  formula %6d  simple %7.1f  runs %4d  written %5.1f GiB  %5.0f s  %-12s %s' % (c['real'], c['simple'], c['n'], c['w'], c['s'], c['why'], p[-58:]))
b = [p for p, c in cases.items() if c['simple'] is not None and c['simple'] > thr and not (c['real'] is not None and c['real'] > thr)]
print('the other way: %d' % len(b))
for p in b[:10]:
    c = cases[p]; print('  formula %6d  simple %7.1f  %s' % (c['real'], c['simple'], p[-58:]))
