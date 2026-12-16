import json,re,glob,os,datetime,collections
import sys
S=sys.argv[1] if len(sys.argv)>1 else '.'   # directory holding rows.json and logs/<req>.{builder,tester}.log
rows={r[0]:r for r in json.load(open(S+'/rows.json'))}
TS=re.compile(r'^\[(req_[^\]]+)\] (\d{4}-\d\d-\d\d \d\d:\d\d:\d\d) (\w+) (\S+) (\S+) (.*)$')
def ts(s): return datetime.datetime.strptime(s,'%Y-%m-%d %H:%M:%S')
att=[]   # shell docker attempts
ws=[]    # workspace prep durations (per request)
sqlatt=[]
for rid,r in sorted(rows.items()):
    p=S+'/logs/%s.tester.log'%rid
    if not os.path.exists(p): continue
    cur=None; last_t=None; ff=None
    lines=open(p,errors='replace').read().split('\n')
    i=0
    while i<len(lines):
        line=lines[i]; mm=TS.match(line)
        if not mm:
            m2=re.search(r'time=(\d+)\s*$',line)
            if m2 and cur is not None and cur.get('body') is None and cur.get('done'): cur['body']=int(m2.group(1))
            i+=1; continue
        t=ts(mm.group(2)); msg=mm.group(6); cls=mm.group(4)
        if 'Running test in optimized Docker container' in msg:
            cur=dict(id=rid,start=t,body=None,done=None,wsprep=0,custom=False); att.append(cur)
        elif cur is not None and 'Fast-forwarded shell testcases base repo' in msg: cur['ff']=t
        elif cur is not None and 'Prepared shell testcases workspace' in msg: cur['wsprep']=(t-cur['start']).total_seconds(); ws.append(cur['wsprep'])
        elif cur is not None and 'Using Docker image' in msg and cur.get('img') is None: cur['img']=t
        elif cur is not None and msg.startswith('Docker limits:'): cur['run']=t
        elif cur is not None and 'Custom-only script mode' in msg: cur['custom']=True
        elif cur is not None and 'Docker test completed with exit code' in msg: cur['done']=t
        elif cur is not None and 'Docker test timeout' in msg: cur['timeout']=True
        if 'SqlDockerExecutor' in cls and 'Running SQL testcase in Docker' in msg:
            scur=dict(id=rid,start=t); sqlatt.append(scur)
        if 'verifyAllLogFilesAccessible Verifying' in line and sqlatt and sqlatt[-1]['id']==rid and 'end' not in sqlatt[-1]: sqlatt[-1]['end']=t
        i+=1
def q(v,p):
    v=sorted(v); return v[min(len(v)-1,int(p*len(v)))] if v else float('nan')
def show(name,v):
    v=[x for x in v if x is not None]
    if not v: print('  %-40s n=0'%name); return
    print('  %-40s n=%3d  p10=%5.0f p50=%5.0f p90=%5.0f max=%6.0f mean=%6.1f sum=%7.0f'%(name,len(v),q(v,.1),q(v,.5),q(v,.9),max(v),sum(v)/len(v),sum(v)))
ok=[a for a in att if a.get('done') and a.get('run')]
print('shell docker attempts parsed:',len(att),'complete:',len(ok),'with body time:',sum(1 for a in ok if a['body'] is not None))
show('prep before docker run (incl ws prep)',[(a['run']-a['start']).total_seconds() for a in ok])
show('  of which request-workspace prep (first attempt of request)',[a['wsprep'] for a in ok if a['wsprep']>0])
show('container wall (docker run -> exit)',[(a['done']-a['run']).total_seconds() for a in ok])
b=[a for a in ok if a['body'] is not None]
show('test body (CTP time= in .result)',[a['body'] for a in b])
show('container wall minus body = in-container overhead',[(a['done']-a['run']).total_seconds()-a['body'] for a in b])
show('attempt total',[(a['done']-a['start']).total_seconds() for a in ok])
tot=sum((a['done']-a['start']).total_seconds() for a in b); body=sum(a['body'] for a in b)
print('  over attempts with body time: total=%.0fs body=%.0fs -> body share %.0f%%, overhead share %.0f%%, mean overhead/attempt %.1fs'%(tot,body,100*body/tot,100*(tot-body)/tot,(tot-body)/len(b)))
# distribution of overhead
ov=sorted((a['done']-a['run']).total_seconds()-a['body'] for a in b)
print('  in-container overhead distribution:',collections.Counter(int(x//10*10) for x in ov).most_common(12))
sq=[s for s in sqlatt if 'end' in s]
show('SQL per-case container (start->verified)',[(s['end']-s['start']).total_seconds() for s in sq])
json.dump([dict(id=a['id'],prep=(a['run']-a['start']).total_seconds(),cont=(a['done']-a['run']).total_seconds(),body=a['body'],custom=a['custom']) for a in ok],open(S+'/attempts.json','w'))
