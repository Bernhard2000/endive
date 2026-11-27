#!/usr/bin/env python3
"""Summarise HotSpot -XX:+LogCompilation XML for Endive-generated methods.

usage: logcomp.py <log.xml> [func-filter-regex] [--tasks]
Prints, per generated method (func_N / chunkK_func_N / trampoline_func_N):
  tier-4 compile start/finish stamps, bytecode size, nmethod size, failures,
  and counts of inline failures by reason for Endive memory/global helpers.
"""
import re
import sys
import xml.etree.ElementTree as ET
from collections import Counter, defaultdict

path = sys.argv[1]
filt = re.compile(sys.argv[2]) if len(sys.argv) > 2 and not sys.argv[2].startswith("--") else None
show_tasks = "--tasks" in sys.argv

GEN = re.compile(r"CompiledMachine(FuncGroup_\d+)?\s+((chunk\d+_|trampoline_)?func_\d+)")
HELPER = re.compile(r"^(memory(Read|Write)\w*|readGlobal|writeGlobal)$")

tasks = []
cur = None
methods = {}
stack_calls = []
for ev, el in ET.iterparse(path, events=("start", "end")):
    tag = el.tag
    if ev == "start" and tag == "task":
        m = GEN.search(el.get("method", ""))
        cur = {
            "id": el.get("compile_id"),
            "method": m.group(2) if m else None,
            "raw": el.get("method", ""),
            "level": int(el.get("level", "4") or 4),
            "osr": el.get("osr_bci"),
            "bytes": int(el.get("bytes", "0") or 0),
            "start": float(el.get("stamp", "0").replace(",", ".")),
            "done": None,
            "ok": None,
            "nmsize": 0,
            "fail": None,
            "inl_fail": Counter(),
            "helper_fail": Counter(),
            "helper_ok": 0,
            "inline_bytes": 0,
        }
        methods = {}
        last_call = None
    elif cur is not None and ev == "end":
        if tag == "method":
            methods[el.get("id")] = (el.get("name"), int(el.get("bytes", "0") or 0))
        elif tag == "call":
            cur["_last_call"] = el.get("method")
        elif tag == "inline_fail":
            reason = el.get("reason")
            cur["inl_fail"][reason] += 1
            name = methods.get(cur.get("_last_call"), ("?", 0))[0]
            if name and HELPER.match(name):
                cur["helper_fail"][reason] += 1
        elif tag == "inline_success":
            name, b = methods.get(cur.get("_last_call"), ("?", 0))
            cur["inline_bytes"] += b
            if name and HELPER.match(name):
                cur["helper_ok"] += 1
        elif tag == "failure":
            cur["fail"] = el.get("reason")
        elif tag == "task_done":
            cur["done"] = float(el.get("stamp", "0").replace(",", "."))
            cur["ok"] = el.get("success") == "1"
            cur["nmsize"] = int(el.get("nmsize", "0") or 0)
        elif tag == "task":
            if cur["method"] and (filt is None or filt.search(cur["method"])):
                tasks.append(cur)
            cur = None
    if ev == "end" and tag not in ("task",) and cur is None:
        el.clear()

by_m = defaultdict(list)
for t in tasks:
    by_m[t["method"]].append(t)

def fmt_counter(c, n=4):
    return ", ".join(f"{k}:{v}" for k, v in c.most_common(n))

print(f"# {path}: {len(tasks)} tasks over {len(by_m)} generated methods")
tot = Counter()
for t in tasks:
    if t["level"] == 4:
        tot["c2_tasks"] += 1
        tot["c2_ok"] += 1 if t["ok"] else 0
        tot["c2_helper_fail"] += sum(t["helper_fail"].values())
        tot["c2_helper_ok"] += t["helper_ok"]
        if t["fail"]:
            tot["c2_fail:" + t["fail"][:60]] += 1
    elif t["level"] in (1, 2, 3):
        if t["fail"]:
            tot[f"c1_fail:" + t["fail"][:60]] += 1
print("# totals:", dict(tot))
if show_tasks:
    for m in sorted(by_m, key=lambda k: min(x["start"] for x in by_m[k])):
        for t in sorted(by_m[m], key=lambda x: x["start"]):
            if t["level"] != 4 and not t["fail"]:
                continue
            print(f"{m:28s} L{t['level']}{' OSR@'+t['osr'] if t['osr'] else '':9s} bc={t['bytes']:6d} "
                  f"start={t['start']:7.2f}s done={t['done'] if t['done'] is None else round(t['done'],2)}s "
                  f"dur={(t['done']-t['start'] if t['done'] else 0):5.2f}s ok={t['ok']} nm={t['nmsize']:6d} "
                  f"inl={t['inline_bytes']:6d} helperOK={t['helper_ok']:4d} helperFAIL={sum(t['helper_fail'].values()):4d} "
                  f"[{fmt_counter(t['helper_fail'],3)}] {('FAIL '+t['fail']) if t['fail'] else ''}")
