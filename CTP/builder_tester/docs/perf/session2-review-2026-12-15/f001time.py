#!/usr/bin/env python3
"""Device memory every STEP seconds with the container starts and ends between samples.  f001time.py RUNDIR [STEP]"""
import json, re, sys, zlib
MIB = 1048576.0
NAME = re.compile(r'^tester_\w+?_req_\d+_\d+_[0-9a-f]+_[0-9a-f]+_(.+)_(\d+)_\d+$')
def lines(p):
    with open(p, 'rb') as f:
        return zlib.decompressobj(31).decompress(f.read()).decode('utf-8', 'replace').splitlines()
rd = sys.argv[1]; step = float(sys.argv[2]) if len(sys.argv) > 2 else 20; ev = []
for l in lines(rd + '/events.jsonl.gz'):
    try: d = json.loads(l)
    except ValueError: continue
    if d.get('Type') != 'container' or d['Action'] not in ('start', 'destroy'): continue
    m = NAME.match(d['Actor']['Attributes'].get('name', ''))
    if m: ev.append((d['timeNano'] / 1e9, '+' if d['Action'] == 'start' else '-', m.group(1).split('.')[-1]))
S = []
for l in lines(rd + '/host.jsonl.gz'):
    try: d = json.loads(l)
    except ValueError: continue
    if d.get('zram'): S.append((d['t'], d['zram'][2] / MIB, d['zram'][0] / MIB))
t0 = S[0][0]; nxt = 0; last = t0
for t, u, o in S:
    if t - t0 >= nxt:
        e = ' '.join(k + n for (x, k, n) in ev if last < x <= t)
        print('%5.0f s  used %5.0f  stored %6.0f  %s' % (t - t0, u, o, e)); nxt += step; last = t
