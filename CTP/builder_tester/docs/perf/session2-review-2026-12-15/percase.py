#!/usr/bin/env python3
"""Per-case memory of the compressed RAM scratch, from a 1-slot run on arm Z.

  percase.py MM_STAT_LOG RUN_DIR [RUN_DIR ...]

MM_STAT_LOG: lines "<epoch> <the 8 fields of /sys/block/zram0/mm_stat>", one a second.
RUN_DIR: an archived bench run (events.jsonl = docker events). At 1 slot the cases run one
after another, so the device's memory above the level just before a container was created
belongs to that case. Prints one row per case and a summary; --slots N,M adds estimates.
"""
import bisect
import json
import re
import sys
from pathlib import Path

MIB = 1024.0 * 1024.0
NAME = re.compile(r'^tester_\w+?_req_\d+_\d+_[0-9a-f]+_[0-9a-f]+_(.+)_(\d+)_\d+$')


def load_mm(path):
    t, rows = [], []
    with open(path, encoding='utf-8') as f:
        for line in f:
            p = line.split()
            if len(p) != 9:
                continue
            t.append(float(p[0]))
            rows.append([int(x) for x in p[1:]])
    return t, rows


def cases(run):
    spans = {}
    with open(str(Path(run) / 'events.jsonl'), encoding='utf-8') as f:
        for line in f:
            d = json.loads(line)
            if d.get('Type') != 'container':
                continue
            name = d['Actor']['Attributes'].get('name', '')
            m = NAME.match(name)
            if not m:
                continue
            s = spans.setdefault(name, {'case': m.group(1), 'attempt': int(m.group(2))})
            s[d['Action']] = d['timeNano'] / 1e9
    return sorted((s for s in spans.values() if 'create' in s and 'destroy' in s),
                  key=lambda s: s['create'])


def main(argv):
    slots = []
    if '--slots' in argv:
        i = argv.index('--slots')
        slots = [int(x) for x in argv[i + 1].split(',')]
        argv = argv[:i] + argv[i + 2:]
    t, rows = load_mm(argv[1])
    out = []
    for run in argv[2:]:
        for s in cases(run):
            a = bisect.bisect_left(t, s['create'])
            b = bisect.bisect_right(t, s['destroy'])
            if a == 0 or b <= a:
                continue
            base = rows[a - 1]
            win = rows[a:b]
            after = rows[min(b + 2, len(rows) - 1)]
            out.append({
                'run': Path(run).name, 'case': s['case'], 'attempt': s['attempt'],
                'seconds': s['destroy'] - s['create'],
                'usedMiB': (max(r[2] for r in win) - base[2]) / MIB,
                'origMiB': (max(r[0] for r in win) - base[0]) / MIB,
                'baseMiB': base[2] / MIB,
                'leftMiB': (after[2] - base[2]) / MIB,
            })
    out.sort(key=lambda r: -r['usedMiB'])
    print('%-16s %-34s %3s %8s %9s %9s %8s %8s' % (
        'run', 'case', 'seq', 'seconds', 'used MiB', 'orig MiB', 'base MiB', 'left MiB'))
    for r in out:
        print('%-16s %-34s %3d %8.1f %9.1f %9.1f %8.1f %8.1f' % (
            r['run'], r['case'], r['attempt'], r['seconds'], r['usedMiB'], r['origMiB'],
            r['baseMiB'], r['leftMiB']))
    u = sorted(r['usedMiB'] for r in out)
    n = len(u)
    if not n:
        return
    q = lambda f: u[min(n - 1, int(f * n))]
    tw = sum(r['usedMiB'] * r['seconds'] for r in out) / sum(r['seconds'] for r in out)
    print()
    print('case-runs %d   used MiB: min %.1f  median %.1f  p75 %.1f  p90 %.1f  max %.1f  mean %.1f'
          '  time-weighted mean of peaks %.1f' % (n, u[0], q(.5), q(.75), q(.9), u[-1], sum(u) / n, tw))
    print('above 50 MiB: %d   above 10 MiB: %d   sum of all peaks %.0f MiB' % (
        sum(1 for x in u if x > 50), sum(1 for x in u if x > 10), sum(u)))
    print('highest base level between cases: %.1f MiB' % max(r['baseMiB'] for r in out))
    for s in slots:
        print('slots %d: sum of the %d largest peaks %.0f MiB; time-weighted mean x slots %.0f MiB'
              % (s, min(s, n), sum(u[-s:]), tw * s))


if __name__ == '__main__':
    main(sys.argv)
