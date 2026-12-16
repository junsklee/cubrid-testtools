#!/usr/bin/env python3
"""Sample container processes at 4 Hz for N seconds: CPU seconds and live seconds by command name.
Short-lived processes lose the CPU of their last partial interval; the cgroup total shows the gap."""
import os, sys, time, json, collections
N = float(sys.argv[1]); out = sys.argv[2]
HZ = os.sysconf('SC_CLK_TCK')
last = {}; cpu = collections.Counter(); live = collections.Counter(); seen = collections.Counter()
incont = {}
def cgtotal():
    t = 0
    base = '/sys/fs/cgroup/cpuacct'
    for root in ['docker'] + [d for d in os.listdir(base) if d.startswith('btbench')]:
        p = os.path.join(base, root, 'cpuacct.usage')
        try: t += int(open(p).read())
        except Exception: pass
    return t / 1e9
c0 = cgtotal(); t0 = time.time(); dt = 0.25
while time.time() - t0 < N:
    for pid in os.listdir('/proc'):
        if not pid.isdigit(): continue
        try:
            if pid not in incont:
                cg = open('/proc/%s/cgroup' % pid).read()
                incont[pid] = 'docker' in cg or 'btbench' in cg
                if incont[pid]: pass
            if not incont[pid]: continue
            s = open('/proc/%s/stat' % pid).read()
            r = s.rindex(')'); comm = s[s.index('(') + 1:r]; f = s[r + 2:].split()
            ticks = int(f[11]) + int(f[12])
            key = (pid, f[19])  # pid + starttime
            if key not in last:
                seen[comm] += 1; cpu[comm] += ticks / HZ   # CPU used before first sight
            else:
                cpu[comm] += (ticks - last[key][0]) / HZ
                if comm != last[key][1]:  # exec changed the name: fine, charge the new name
                    pass
            last[key] = (ticks, comm); live[comm] += dt
        except Exception:
            continue
    time.sleep(dt)
el = time.time() - t0
json.dump(dict(seconds=el, cgroupCpuS=cgtotal() - c0, sampledCpuS=sum(cpu.values()),
               cpu=cpu.most_common(60), live=live.most_common(60), seen=seen.most_common(60)), open(out, 'w'), indent=1)
