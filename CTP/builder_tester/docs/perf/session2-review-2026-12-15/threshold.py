#!/usr/bin/env python3
"""Which shell_scratch_max_case_write_mb keeps the RAM device under its limit in the full suite?
  threshold.py WRITE_VOLUME_CSV TEST_STATS_SNAPSHOT_GZ RUNDIR [RUNDIR ...]
RUNDIR holds host.jsonl.gz and events.jsonl.gz of a RAM-scratch run on func45.
1. device memory released when a case's container is destroyed (as drops45.py), against the
   case's written volume in production and against the switch's estimate;
2. a 16-slot longest-first replay of the 3,835 cases: device memory = sum over live cases that
   the threshold leaves on the device."""
import bisect, collections, csv, gzip, heapq, json, re, sys, zlib
MIB = 1048576.0
NAME = re.compile(r'^tester_\w+?_req_\d+_\d+_[0-9a-f]+_[0-9a-f]+_(.+)_(\d+)_\d+$')

def lines(p):
    with open(p, 'rb') as f:
        return zlib.decompressobj(31).decompress(f.read()).decode('utf-8', 'replace').splitlines()

cases = {}
for r in csv.DictReader(open(sys.argv[1], encoding='utf-8')):
    def num(k):
        try: return float(r[k])
        except (ValueError, KeyError): return None
    cases[r['case']] = {'w': num('prod1214_write_GiB'), 's': num('prod1214_seconds'), 'm': num('prod1214_peak_mem_GiB'),
                        'w16': num('P16_write_GiB'), 's16': num('P16_seconds')}
stats = json.load(gzip.open(sys.argv[2], 'rt', encoding='utf-8'))['tests']
noest = 0
for p, c in cases.items():
    v = stats.get(p)
    if v is None: noest += 1; c['est'] = None; c['dur'] = None; continue
    c['est'] = v.get('avgIoMbPerSecMean', 0) / 2.0 * v.get('durationEwmaMs', 0) / 1000.0
    c['dur'] = v.get('durationEwmaMs', 0) / 1000.0
print('cases %d, without statistics (no estimate, would use the RAM scratch) %d' % (len(cases), noest))

byname = collections.defaultdict(list); dotted = {}
for p in cases:
    byname[p.rsplit('/', 1)[-1][:-3]].append(p)
    dotted['.'.join(x for x in p[:-3].split('/')[1:] if x != 'cases')] = p
def path_of(cn):
    s = byname.get(cn)
    if s and len(s) == 1: return s[0]
    c = [d for d in dotted if cn == d or cn.endswith('_' + d) or cn.endswith(d)]
    return dotted[max(c, key=len)] if c else None

# 1. device memory released per case
obs = collections.defaultdict(list)   # path -> [(fall MiB, others, run)]
for rd in sys.argv[3:]:
    T, U = [], []
    for l in lines(rd + '/host.jsonl.gz'):
        try: d = json.loads(l)
        except ValueError: continue
        if d.get('zram'): T.append(d['t']); U.append(d['zram'][2] / MIB)
    spans = {}
    for l in lines(rd + '/events.jsonl.gz'):
        try: d = json.loads(l)
        except ValueError: continue
        if d.get('Type') != 'container': continue
        n = d['Actor']['Attributes'].get('name', ''); m = NAME.match(n)
        if not m: continue
        s = spans.setdefault(n, {'case': m.group(1)}); s[d['Action']] = d['timeNano'] / 1e9
    n = un = 0
    for s in spans.values():
        if 'destroy' not in s or 'create' not in s: continue
        i = bisect.bisect_left(T, s['destroy'])
        if i < 3 or i + 8 >= len(T): continue
        fall = max(U[i - 3:i + 1]) - min(U[i:i + 8])
        others = sum(1 for v in spans.values() if v is not s and abs(v.get('destroy', -99) - s['destroy']) < 6)
        p = path_of(s['case'])
        if p is None: un += 1; continue
        if others >= 3: continue   # a cancel destroys every container at once: no attribution
        obs[p].append((fall, others, rd.rstrip('/').rsplit('/', 1)[-1])); n += 1
    print('%-22s device max %5.0f MiB, finished cases attributed %d, not matched %d' % (rd.rstrip('/').rsplit('/', 1)[-1], max(U), n, un))

def pct(v, q):
    v = sorted(v); return v[min(len(v) - 1, int(len(v) * q))] if v else float('nan')
# a case's footprint: the largest fall seen alone (no other container destroyed within 6 s), else the smallest fall seen
foot = {}
for p, o in obs.items():
    alone = [f for f, k, _ in o if k == 0]
    foot[p] = max(alone) if alone else min(f for f, _, _ in o)   # with others it is an upper bound: take the lowest
print('\ncases with a measured device release: %d' % len(foot))
print('release (MiB) by written volume in production; "per GiB" = release / written GiB')
print('%-14s %5s %8s %8s %8s %8s %10s' % ('written GiB', 'cases', 'median', 'p90', 'max', 'sum', 'per GiB p50/p90'))
for lo, hi in ((0, 1), (1, 2), (2, 5), (5, 10), (10, 20), (20, 999)):
    v = [(foot[p], cases[p]['w']) for p in foot if cases[p]['w'] is not None and lo <= cases[p]['w'] < hi]
    if not v: continue
    f = [a for a, _ in v]; r = [a / b for a, b in v if b > 0.05]
    print('%-14s %5d %8.0f %8.0f %8.0f %8.0f   %5.0f / %5.0f' % ('%g-%g' % (lo, hi), len(v), pct(f, .5), pct(f, .9), max(f), sum(f), pct(r, .5), pct(r, .9)))
print('\nlargest releases: MiB, written GiB, estimate MiB, seconds in production, case (runs seen, others at the largest)')
for p in sorted(foot, key=lambda p: -foot[p])[:25]:
    c = cases[p]
    print('%7.0f %7.1f %8.0f %6.0f  %s (%d)' % (foot[p], c['w'] or 0, c['est'] or 0, c['s'] or 0, p.split('/', 1)[1].replace('/cases/', '/…/')[-70:], len(obs[p])))

# 2. replay. Footprint of a case on the device: measured release if we have one, else
#    written GiB x RATE (MiB per GiB), for three rates; held for the whole run (pessimistic).
print('\nreplay: 16 slots, longest predicted first, a case holds its footprint from start to end')
order = sorted((p for p in cases), key=lambda p: -(cases[p]['dur'] or cases[p]['s'] or 0))
def seconds(p):
    c = cases[p]; return c['s16'] or c['s'] or c['dur'] or 30.0
def replay(thr, rate, slots=16, use_measured=True):
    """returns (max device MiB, time of max, cases kept on disk, peak list)"""
    live = []; t = 0.0; dev = 0.0; best = (0.0, 0.0, []); kept = 0; running = {}
    for p in order:
        if len(live) >= slots:
            t, _, q = heapq.heappop(live); dev -= running.pop(q)
        c = cases[p]
        if thr and c['est'] is not None and c['est'] > thr:
            f = 0.0; kept += 1
        elif use_measured and p in foot: f = max(0.0, foot[p])
        else: f = (c['w'] or 0.0) * rate
        running[p] = f; dev += f
        heapq.heappush(live, (t + seconds(p), id(p), p))
        if dev > best[0]: best = (dev, t, sorted(running.items(), key=lambda kv: -kv[1])[:4])
    return best[0], best[1], kept, best[2]
rates = (60, 120, 200)
print('%-10s %6s  %s' % ('threshold', 'on disk', '   '.join('max MiB at %3d MiB/GiB (at s)' % r for r in rates)))
for thr in (0, 16384, 8192, 6144, 4096, 3072, 2048, 1024):
    out = []
    for r in rates:
        mx, at, kept, top = replay(thr, r)
        out.append('%7.0f (%5.0f)              ' % (mx, at))
    print('%-10s %6d  %s' % (thr or 'off', kept, ' '.join(out)))
for thr in (4096, 2048):
    mx, at, kept, top = replay(thr, 120)
    print('\nthreshold %d at 120 MiB/GiB: peak %0.f MiB at %.0f s; largest holders then:' % (thr, mx, at))
    for p, f in top:
        c = cases[p]
        print('   %6.0f MiB  written %5.1f GiB  estimate %6.0f MiB  %s' % (f, c['w'] or 0, c['est'] or 0, p[-60:]))
# what the estimate misses: cases left on the device although they wrote a lot
for thr in (4096, 2048):
    miss = sorted((p for p in cases if (cases[p]['w'] or 0) >= 8 and (cases[p]['est'] is None or cases[p]['est'] <= thr)), key=lambda p: -cases[p]['w'])
    print('\nthreshold %d: cases that wrote >= 8 GiB and stay on the device: %d' % (thr, len(miss)))
    for p in miss[:12]:
        c = cases[p]
        print('   written %5.1f GiB  estimate %6.0f MiB  %5.0f s  measured release %s  %s' % (c['w'], c['est'] or -1, c['s'] or 0, ('%.0f' % foot[p]) if p in foot else '-', p[-60:]))
