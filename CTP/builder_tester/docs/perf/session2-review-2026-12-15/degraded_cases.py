import json, glob, os, statistics as st
D='data'
def load(panel):
    out=[]
    for d in sorted(glob.glob(f'{D}/{"runs" if panel=="v1" else "runs-v2"}/*')):
        try: a=json.load(open(d+'/analysis.json')); v=json.load(open(d+'/verify.json'))
        except Exception: continue
        a['_dir']=os.path.basename(d); a['_q']=v.get('qualified'); a['_v']=v; out.append(a)
    return out
v2=load('v2')
healthy=[r for r in v2 if r['_q'] and r['cap']==8 and r['arm'] in 'PSCE']
deg=[r for r in v2 if (not r['_q']) and r['cap']==8 and r.get('cases') and 'saturated' in ' '.join(r['_v'].get('problems',[]))]
def sec(c): return c['die']-c['start'] if c.get('die') and c.get('start') else None
cases=sorted(healthy[0]['cases'])
H={}
for k in cases:
    xs=[r['cases'][k] for r in healthy if k in r['cases']]
    H[k]=dict(s=st.median([sec(c) for c in xs]), cpu=st.median([c['cg']['cpuNs']/1e9 for c in xs]), sync=st.median([c['cg']['ioOpsSync'] for c in xs]), wops=st.median([c['cg']['ioOpsWrite'] for c in xs]), wgb=st.median([c['cg']['ioBytesWrite'] for c in xs])/2**30, mem=st.median([c['cg']['memPeakB'] for c in xs])/2**30)
print('healthy cap-8 runs:',len(healthy),' degraded cap-8 runs:',[(r['_dir'][:26],r['elapsedS']) for r in deg])
print('\ncase                       healthy_s cpu_s wait_s syncOps writeGiB | degraded_s (per run)  | median slowdown, extra s')
rows=[]
for k in cases:
    ds=[sec(r['cases'][k]) for r in deg if k in r['cases']]
    md=st.median(ds); rows.append((md-H[k]['s'],k,ds,md))
tot_h=sum(H[k]['s'] for k in cases); tot_extra=sum(r[0] for r in rows)
for extra,k,ds,md in sorted(rows,reverse=True)[:14]:
    h=H[k]; print(f"{k[:26]:26s} {h['s']:8.1f} {h['cpu']:6.1f} {h['s']-h['cpu']:6.1f} {h['sync']:7.0f} {h['wgb']:6.2f} | {' '.join('%5.0f'%d for d in ds)} | x{md/h['s']:.2f} +{extra:.0f}")
print(f'healthy work sum {tot_h:.0f} s; median extra in degraded {tot_extra:.0f} s; top-1 share {sorted(rows,reverse=True)[0][0]/tot_extra:.2f}, top-5 share {sum(r[0] for r in sorted(rows,reverse=True)[:5])/tot_extra:.2f}')
# sync-op latency: seconds per sync op for sync-heavy cases, healthy vs degraded
print('\nsync-heavy cases (>=2000 sync ops): wait per sync op, healthy vs degraded')
for k in cases:
    h=H[k]
    if h['sync']>=2000:
        ds=[sec(r['cases'][k]) for r in deg if k in r['cases']]
        print(f"{k[:26]:26s} sync {h['sync']:6.0f}  healthy {(h['s']-h['cpu'])/h['sync']*1000:5.2f} ms/op  degraded {(st.median(ds)-h['cpu'])/h['sync']*1000:5.2f} ms/op  if sync were free: {h['cpu']:.0f}..{h['s']:.0f} s -> floor ~cpu {h['cpu']:.0f} s")
# 5595 across every run: seconds vs cap vs device state
print('\nbug_bts_5595 in every v2 run: cap, seconds, ms/write-op, run write await, saturated share, mean containers')
for r in v2:
    c=r.get('cases',{}).get('bug_bts_5595')
    if not c or not sec(c): continue
    s=r['_v'].get('storage') or {}
    print(f"{r['_dir'][:30]:30s} {r['arm']} cap{r['cap']} {sec(c):6.1f} s  {sec(c)*1000/max(1,c['cg']['ioOpsWrite']):5.2f} ms/op  await {r['host'].get('vdaWriteAwaitMs')}  sat {s.get('saturatedSeconds')}/{s.get('activeSeconds')}  mean {r.get('meanContainers')}")
c=H['bug_bts_6915']; print('\n6915 healthy:',c)
