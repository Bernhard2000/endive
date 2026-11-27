import json,sys
from collections import defaultdict
d=json.load(open(sys.argv[1])); fid=sys.argv[2]
f=d['functions'][fid]
bs=f['blockStarts']; n=f['instructionCount']; bc=f['blockCounts']
size=[(bs[i+1] if i+1<len(bs) else n)-bs[i] for i in range(len(bs))]
out=defaultdict(list)
for a,b,c in zip(f['edgeFrom'],f['edgeTo'],f['edgeCounts']): out[a].append((c,b))
hub=max(out,key=lambda k:(len(set(t for _,t in out[k])), bc[k]))
edges=sorted(out[hub],reverse=True); tot=sum(c for c,_ in edges)
print(f"hub block {hub}: count={bc[hub]:,} distinct targets={len(set(t for _,t in edges))} executed targets={sum(1 for c,_ in edges if c>0)}")
cum=0
for k,(c,t) in enumerate(edges,1):
    cum+=c
    for th in (0.5,0.8,0.9,0.95,0.99):
        if cum-c < th*tot <= cum: print(f"  top {k:3d} targets cover {th*100:.0f}% of dispatches")
print("  top10:", ", ".join(f"b{t}:{100*c/tot:.1f}%" for c,t in edges[:10]))
