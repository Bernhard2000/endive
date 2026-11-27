#!/usr/bin/env python3
"""Attribute JFR jdk.ExecutionSample events to Wasm functions.

usage: jfrattr.py <recording.jfr> [--split 14,45,...] [--top N]
Each sample is charged to the first stack frame (from the top) that is Endive-generated code
(func_N / chunkK_func_N / trampoline_func_N, incl. frames inlined into it). It also reports what
the *top* frame was: wasm code itself, an Endive runtime helper (memory/global accessors, ...),
WASI/host code, or JDK code, and whether the top frame was interpreted.
"""
import json, re, subprocess, sys
from collections import Counter, defaultdict

path = sys.argv[1]
split = set()
top_n = 15
args = sys.argv[2:]
for i, a in enumerate(args):
    if a == "--split":
        split = {int(x) for x in args[i + 1].split(",") if x}
    if a == "--top":
        top_n = int(args[i + 1])

out = subprocess.run(["jfr", "print", "--json", "--stack-depth", "96", "--events", "jdk.ExecutionSample", path],
                     capture_output=True, text=True, check=True).stdout
events = json.loads(out)["recording"]["events"]
GEN = re.compile(r"^(?:chunk(\d+)_|trampoline_)?func_(\d+)$")

per_func = Counter()          # wasm func -> samples
per_method = Counter()        # generated method -> samples
top_kind = Counter()
top_kind_split = Counter()
helper_top = Counter()
jdk_top = Counter()
frame_type = Counter()
interp = Counter()
total = 0
for e in events:
    frames = e["values"]["stackTrace"]["frames"] if e["values"].get("stackTrace") else []
    if not frames:
        continue
    total += 1
    top = frames[0]
    tm = top["method"]["name"]; tc = top["method"]["type"]["name"].replace("/", ".")
    owner = None
    for f in frames:
        m = GEN.match(f["method"]["name"])
        if m and "Machine" in f["method"]["type"]["name"] or (m and "FuncGroup" in f["method"]["type"]["name"]):
            owner = (int(m.group(2)), f["method"]["name"])
            break
    if GEN.match(tm):
        kind = "wasm code"
    elif tc.startswith("run.endive.runtime") and "Memory" in tc:
        kind = "memory access (Endive Memory impl)"
        helper_top[tc.split(".")[-1] + "." + tm + " [" + str(top.get("type")) + "]"] += 1
    elif tc.startswith("jdk.internal.misc") or tc.startswith("java.nio"):
        kind = "memory access (JDK ByteBuffer/Unsafe)"
    elif tc.startswith("run.endive.runtime") or tc.startswith("run.endive.compiler") or "Shaded" in tc or "Machine" in tc:
        kind = "endive runtime/helper"
        helper_top[tc.split(".")[-1] + "." + tm + " [" + str(top.get("type")) + "]"] += 1
    elif tc.startswith("run.endive.wasi"):
        kind = "WASI"
    else:
        kind = "JDK/other"
        jdk_top[tc.split(".")[-1] + "." + tm + " [" + str(top.get("type")) + "]"] += 1
    frame_type[str(top.get("type"))] += 1
    if top.get("type") == "Interpreted":
        interp[kind] += 1
    top_kind[kind] += 1
    if owner:
        per_func[owner[0]] += 1
        per_method[owner[1]] += 1
        if owner[0] in split:
            top_kind_split[kind] += 1
    else:
        per_func[-1] += 1

def pct(x):
    return 100.0 * x / max(1, total)

print(f"# {path}: {total} samples")
s_split = sum(v for k, v in per_func.items() if k in split)
print(f"split functions {sorted(split)}: {s_split} samples = {pct(s_split):.1f}%")
print("top-frame kind:", ", ".join(f"{k} {pct(v):.1f}%" for k, v in top_kind.most_common()))
print("  inside split functions:", ", ".join(f"{k} {pct(v):.1f}%" for k, v in top_kind_split.most_common()))
print("interpreted top frames:", ", ".join(f"{k} {pct(v):.1f}%" for k, v in interp.most_common()) or "none")
print("top wasm functions:")
for f, v in per_func.most_common(top_n):
    print(f"  {'func %d' % f if f >= 0 else '(no wasm frame)':16s} {pct(v):5.1f}% {'SPLIT' if f in split else ''}")
print("top generated methods:")
for m, v in per_method.most_common(top_n):
    print(f"  {m:24s} {pct(v):5.1f}%")
print("top-frame JIT state:", ", ".join(f"{k} {pct(v):.1f}%" for k, v in frame_type.most_common()))
print("top JDK frames:")
for m, v in jdk_top.most_common(8):
    print(f"  {m:60s} {pct(v):5.1f}%")
print("top Endive runtime/memory frames:")
for m, v in helper_top.most_common(8):
    print(f"  {m:40s} {pct(v):5.1f}%")
