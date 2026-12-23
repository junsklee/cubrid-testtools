# Full shell suite on production (func45, 14 Dec, 28-42 slots): what bounded it, and how much each case
# slowed down compared with the same case on the benchmark panels at 2-8 slots.
import json, gzip, glob, os, re, statistics as st, collections
F='data/fullsuite'
names={k:v['name'] for k,v in json.load(open(F+'/containers.json')).items()}
first={}; last={}; lastv={}; host=[]
with gzip.open(F+'/samples.jsonl.gz','rt') as f:
    for l in f:
        d=json.loads(l); t=d['epoch']
        host.append((t,d['busyCpuS'],d['iowaitS'],d['writeB'],d['availableB'],d['swapFreeB'],len(d['containers'])))
        for k,v in d['containers'].items():
            first.setdefault(k,t); last[k]=t; lastv[k]=v
t0=host[0][0]; T=host[-1][0]-t0
print('wall %.0f s; host busy CPU %.0f core-s (%.1f cores avg), iowait %.0f core-s (%.1f cores avg), written %.2f TB = %.0f MB/s avg'%(T,host[-1][1]-host[0][1],(host[-1][1]-host[0][1])/T,host[-1][2]-host[0][2],(host[-1][2]-host[0][2])/T,(host[-1][3]-host[0][3])/1e12,(host[-1][3]-host[0][3])/T/1e6))
print('\n10-minute bins: containers mean | busy cores | iowait cores | write MB/s | min available GiB | swap free MiB')
B=600; i=0
while i<len(host):
    j=i
    while j<len(host)-1 and host[j][0]-host[i][0]<B: j+=1
    seg=host[i:j+1]; dt=seg[-1][0]-seg[0][0]
    if dt>30:
        print('%5.0f min  %5.1f | %5.1f | %5.1f | %6.0f | %5.1f | %5.0f'%((seg[0][0]-t0)/60, st.mean(s[6] for s in seg),(seg[-1][1]-seg[0][1])/dt,(seg[-1][2]-seg[0][2])/dt,(seg[-1][3]-seg[0][3])/dt/1e6,min(s[4] for s in seg)/2**30,min(s[5] for s in seg)/2**20))
    i=j+1
# per-case: duration in the suite vs on the panels
dur=collections.defaultdict(list)
for k,n in names.items():
    m=re.match(r'/tester_release_req_\d+_\d+_[0-9a-f]+_[0-9a-f]+_(.*)_(\d+)_(\d+)$',n)
    if m and k in first: dur[m.group(1)].append((last[k]-first[k], lastv[k]['cpuNs']/1e9, lastv[k]['writeB']/2**30, first[k]-t0))
print('\ncontainers with samples',sum(len(v) for v in dur.values()),'sum of container seconds %.0f (mean concurrency %.1f)'%(sum(x[0] for v in dur.values() for x in v), sum(x[0] for v in dur.values() for x in v)/T))
def panel(pdir, cap, arms='PSCE'):
    out=collections.defaultdict(list)
    for d in glob.glob(f'data/{pdir}/*'):
        try: a=json.load(open(d+'/analysis.json')); v=json.load(open(d+'/verify.json'))
        except Exception: continue
        if not v.get('qualified') or a['cap']!=cap or a['arm'] not in arms: continue
        for k,c in a['cases'].items():
            if c.get('die') and c.get('start'): out[k].append((c['die']-c['start'], c['cg']['cpuNs']/1e9, c['cg']['ioOpsSync']))
    return {k:(st.median(x[0] for x in v), st.median(x[1] for x in v), st.median(x[2] for x in v)) for k,v in out.items()}
for pdir,label,cap,arms in (('runs-v2','v2 panel',8,'PSCE'),('runs','v1 panel',8,'PSCE'),('runs-v2','v2 panel',2,'PSAB')):
    p=panel(pdir,cap,arms); rows=[]
    for k,(s,cpu,sync) in p.items():
        if len(dur.get(k,[]))==1:
            fs,fcpu,fw,at=dur[k][0]; rows.append((fs/s,k,s,fs,cpu,fcpu,sync,at))
    if not rows: continue
    r=[x[0] for x in rows]; sp=sum(x[2] for x in rows); sf=sum(x[3] for x in rows)
    print(f'\n{label} at {cap} slots vs the same {len(rows)} cases inside the full suite: work sum {sp:.0f} s -> {sf:.0f} s (x{sf/sp:.2f}); per-case ratio median {st.median(r):.2f}, p25 {sorted(r)[len(r)//4]:.2f}, p75 {sorted(r)[3*len(r)//4]:.2f}; CPU-s {sum(x[4] for x in rows):.0f} -> {sum(x[5] for x in rows):.0f}')
    if cap==8:
        hi=[x for x in rows if x[6]>=2000]; lo=[x for x in rows if x[6]<500]
        for lab,g in (('>=2000 sync writes',hi),('<500 sync writes',lo)):
            if g: print(f'   {lab}: {len(g)} cases, work {sum(x[2] for x in g):.0f} -> {sum(x[3] for x in g):.0f} s (x{sum(x[3] for x in g)/sum(x[2] for x in g):.2f})')
        for x in sorted(rows,reverse=True)[:6]: print('   %-28s panel %6.1f s  suite %6.1f s  x%.1f  sync %d  at %.0f min'%(x[1][:28],x[2],x[3],x[0],x[6],x[7]/60))
