#!/usr/bin/env python3
"""Does (predicted io rate / 2) x predicted duration find the cases that write the most?
usage: proxy.py CONTAINERS_JSON TEST_STATS_SNAPSHOT_GZ"""
import gzip, json, re, sys, collections
cont = json.load(open(sys.argv[1], encoding='utf-8'))
stats = json.load(gzip.open(sys.argv[2], 'rt', encoding='utf-8'))['tests']
# stats by case name (last path element without .sh); names used twice are kept as lists
by = collections.defaultdict(list); dotted = {}
for k, v in stats.items():
    if k.startswith('shell/'):
        by[k.rsplit('/', 1)[-1][:-3]].append(v)
        parts = [x for x in k[:-3].split('/')[1:] if x != 'cases']
        dotted['.'.join(parts)] = v
rows = []; nomatch = 0; amb = 0
for c in cont.values():
    m = re.match(r'/tester_\w+?_req_\d+_\d+_[0-9a-f]+_[0-9a-f]+_(.+)_\d+_\d+$', c['name'])
    w = (c.get('lastSample') or {}).get('writeB')
    if not m or w is None: nomatch += 1; continue
    s = by.get(m.group(1))
    if not s:
        s = [v for d, v in dotted.items() if m.group(1) == d or m.group(1).endswith('_' + d)]
        s = s[:1] if len(s) == 1 else ([dotted[max((d for d in dotted if m.group(1).endswith(d)), key=len)]] if s else None)
    if not s: nomatch += 1; continue
    if len(s) > 1: amb += 1
    est = max(x.get('avgIoMbPerSecMean', 0) / 2.0 * x.get('durationEwmaMs', 0) / 1000.0 for x in s)
    rows.append((m.group(1), w / 2**20, est))
print('containers', len(cont), 'matched', len(rows), 'unmatched', nomatch, 'ambiguous names', amb)
tot = sum(r[1] for r in rows)
for thr in (2048, 5120, 10240):
    heavy = [r for r in rows if r[1] >= thr]
    print('\nmeasured >= %d MiB: %d cases, %.0f GiB of %.0f' % (thr, len(heavy), sum(r[1] for r in heavy)/1024, tot/1024))
    for cut in (512, 1024, 2048, 4096, 8192):
        flagged = [r for r in rows if r[2] >= cut]
        hit = [r for r in flagged if r[1] >= thr]
        print('  estimate >= %5d MiB flags %4d cases; of the heavy: %3d of %3d; flagged volume %.0f GiB (%.0f%%)' % (
            cut, len(flagged), len(hit), len(heavy), sum(r[1] for r in flagged)/1024, 100*sum(r[1] for r in flagged)/tot))
print('\ntop 15 by measured: case, measured MiB, estimate MiB, ratio')
for r in sorted(rows, key=lambda r: -r[1])[:15]:
    print('  %-40s %8.0f %8.0f %5.2f' % (r[0], r[1], r[2], r[2]/r[1] if r[1] else 0))
import statistics
rat = sorted(r[2]/r[1] for r in rows if r[1] >= 1024)
print('\nratio estimate/measured for cases >= 1 GiB (n=%d): p10 %.2f median %.2f p90 %.2f' % (len(rat), rat[len(rat)//10], statistics.median(rat), rat[len(rat)*9//10]))
