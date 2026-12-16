# Memory admission: would reserving by the profile mean, the profile peak, or 2x peak have bound the
# production full-suite run (tester capacity mem_bytes 26.7 GB, host 31 GiB)?
import json, gzip, re, csv, collections, statistics as st
F='data/fullsuite'
prof=collections.defaultdict(list)
for r in csv.DictReader(open('/home/qahome/bt_bench/shell-redesign/v2/profiles.tsv'),delimiter='\t'):
    prof[r['path'].rsplit('/',1)[-1][:-3]].append((float(r['mem_MiB'] or 0), float(r['peak_mem'] or 0)))
names={}
for k,v in json.load(open(F+'/containers.json')).items():
    m=re.match(r'/tester_release_req_\d+_\d+_[0-9a-f]+_[0-9a-f]+_(.*)_(\d+)_(\d+)$',v['name'])
    names[k]=m.group(1) if m else None
BUD=26746342604/2**20
rows=[]; unk=0
with gzip.open(F+'/samples.jsonl.gz','rt') as f:
    for l in f:
        d=json.loads(l); cs=d['containers']
        if not cs: continue
        mean=peak=0.0
        for k in cs:
            p=prof.get(names.get(k))
            if not p: unk+=1; p=[(573,904)]
            mean+=st.mean(x[0] for x in p); peak+=st.mean(x[1] for x in p)
        used=sum(c['memB'] for c in cs.values())/2**20
        rows.append((len(cs),mean,peak,used,d['availableB']/2**20))
n=len(rows)
print('samples',n,'unknown-case container-samples',unk)
print('budget (tester capacity) %.0f MiB'%BUD)
q=lambda xs,p: sorted(xs)[min(len(xs)-1,int(p*len(xs)))]
for lab,i,f in (('profile mean (today: predicted.memMb)',1,1.0),('profile peak x1.0',2,1.0),('profile peak x1.1',2,1.1),('profile peak x1.5',2,1.5),('profile peak x2.0',2,2.0)):
    xs=[r[i]*f for r in rows]
    over=sum(1 for x in xs if x>BUD)/n
    print('%-40s reserved MiB p50 %6.0f p90 %6.0f max %6.0f | share of time over budget %4.1f%% | avg slots that would fit %4.1f'%(lab,q(xs,.5),q(xs,.9),max(xs),over*100, st.mean(min(1,BUD/x)*r[0] for x,r in zip(xs,rows))))
used=[r[3] for r in rows]; av=[r[4] for r in rows]
print('measured cgroup usage incl. page cache: p50 %.0f p90 %.0f max %.0f MiB; host available p10 %.0f min %.0f MiB'%(q(used,.5),q(used,.9),max(used),q(av,.1),min(av)))
low=[r for r in rows if r[4]<6*1024]
print('seconds with host available < 6 GiB: %d (%.1f%%); in those: containers mean %.1f, sum of profile peaks mean %.0f MiB, sum of means %.0f MiB'%(len(low),100*len(low)/n,st.mean(r[0] for r in low),st.mean(r[2] for r in low),st.mean(r[1] for r in low)))
