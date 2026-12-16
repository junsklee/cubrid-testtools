import json,re,glob,os,datetime,collections,sys
import sys
S=sys.argv[1] if len(sys.argv)>1 else '.'   # directory holding rows.json and logs/<req>.{builder,tester}.log
rows={r[0]:r for r in json.load(open(S+'/rows.json'))}
TS=re.compile(r'^\[(req_[^\]]+)\] (\d{4}-\d\d-\d\d \d\d:\d\d:\d\d) (\w+) (\S+) (\S+) (.*)$')
def ts(s): return datetime.datetime.strptime(s,'%Y-%m-%d %H:%M:%S')
out=[]
for rid,r in sorted(rows.items()):
    p=S+'/logs/%s.builder.log'%rid
    if not os.path.exists(p): continue
    m=re.match(r'req_(\d{8})_(\d{6})_',rid)
    submit=datetime.datetime.strptime(m.group(1)+m.group(2),'%Y%m%d%H%M%S')
    start=end=None; build_s=None; b0=None; t0=None; test_s=None; cached=0; built=0; total=None; official=False
    first_line_ts=None
    for line in open(p,errors='replace'):
        mm=TS.match(line)
        if not mm: continue
        t=ts(mm.group(2)); msg=mm.group(6)
        if first_line_ts is None: first_line_ts=t
        if 'Starting builder task' in msg and start is None: start=t
        if ('Building' in msg and 'SEQUENTIALLY' in msg) or ('Building' in msg and 'commits' in msg and 'PARALLEL' in msg.upper()): 
            if b0 is None: b0=t
        if 'Using cached build for commit' in msg: cached+=1
        if 'Testing' in msg and 'official build' in msg: official=True
        if 'Sequential build completed' in msg or 'build completed. Successfully built' in msg:
            if b0 is not None and build_s is None: build_s=(t-b0).total_seconds()
        if 'Distributing' in msg and 'test executions' in msg and t0 is None: t0=t
        if ('[Smart Scheduling] Completed' in msg or 'All tests completed' in msg) and t0 is not None: test_s=(t-t0).total_seconds()
        mm2=re.search(r'completed in (\d+) seconds',msg)
        if mm2: total=int(mm2.group(1)); end=t
    if start is None: start=first_line_ts
    if start is None: continue
    out.append(dict(id=rid,type=r[1],mode=r[2],btype=r[3],commits=r[4],tests=r[5],attempts=r[6],queue=(start-submit).total_seconds(),total=total,build=build_s,test=test_s,cached=cached,official=official,e2e=((end-submit).total_seconds() if end else None)))
json.dump(out,open(S+'/phases.json','w'))
def q(v,p):
    v=sorted(v); return v[min(len(v)-1,int(p*len(v)))] if v else float('nan')
def show(name,v):
    v=[x for x in v if x is not None]
    if not v: print('  %-28s n=0'%name); return
    print('  %-28s n=%3d  p10=%6.0f p50=%6.0f p90=%6.0f max=%6.0f  sum=%8.0f'%(name,len(v),q(v,.1),q(v,.5),q(v,.9),max(v),sum(v)))
print('requests with builder.log:',len(out))
for key in [('shell','docker'),('sql','docker'),('shell','vm')]:
    g=[o for o in out if (o['type'],o['mode'])==key and o['tests']<=2]
    print(key,len(g))
    show('end-to-end (submit->done)',[o['e2e'] for o in g])
    show('queue wait',[o['queue'] for o in g])
    show('task total',[o['total'] for o in g])
    show('build phase (all)',[o['build'] for o in g])
    show('build phase (>5s = real)',[o['build'] for o in g if o['build'] and o['build']>5])
    show('test phase',[o['test'] for o in g])
    nb=sum(1 for o in g if o['build'] and o['build']>5); print('   requests with a real build: %d/%d ; official-build requests: %d'%(nb,len(g),sum(1 for o in g if o['official'])))
allq=[o['queue'] for o in out]; allt=[o['total'] for o in out if o['total']]
print('ALL: sum queue wait = %.1f h, sum task time = %.1f h, sum e2e = %.1f h'%(sum(allq)/3600,sum(allt)/3600,sum(o['e2e'] for o in out if o['e2e'])/3600))
print('share of e2e spent waiting in queue: %.0f%%'%(100*sum(allq)/max(1,sum(o['e2e'] for o in out if o['e2e']))))
# daily counts
c=collections.Counter(o['id'][4:12] for o in out); print('requests/day:',dict(sorted(c.items())))
