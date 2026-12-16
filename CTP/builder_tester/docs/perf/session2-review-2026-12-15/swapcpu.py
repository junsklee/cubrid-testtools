import json,sys,zlib,os
def load(p):
    txt = zlib.decompressobj(31).decompress(open(p,'rb').read()).decode('utf-8','replace')
    o=[]
    for l in txt.splitlines():
        try:o.append(json.loads(l))
        except ValueError:pass
    return o
for rd in sys.argv[1:]:
    S=load(rd+'/host.jsonl.gz'); R=[s for s in S if s['cg'].get('n')]
    t0,t1=R[0]['t'],R[-1]['t']; pre=[s for s in S if s['t']<t0]; b=pre[-1] if pre else S[0]; W=[s for s in S if t0<=s['t']<=t1]
    mx={}
    for s in R:
        for k,v in s['cg']['live'].items():
            if v[1]: mx[k]=max(mx.get(k,0),v[1])
    ct=sum(mx.values())/1e9
    dc=[y-x for x,y in zip(b['cpu'],W[-1]['cpu'])]
    busy=(dc[0]+dc[1]+dc[2]+dc[5]+dc[6])/100.0
    print(rd,'span %.0f s'%(W[-1]['t']-b['t']),'host busy core-s %.0f (user %.0f nice %.0f sys %.0f)'%(busy,dc[0]/100.,dc[1]/100.,dc[2]/100.),'containers core-s %.0f'%ct,'outside %.0f'%(busy-ct),'ncont',len(mx), 'keys',sorted(S[0].keys()))
