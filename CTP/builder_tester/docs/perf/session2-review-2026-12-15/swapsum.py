#!/usr/bin/env python3
"""Swap and memory summary of local bench runs (work list item 2a).
  swapsum.py RUNDIR [RUNDIR ...]      RUNDIR = shell-redesign/bench/runs/NNN-Z-cNN-swapN
Per run: elapsed, verdicts, cancelled or not, swap-in / swap-out (pages are 4 KiB; MiB and the
highest rate over 10 s), major faults, minimum MemAvailable and SwapFree, RAM-device memory
maximum (when sampled), sum of the containers' resident memory, containers live over time."""
import io, json, sys, zlib, os
M = 1048576.0
def load(p):
    txt = zlib.decompressobj(31).decompress(open(p, 'rb').read()).decode('utf-8', 'replace')
    o = []
    for l in txt.splitlines():
        try: o.append(json.loads(l))
        except ValueError: pass
    return o
def peak_rate(S, key, win=10):
    best = 0.0; j = 0
    for i in range(len(S)):
        while S[i]['t'] - S[j]['t'] > win: j += 1
        dt = S[i]['t'] - S[j]['t']
        if dt >= win * 0.6: best = max(best, (S[i]['vm'][key] - S[j]['vm'][key]) / dt)
    return best
hdr = ('run', 'elapsed', 'verdicts', 'cancel', 'load1', 'availBefore', 'availMin', 'atS', 's<1.5G', 'swapFreeMin', 'swapOutMiB', 'swapInMiB',
       'outPk/s', 'inPk/s', 'majflt', 'rssMaxMiB', 'ctSwapMax', 'zramMax', 'liveMax', 's@cap', 'cpuBusy', 'iowait')
print(' | '.join(hdr))
for rd in sys.argv[1:]:
    rd = rd.rstrip('/'); name = os.path.basename(rd)
    meta = json.load(io.open(rd + '/meta.json', encoding='utf-8'))
    try: ver = json.load(io.open(rd + '/verify.json', encoding='utf-8'))
    except (IOError, ValueError): ver = {}
    S = load(rd + '/host.jsonl.gz')
    R = [s for s in S if s['cg'].get('n')]
    if not R: print(name, 'no container samples'); continue
    t0, t1 = R[0]['t'], R[-1]['t']
    pre = [s for s in S if s['t'] < t0]
    before = (pre[-1] if pre else S[0])
    W = [s for s in S if t0 <= s['t'] <= t1]
    am = min(W, key=lambda s: s['mem']['MemAvailable'])
    live = lambda s, i: sum((v[i] or 0) for v in s['cg']['live'].values())
    cap = meta.get('cap') or 0
    safety = meta.get('safety') or {}
    d = lambda k: W[-1]['vm'][k] - before['vm'][k]
    cpu0, cpu1 = before['cpu'], W[-1]['cpu']; dc = [b - a for a, b in zip(cpu0, cpu1)]; tot = float(sum(dc[:8])) or 1.0
    ncpu = tot / 100.0 / max(1e-9, W[-1]['t'] - before['t'])
    zr = [s['zram'][2] / M for s in W if s.get('zram')]
    st = (ver.get('statuses') or (ver.get('headline') or {}).get('statuses') or {})
    el = (ver.get('headline') or {}).get('elapsedS')
    row = (name, '%.1f' % el if el else '-', ' '.join('%s %d' % kv for kv in sorted(st.items())) or '-',
           'yes: %s' % safety.get('cancelRequested') if safety.get('cancelRequested') else 'no',
           '%.2f' % (meta.get('idle') or {}).get('load1', -1),
           '%.0f' % (before['mem']['MemAvailable'] / M), '%.0f' % (am['mem']['MemAvailable'] / M), '%.0f' % (am['t'] - t0),
           '%d' % sum(1 for s in W if s['mem']['MemAvailable'] < 1536 * M),
           '%.0f' % (min(s['mem']['SwapFree'] for s in W) / M),
           '%.0f' % (d('pswpout') * 4096 / M), '%.0f' % (d('pswpin') * 4096 / M),
           '%.0f' % peak_rate(W, 'pswpout'), '%.0f' % peak_rate(W, 'pswpin'), '%d' % d('pgmajfault'),
           '%.0f' % (max(live(s, 2) for s in R) / M), '%.0f' % (max(live(s, 4) for s in R) / M),
           ('%.0f' % max(zr)) if zr else 'n/a',
           '%d' % max(s['cg']['n'] for s in R), '%d' % sum(1 for s in R if s['cg']['n'] >= cap),
           '%.2f' % ((dc[0] + dc[1] + dc[2] + dc[5] + dc[6]) / tot * ncpu), '%.2f' % (dc[4] / tot * ncpu))
    print(' | '.join(row))
