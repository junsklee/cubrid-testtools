#!/usr/bin/env python3
"""W panel check: every logged 'predicted write volume N MiB' against the code's formula.
usage: wcheck.py RUNDIR TEST_STATS_SNAPSHOT_GZ [THRESHOLD_MIB]
Formula (Predictor.predict, BuilderTask, ShellScratch.predictedWriteMb):
  conf = 1 - exp(-min(observationCount, sampleCounts.memMean) / 20)
  io   = mean + (max - mean) * (1 - conf) * 0.5   when max > mean   (predictor_peak_blend_io_max)
  t    = round(durationEwmaMs);  when conf < 0.8 both are multiplied by 1 + 0.25 * (1 - conf)
  MiB  = floor(io / 2 * t / 1000)
The simple estimate used for the threshold counts is avgIoMbPerSecMean / 2 * durationEwmaMs / 1000."""
import gzip, io, json, math, re, sys
rd, snap = sys.argv[1], sys.argv[2]
thr = float(sys.argv[3]) if len(sys.argv) > 3 else 200.0
stats = json.load(gzip.open(snap, 'rt', encoding='utf-8'))['tests']
tests = json.load(io.open(rd + '/payload.json', encoding='utf-8'))['tests']
def both(v):
    n = min(v.get('observationCount', 0), (v.get('sampleCounts') or {}).get('memMean', 0))
    conf = 1 - math.exp(-n / 20.0) if n > 0 else 0.0
    mean = v.get('avgIoMbPerSecMean', 0) or 10.0; mx = v.get('maxIoMbPerSec', 0)
    iov = mean + (mx - mean) * max(0.0, min(0.5, (1 - conf) * 0.5)) if mx > mean else mean
    t = round(v.get('durationEwmaMs', 0))
    if conf < 0.8:
        m = 1 + 0.25 * (1 - conf); t = round(t * m); iov *= m
    w = int(iov / 2.0 * 1048576)            # the builder sends bytes per second as a long
    real = int((w / 1048576.0) * (t / 1000.0))
    simple = v.get('avgIoMbPerSecMean', 0) / 2.0 * v.get('durationEwmaMs', 0) / 1000.0
    return real, simple, n
logged = [int(m.group(1)) for m in (re.search(r'predicted write volume (\d+) MiB', l)
          for l in io.open(rd + '/tester-console.log', encoding='utf-8', errors='replace')) if m]
rows = []
for p in tests:
    v = stats.get(p)
    rows.append((p.rsplit('/', 1)[-1][:-3],) + (both(v) if v else (None, None, 0)))
exp = sorted(r[1] for r in rows if r[1] is not None and r[1] > thr)
print('cases %d; logged "stays on the work directory" %d; the formula gives %d above %g MiB' % (len(rows), len(logged), len(exp), thr))
print('logged values equal the formula values, as two sorted lists:', sorted(logged) == exp)
if sorted(logged) != exp:
    print('  only logged:', sorted(set(logged) - set(exp)), ' only formula:', sorted(set(exp) - set(logged)))
print('%-28s %8s %8s %7s %5s' % ('case', 'formula', 'simple', 'ratio', 'runs'))
for c, real, simple, n in sorted(rows, key=lambda r: -(r[1] or -1)):
    if real is None: print('%-28s no statistics' % c); continue
    print('%-28s %8d %8.1f %7.4f %5d%s' % (c, real, simple, real / simple if simple else 0, n, '' if real > thr else '   RAM scratch'))
rat = [r[1] / r[2] for r in rows if r[2]]
print('formula / simple: min %.4f max %.4f' % (min(rat), max(rat)))
