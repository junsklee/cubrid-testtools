import json, glob, os, math, statistics as st
D='data'
def runs(panel):
    out=[]
    for d in sorted(glob.glob(f'{D}/{"runs" if panel=="v1" else "runs-v2"}/*')):
        try:
            a=json.load(open(d+'/analysis.json')); v=json.load(open(d+'/verify.json'))
        except Exception: continue
        a['_dir']=os.path.basename(d); a['_q']=v.get('qualified'); a['_v']=v
        out.append(a)
    return out
T3=3.182
def ci(pairs,label):
    lr=[math.log(n/o) for n,o in pairs]
    m=st.mean(lr); sd=st.stdev(lr); se=sd/math.sqrt(len(lr))
    lo,hi=math.exp(m-T3*se),math.exp(m+T3*se)
    print(f'{label}: ratios {[round(n/o,3) for n,o in pairs]} geo-mean {math.exp(m):.3f} 95% CI [{lo:.3f}, {hi:.3f}]  speedup lower/upper {1/hi:.3f}..{1/lo:.3f}')
v2=runs('v2'); v1=runs('v1')
def el(rs,arm,tag): 
    x=[r for r in rs if r['arm']==arm and r['tag']==tag and not r['_dir'].startswith('failed')]
    return x[0]['elapsedS']
print('== Q1 pair intervals (t, 3 df)')
ci([(el(v2,'S',f'pairAS{i}'),el(v2,'A',f'pairAS{i}')) for i in range(1,5)],'A->S v2 cap4')
ci([(el(v2,'P',f'pairSP{i}'),el(v2,'S',f'pairSP{i}')) for i in range(1,5)],'S->P v2 cap4')
ci([(el(v1,'E',f'pairPE{i}'),el(v1,'P',f'pairPE{i}')) for i in range(1,5)],'P->E v1 cap8')
ci([(el(v1,'C',f'pairPC{i}'),el(v1,'P',f'pairPC{i}')) for i in range(1,5)],'P->C v1 cap8')
# pooled S vs P at cap 4 (all qualified)
for arm in 'ASP':
    x=[r['elapsedS'] for r in v2 if r['arm']==arm and r['cap']==4 and r['_q']]
    print(' v2 cap4',arm,len(x),'mean %.1f sd %.1f'%(st.mean(x),st.stdev(x) if len(x)>1 else 0),[round(i,1) for i in x])
# where P's gain is: span over critical & unused after last launch
for arm in 'SP':
    x=[r for r in v2 if r['arm']==arm and r['cap']==4 and r['_q']]
    print(' ',arm,'unusedAfterLastLaunch',[r['bound']['unusedAfterLastLaunchS'] for r in x],'critical',[r['bound']['criticalS'] for r in x], [os.path.basename(r['bound']['criticalCase']['path'])[:14] for r in x])
print('\n== Q2 capacity by cap (qualified, healthy)')
print('panel run arm cap elapsed work(sumContainer) crit sum/cap meanCont cpuBusyShare iowait minAvailGiB cgMemPeakGiB swapout vdaUtil wAwait')
for name,rs in (('v2',v2),('v1',v1)):
    for r in sorted(rs,key=lambda r:(r['cap'],r['arm'])):
        if not r['_q'] or 'bound' not in r or r['bound'].get('criticalS') is None: continue
        h=r['host']; b=r['bound']
        print(name,r['_dir'][:22].ljust(22),r['arm'],r['cap'],'%7.1f %7.0f %6.1f %6.1f %4.1f  %.3f %.3f %5.1f %5.1f %6d %.2f %.1f'%(r['elapsedS'],r['containerSumS'],b['criticalS'],b['sumOverCapS'],r['meanContainers'],(h.get('busyShare') or 0),(h.get('iowaitShare') or 0),(h.get('minAvailB') or 0)/2**30,(h.get('cgroupMemPeakSampledB') or 0)/2**30,(h.get('pswpout') or 0),h.get('vdaUtil') or 0,h.get('vdaWriteAwaitMs') or 0))
