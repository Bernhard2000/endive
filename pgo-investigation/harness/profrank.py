import json,sys
d=json.load(open(sys.argv[1])); n=int(sys.argv[2]) if len(sys.argv)>2 else 12
rows=[]
for k,f in d['functions'].items():
    bc=f['blockCounts']; rows.append((sum(bc), int(k), f['entryCount'], f['instructionCount'], len(bc), sum(1 for c in bc if c==0)))
rows.sort(reverse=True); tot=sum(r[0] for r in rows)
for r in rows[:n]: print(f"func {r[1]:4d} blockExec={r[0]:>13,d} ({100*r[0]/tot:5.1f}%) entries={r[2]:>11,d} insns={r[3]:6d} blocks={r[4]:5d} zeroBlocks={r[5]}")
