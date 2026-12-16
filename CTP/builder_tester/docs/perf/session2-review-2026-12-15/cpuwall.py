import json, re, sys, zlib, statistics
NAME = re.compile(r'^tester_\w+?_req_\d+_\d+_[0-9a-f]+_[0-9a-f]+_(.+)_(\d+)_\d+$')
def lines(p):
    with open(p, 'rb') as f:
        return zlib.decompressobj(31).decompress(f.read()).decode('utf-8', 'replace').splitlines()
for run in sys.argv[1:]:
    sp = {}
    for l in lines(run + '/events.jsonl.gz'):
        try: d = json.loads(l)
        except ValueError: continue
        if d.get('Type') != 'container' or d.get('Action') not in ('create', 'destroy'): continue
        m = NAME.match(d['Actor']['Attributes'].get('name', ''))
        if m: sp.setdefault(d['Actor']['ID'], {'case': m.group(1)})[d['Action']] = d['timeNano'] / 1e9
    cpu = {}; rss = {}; cache = {}
    for l in lines(run + '/host.jsonl.gz'):
        try: d = json.loads(l)
        except ValueError: continue
        for k, v in (d.get('cg') or {}).get('live', {}).items():
            if v[1]: cpu[k] = max(cpu.get(k, 0), v[1] / 1e9)
            rss[k] = max(rss.get(k, 0), (v[2] or 0) / 2**30)
    rows = []
    for cid, s in sp.items():
        if 'create' in s and 'destroy' in s:
            k = next((x for x in cpu if cid.startswith(x) or x.startswith(cid[:12])), None)
            if k: rows.append((s['case'], s['destroy'] - s['create'], cpu[k], rss[k]))
    W = sum(r[1] for r in rows); C = sum(r[2] for r in rows)
    span = max(s.get('destroy', 0) for s in sp.values()) - min(s['create'] for s in sp.values() if 'create' in s)
    print('%-14s cases %3d  container s %6.0f  cpu s %6.0f  cpu/container %.2f  span %5.0f s  mean live %.1f  mean cores busy %.1f' % (run, len(rows), W, C, C / W, span, W / span, C / span))
    idle = sorted(rows, key=lambda r: -(r[1] - r[2]))[:8]
    if '--top' in sys.argv[0:1]: pass
    print('   largest non-CPU seconds: ' + ', '.join('%s %.0f-%.0f' % (r[0][-22:], r[1], r[2]) for r in idle))
    lo = [r for r in rows if r[2] < 0.5 * r[1]]
    print('   cases with cpu < half their time: %d (%.0f%% of container s); median cpu/time %.2f' % (len(lo), 100 * sum(r[1] for r in lo) / W, statistics.median(r[2] / r[1] for r in rows)))
