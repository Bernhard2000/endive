#!/usr/bin/env python3
"""Generates section 8 of pgo-splitting-plan.html from the measured investigation data.

Run from the repo root:  python3 pgo-investigation/build_section8.py
It replaces everything between the <!-- S8-BEGIN --> / <!-- S8-END --> markers (or inserts the
section before <footer> on first run) and adds the TOC entry + a pointer callout in section 6.
"""
import json
import pathlib
import re

ROOT = pathlib.Path(__file__).resolve().parent.parent
HTML = ROOT / "pgo-splitting-plan.html"
RES = ROOT / "pgo-investigation" / "results"

# ----------------------------------------------------------------------------------------------
# Figure A: warm-up curves (Lua AWFY Bounce 1 1, 40 consecutive in-process invocations).
curves = {}
for line in (RES / "lua_bounce_curve.jsonl").read_text().splitlines():
    d = json.loads(line)
    curves[d["label"]] = d["all"]

def fig_warmup():
    W, H = 920, 300
    x0, x1, y0, y1 = 70, 890, 250, 40  # plot box (y0 bottom)
    ymax = 100.0
    n = 40
    def X(i):  # i = 1..40
        return x0 + (i - 1) * (x1 - x0) / (n - 1)
    def Y(v):
        return y0 - min(v, ymax) / ymax * (y0 - y1)
    colors = {
        "unsplit": "#8c96a0", "stock_blind": "#d97724", "noprof_opt": "#b07aa1",
        "pgo_default": "#4e79a7", "pgo_i7k_hub": "#2e7d32",
    }
    names = {
        "unsplit": "unsplit", "stock_blind": "stock blind (upstream 8007f554)",
        "noprof_opt": "no-profile opt (this branch)", "pgo_default": "pgo_default",
        "pgo_i7k_hub": "pgo inline7k + hub",
    }
    out = [f'<svg viewBox="0 0 {W} {H}" xmlns="http://www.w3.org/2000/svg" role="img" '
           'aria-label="Warm-up curves of five split modes on Lua AWFY Bounce over 40 invocations">']
    out.append('<style>.ax{stroke:#999;stroke-width:1}.gl{stroke:#ecece6;stroke-width:1}'
               '.sm{font:11px -apple-system,Segoe UI,sans-serif;fill:#555}'
               '.lb{font:600 12px -apple-system,Segoe UI,sans-serif;fill:#222}</style>')
    # measurement window band reps 6..12
    out.append(f'<rect x="{X(5.5):.1f}" y="{y1}" width="{X(12.5)-X(5.5):.1f}" height="{y0-y1}" '
               'fill="#fdecea" opacity="0.8"/>')
    out.append(f'<text x="{(X(5.5)+X(12.5))/2:.1f}" y="{y1+14}" text-anchor="middle" class="sm" '
               'fill="#b03a2e">§6 window (5 warm-up + 7 measured)</text>')
    out.append(f'<rect x="{X(30.5):.1f}" y="{y1}" width="{X(40)-X(30.5):.1f}" height="{y0-y1}" '
               'fill="#e8f5e9" opacity="0.8"/>')
    out.append(f'<text x="{(X(30.5)+X(40))/2:.1f}" y="{y1+14}" text-anchor="middle" class="sm" '
               'fill="#2e7d32">still converging</text>')
    for v in (0, 20, 40, 60, 80, 100):
        out.append(f'<line x1="{x0}" y1="{Y(v):.1f}" x2="{x1}" y2="{Y(v):.1f}" class="gl"/>')
        out.append(f'<text x="{x0-6}" y="{Y(v)+4:.1f}" text-anchor="end" class="sm">{v}</text>')
    out.append(f'<line x1="{x0}" y1="{y0}" x2="{x1}" y2="{y0}" class="ax"/>')
    for i in (1, 5, 10, 15, 20, 25, 30, 35, 40):
        out.append(f'<text x="{X(i):.1f}" y="{y0+16}" text-anchor="middle" class="sm">{i}</text>')
    out.append(f'<text x="{(x0+x1)/2}" y="{y0+34}" text-anchor="middle" class="sm">'
               'invocation # in a fresh JVM (each = one full <tspan font-family="monospace">_start</tspan>)</text>')
    out.append(f'<text x="18" y="{(y0+y1)/2}" class="sm" transform="rotate(-90 18 {(y0+y1)/2})" '
               'text-anchor="middle">ms per invocation (clipped at 100)</text>')
    for k in ("unsplit", "stock_blind", "noprof_opt", "pgo_default", "pgo_i7k_hub"):
        pts = " ".join(f"{X(i+1):.1f},{Y(v):.1f}" for i, v in enumerate(curves[k][:n]))
        w = 2.4 if k in ("pgo_default", "stock_blind") else 1.6
        out.append(f'<polyline points="{pts}" fill="none" stroke="{colors[k]}" stroke-width="{w}"/>')
    lx = 520
    out.append(f'<rect x="{lx-8}" y="{Y(62)-12:.1f}" width="250" height="88" fill="#fff" opacity="0.9" stroke="#d8d8d8"/>')
    for j, k in enumerate(("unsplit", "stock_blind", "noprof_opt", "pgo_default", "pgo_i7k_hub")):
        yy = Y(62) + j * 16
        out.append(f'<line x1="{lx}" y1="{yy}" x2="{lx+22}" y2="{yy}" stroke="{colors[k]}" stroke-width="3"/>')
        out.append(f'<text x="{lx+28}" y="{yy+4}" class="sm">{names[k]}</text>')
    out.append('</svg>')
    return "\n".join(out)

# ----------------------------------------------------------------------------------------------
# Figure B: steady-state speedup vs upstream stock blind.
SPEED = [
    # workload, stock_ms, noprof, pgo_default, pgo_i7k_hub, x_rec
    ("Lua Bounce", 11.30, 10.49, 10.59, 8.93, 8.88),
    ("Lua Queens", 9.42, 8.32, 8.23, 6.90, 7.12),
    ("Lua Sieve", 4.48, 3.79, 4.07, 3.24, 3.11),
    ("QJS Sieve", 42.90, 40.01, 41.38, 38.95, 40.54),
    ("SQLite", 579, 589, 540, 549, 556),
    ("i8080", 2419.57, 1739.67, 2480.16, 1504.25, 1266.21),
    ("binjgb", 902.38, 421.15, 462.61, 388.63, 358.65),
]

def fig_speedup():
    W, H = 920, 320
    x0, y0, y1 = 60, 260, 40
    smax = 2.6
    def Y(s):
        return y0 - s / smax * (y0 - y1)
    cols = ["#b07aa1", "#4e79a7", "#2e7d32", "#6a3d9a"]
    labels = ["no-profile opt", "pgo_default", "pgo inline7k+hub", "recommended (x_rec)"]
    out = [f'<svg viewBox="0 0 {W} {H}" xmlns="http://www.w3.org/2000/svg" role="img" '
           'aria-label="Steady-state speedup over upstream stock blind splitting, by workload and mode">']
    out.append('<style>.ax{stroke:#999;stroke-width:1}.gl{stroke:#ecece6;stroke-width:1}'
               '.sm{font:11px -apple-system,Segoe UI,sans-serif;fill:#555}'
               '.lbl{font:600 11.5px -apple-system,Segoe UI,sans-serif;fill:#222}'
               '.num{font:600 9.5px ui-monospace,Menlo,monospace;fill:#222}</style>')
    for s in (0.5, 1.0, 1.5, 2.0, 2.5):
        cls = 'stroke="#999" stroke-dasharray="3,3"' if s == 1.0 else 'class="gl"'
        out.append(f'<line x1="{x0}" y1="{Y(s):.1f}" x2="905" y2="{Y(s):.1f}" {cls}/>')
        out.append(f'<text x="{x0-6}" y="{Y(s)+4:.1f}" text-anchor="end" class="sm">{s:.1f}&#215;</text>')
    out.append(f'<line x1="{x0}" y1="{y0}" x2="905" y2="{y0}" class="ax"/>')
    gw = (905 - x0) / len(SPEED)
    bw = 22
    for g, (name, stock, *vals) in enumerate(SPEED):
        gx = x0 + g * gw + (gw - 4 * bw - 6) / 2
        for k, v in enumerate(vals):
            s = stock / v
            bx = gx + k * (bw + 2)
            out.append(f'<rect x="{bx:.1f}" y="{Y(s):.1f}" width="{bw}" height="{y0-Y(s):.1f}" fill="{cols[k]}"/>')
            out.append(f'<text x="{bx+bw/2:.1f}" y="{Y(s)-4:.1f}" text-anchor="middle" class="num">{s:.2f}</text>')
        out.append(f'<text x="{gx+2*bw+3:.1f}" y="{y0+18}" text-anchor="middle" class="lbl">{name}</text>')
    for k, lab in enumerate(labels):
        lx = 80 + k * 190
        out.append(f'<rect x="{lx}" y="12" width="12" height="12" fill="{cols[k]}"/>')
        out.append(f'<text x="{lx+17}" y="22" class="sm">{lab}</text>')
    out.append('</svg>')
    return "\n".join(out)

# ----------------------------------------------------------------------------------------------
# Figure C: C2 DesiredMethodLimit budget.
def fig_dml():
    W, H = 920, 230
    x0, x1 = 250, 880
    scale = (x1 - x0) / 12000.0
    rows = [
        ("unsplit func_4 (C2 forced)", 11388, "helper roots: 0 inlined / 533&#8211;620 refused (size &gt; DesiredMethodLimit)"),
        ("stock blind hot chunk1", 7803, "2 inlined / 351 refused (size &gt; DesiredMethodLimit)"),
        ("pgo_default hot chunk2", 6560, "11&#8211;20 inlined / 90&#8211;646 refused (mostly low call-site frequency)"),
        ("hot-trimmed chunk90", 3368, "25&#8211;46 inlined / 0&#8211;4 refused"),
    ]
    out = [f'<svg viewBox="0 0 {W} {H}" xmlns="http://www.w3.org/2000/svg" role="img" '
           'aria-label="How much of C2 DesiredMethodLimit inlining budget is left for each root method">']
    out.append('<style>.sm{font:11px -apple-system,Segoe UI,sans-serif;fill:#555}'
               '.lbl{font:600 12px -apple-system,Segoe UI,sans-serif;fill:#222}'
               '.num{font:600 10px ui-monospace,Menlo,monospace;fill:#fff}</style>')
    dml_x = x0 + 8000 * scale
    out.append(f'<line x1="{dml_x:.1f}" y1="20" x2="{dml_x:.1f}" y2="{H-20}" stroke="#b03a2e" stroke-width="1.5" stroke-dasharray="4,3"/>')
    out.append(f'<text x="{dml_x-4:.1f}" y="18" text-anchor="end" class="sm" fill="#b03a2e">C2 DesiredMethodLimit = 8,000 B (root + all inlined bytecode)</text>')
    for r, (name, root, note) in enumerate(rows):
        y = 34 + r * 46
        out.append(f'<text x="{x0-8}" y="{y+14}" text-anchor="end" class="lbl">{name}</text>')
        out.append(f'<rect x="{x0}" y="{y}" width="{root*scale:.1f}" height="20" fill="#4e79a7"/>')
        out.append(f'<text x="{x0+6}" y="{y+14}" class="num">root {root:,} B</text>')
        left = max(0, 8000 - root)
        if left > 0:
            out.append(f'<rect x="{x0+root*scale:.1f}" y="{y}" width="{left*scale:.1f}" height="20" fill="#e8f5e9" stroke="#2e7d32"/>')
            out.append(f'<text x="{dml_x+6:.1f}" y="{y+14}" class="sm" fill="#2e7d32">{left:,} B left &#8776; {left//223} int-helper sites</text>')
        else:
            out.append(f'<text x="{x0+root*scale+6:.1f}" y="{y+14}" class="sm" fill="#b03a2e">no budget left</text>')
        out.append(f'<text x="{x0}" y="{y+34}" class="sm">{note}</text>')
    out.append('</svg>')
    return "\n".join(out)

# ----------------------------------------------------------------------------------------------
# Figure D: i8080 dispatch loop, chunk assignment before/after.
def fig_hub():
    W, H = 920, 330
    def panel(ox, title, hub_chunk_color, loop_color, caption):
        o = []
        o.append(f'<text x="{ox+200}" y="22" text-anchor="middle" class="lbl">{title}</text>')
        nodes = [("b5 loop hdr", 60, 50), ("b8&#8211;b10 fetch", 60, 100), ("b12 HUB br_table 240 tgts", 60, 150),
                 ("b204 49.4%", 10, 205), ("b135 49.4%", 140, 205), ("238 other handlers 1.2%", 270, 205),
                 ("b253 join", 60, 255)]
        cols = [loop_color, loop_color, hub_chunk_color, loop_color, loop_color, "#f6f6f2", loop_color]
        for (name, x, y), c in zip(nodes, cols):
            w = 230 if "HUB" in name else (130 if x < 250 else 140)
            if "HUB" in name:
                x = 40
            o.append(f'<rect x="{ox+x}" y="{y}" width="{w}" height="30" rx="4" fill="{c}" stroke="#444"/>')
            o.append(f'<text x="{ox+x+w/2}" y="{y+19}" text-anchor="middle" class="sm" fill="#111">{name}</text>')
        crossing = hub_chunk_color != loop_color
        edges = [((125, 80), (125, 100), False), ((125, 130), (125, 150), crossing),
                 ((100, 180), (75, 205), crossing), ((180, 180), (205, 205), crossing),
                 ((250, 180), (330, 205), False), ((75, 235), (100, 255), False),
                 ((205, 235), (160, 255), False), ((330, 235), (185, 262), False)]
        for (x1, y1), (x2, y2), red in edges:
            col = "#b03a2e" if red else "#555"
            o.append(f'<line x1="{ox+x1}" y1="{y1}" x2="{ox+x2}" y2="{y2}" stroke="{col}" '
                     f'stroke-width="{2.2 if red else 1.2}" marker-end="url(#s8hubarr{"r" if red else ""})"/>')
        o.append(f'<path d="M {ox+60} 270 C {ox+5} 270, {ox+5} 65, {ox+58} 65" fill="none" stroke="#555" '
                 'stroke-width="1.2" stroke-dasharray="4,3" marker-end="url(#s8hubarr)"/>')
        o.append(f'<text x="{ox+8}" y="168" class="sm" fill="#555" text-anchor="middle" '
                 f'transform="rotate(-90 {ox+8} 168)">back edge</text>')
        o.append(f'<text x="{ox+200}" y="302" text-anchor="middle" class="sm">{caption}</text>')
        return "\n".join(o)
    out = [f'<svg viewBox="0 0 {W} {H}" xmlns="http://www.w3.org/2000/svg" role="img" '
           'aria-label="i8080 emulator loop: chunk assignment of hub and handlers before and after the fix">']
    out.append('<style>.sm{font:11px -apple-system,Segoe UI,sans-serif}'
               '.lbl{font:600 12.5px -apple-system,Segoe UI,sans-serif;fill:#222}</style>')
    out.append('<defs><marker id="s8hubarr" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse"><path d="M 0 1 L 10 5 L 0 9 z" fill="#555"/></marker>'
               '<marker id="s8hubarrr" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse"><path d="M 0 1 L 10 5 L 0 9 z" fill="#b03a2e"/></marker></defs>')
    out.append(panel(10, "pgo_default: hub isolated in chunk1", "#fde2c4", "#cfe0f1",
                     "red = chunk crossing; every emulated instruction crosses twice (67.9 M)"))
    out.append(panel(470, "cold-exit sharing (+hot-trim): one hot chunk", "#cfe0f1", "#cfe0f1",
                     "hub + 2 hot handlers + loop in one 3.4 KB chunk (0.56 M crossings)"))
    out.append('<rect x="440" y="40" width="2" height="230" fill="#d8d8d8"/>')
    out.append('<rect x="330" y="316" width="12" height="10" fill="#cfe0f1" stroke="#444"/><text x="346" y="325" class="sm" fill="#555">chunk holding the loop</text>')
    out.append('<rect x="490" y="316" width="12" height="10" fill="#fde2c4" stroke="#444"/><text x="506" y="325" class="sm" fill="#555">separate chunk (crossing via driver)</text>')
    out.append('<rect x="700" y="316" width="12" height="10" fill="#f6f6f2" stroke="#444"/><text x="716" y="325" class="sm" fill="#555">cold / other chunks</text>')
    out.append('</svg>')
    return "\n".join(out)

# ----------------------------------------------------------------------------------------------
SECTION = """
<!-- S8-BEGIN -->
<h2 id="s8">8. Deep-Dive Investigation (2026-11-26): Why PGO Gains Looked Small, Why Blind Sometimes Won, and How to Fix It</h2>

<div class="callout warn">
  <p><strong>Headline.</strong> The &ldquo;~10% PGO vs blind&rdquo; and the &ldquo;blind beats PGO&rdquo; rows in &sect;6 are mostly
  <em>measurement artifacts</em> (JIT warm-up window, and a baseline that was not upstream). Measured at true steady state against
  upstream <code>8007f554</code>, the branch is <strong>1.04&times;&ndash;2.52&times;</strong> faster than stock blind splitting once three
  real defects are fixed. But the investigation also shows that most of that gain is <em>structural</em> (C2-inline-aware chunk sizing,
  hub threading), not the profile itself: on HotSpot the profile adds only <strong>~1&ndash;8%</strong> on interpreters and SQLite and
  <strong>~21%</strong> on the i8080 emulator. Two real <span class="badge warn">bugs</span> were found: packed cold chunks &gt;&nbsp;8&nbsp;KB are never JIT-compiled
  (under profile mismatch PGO became <strong>53% slower</strong> than blind) and cold chunks &gt;&nbsp;32&nbsp;KB can crash ASM (module compile failure).</p>
  <p><strong>Update 2026-11-27:</strong> the P0/P1 fixes of &sect;8.10 are now applied on the branch and are the new defaults; re-measured in <a href="#s8-15">&sect;8.15</a>.
  Why QuickJS and SQLite gain little over blind (and a planner-fallback bug found on the way): <a href="#s8-16">&sect;8.16</a>.
  What else could be ported from the Binaryen splitter: <a href="#s8-17">&sect;8.17</a>; what Binaryen could take from this port, measured and partly implemented: <a href="#s8-18">&sect;8.18</a>; splitting techniques neither splitter uses yet: <a href="#s8-19">&sect;8.19</a>.</p>
</div>

<div class="cards">
  <div class="card"><div class="k">Blind &ldquo;wins&rdquo; in &sect;6</div><div class="v">Warm-up artifact</div>
    <div class="n">Lua Bounce: reps 6&ndash;12 reproduce &sect;6 exactly (30.2 vs 22.5 ms); after convergence PGO is <strong>faster</strong> (10.59 vs 11.30 ms).</div></div>
  <div class="card"><div class="k">Real PGO loss</div><div class="v">Hub isolation</div>
    <div class="n">i8080/binjgb: exit-store pricing makes a 1.3 KB hot loop cost 9.2 KB &rarr; dispatch hub split from its handlers &rarr; 2 crossings per emulated instruction.</div></div>
  <div class="card"><div class="k">Binding HotSpot limit</div><div class="v">C2 inline budget</div>
    <div class="n"><code>DesiredMethodLimit</code> counts the chunk itself; one int memory access costs 223 B of it. Small hot chunks beat few crossings.</div></div>
  <div class="card"><div class="k">Recommended config</div><div class="v">1.27&ndash;2.52&times;</div>
    <div class="n">vs upstream stock blind: Lua 1.27&ndash;1.44&times;, i8080 1.91&times;, binjgb 2.52&times;; robust to profile mismatch; SQLite compile 9.7 s &rarr; 3.4 s.</div></div>
</div>

<h3 id="s8-1">8.1 What was done (method, so every number below can be reproduced)</h3>
<ul>
  <li><strong>Code read:</strong> <code>PgoPartitioner</code>, <code>PgoSplitterEmitter</code>, <code>SplitterCfg</code>, <code>MethodSplitter.plan/planPgoTrampoline/planDirectWithProfile</code>,
      <code>MethodSplittingOptions</code>, <code>ProfileCollector</code>, Endive&rsquo;s memory/global emitters (<code>Emitters.emitLoadOrStore</code>, <code>Shaded.memoryRead*</code>,
      <code>ByteBufferMemory</code>/<code>ByteArrayMemory</code>), and the Binaryen reference in <code>gitlab/experimental</code> (inline-limit/inline-heat, cold-limit).</li>
  <li><strong>Three builds side by side:</strong> (1) this branch at <code>6ad3faf6</code> (unmodified), (2) a <code>git worktree</code> of upstream <code>8007f554</code> = the
      <em>real</em> stock blind splitter, (3) a scratch worktree of <code>6ad3faf6</code> with investigation-only knobs and a partition dump (<code>pgo-investigation/prototype-knobs.patch</code>).
      The branch itself was <strong>not modified</strong>.</li>
  <li><strong>New harness</strong> <code>pgo-investigation/harness/PgoBench.java</code>: one fresh JVM per arm (<code>-Xmx2g</code>, JDK 25.0.5 HotSpot, 16 cores), re-instantiates the
      module per invocation (same compiled classes), hashes guest stdout (timing lines stripped) &rarr; every arm below matched the unsplit stdout hash.
      <strong>Time-based steady state</strong>: keep invoking for 10&ndash;24 s, report the median of the <em>last</em> 30 (AWFY) / 4&ndash;10 (emulators, SQLite) invocations.
      Every arm waited for 1-min load &lt; 2.5 (<code>gate.sh</code>).</li>
  <li><strong>Profiles</strong> collected with the branch&rsquo;s own <code>ProfileCollector</code> (Lua/QJS: merged Bounce+Queens+Sieve <code>1 1</code>; i8080 no args; binjgb <code>200</code>; SQLite no args),
      plus a <em>cross-validation</em> profile (Lua trained on Sieve only).</li>
  <li><strong>HotSpot evidence:</strong> <code>-XX:+LogCompilation</code> XML per arm, parsed by <code>logcomp.py</code> (every tier-4 task: bytecode size, OSR bci, duration, inline
      successes/failures of Endive&rsquo;s memory/global helper roots with the C2 reason); flag experiments (<code>-XX:-ClipInlining</code>,
      <code>MinInlineFrequencyRatio=0</code>, <code>-XX:-DontCompileHugeMethods</code>, <code>CompileCommand=inline</code>); JFR sampling of the compiler itself.</li>
  <li><strong>Fork variance</strong> (3 JVMs): Lua Queens &plusmn;3%; i8080 stock blind 2,420/2,421/2,421 ms; i8080 <code>pgo_default</code> is <em>bimodal</em> (2,480/2,757/2,783 ms).</li>
</ul>

<h3 id="s8-2">8.2 Finding 1 &mdash; the &sect;6 window measured JIT warm-up, not steady state</h3>
<p><strong>Plain version:</strong> HotSpot needs a while to compile hot methods with its optimizing compiler (C2). Each AWFY <code>Bounce 1 1</code> invocation is only ~10&ndash;80&nbsp;ms, so
&ldquo;5 warm-up + 7 measured&rdquo; ends after ~0.5&nbsp;s of guest time &mdash; right in the middle of the compile storm. Whichever layout happens to finish compiling earlier
&ldquo;wins&rdquo;, independent of its final speed.</p>
<div class="fig">
@@fig_warmup@@
  <p class="cap"><strong>Figure 4.</strong> Per-invocation time of Lua AWFY <code>Bounce 1 1</code> in a fresh JVM (raw data: <code>results/lua_bounce_curve.jsonl</code>). Inside the red band
  (the &sect;6 window) <code>pgo_default</code> sits at ~30&nbsp;ms and stock blind at ~22&nbsp;ms &mdash; medians <strong>30.21</strong> vs <strong>22.50</strong>&nbsp;ms, reproducing &sect;6&rsquo;s 30.82 vs 22.85 (&ldquo;0.74&times;&rdquo;).
  All split modes are still improving at invocation 40; the long-run medians (&sect;8.4) are 10.59 (pgo_default) vs 11.30 ms (stock blind).</p>
</div>
<p><strong>Why the transient is long and layout-dependent (HotSpot details):</strong></p>
<ul>
  <li><strong>Tier-4 recompilation churn.</strong> Every hot chunk was C2-compiled 2&ndash;7 times (normal + OSR entries, then again after deoptimization when a handler path unseen in
      the tier-3 profile is taken &mdash; uncommon traps on <code>unstable_if</code>). Big multi-entry chunks deopt more often because they contain more rarely-taken paths.</li>
  <li><strong>C1 bailouts on big chunks.</strong> Tier-3 C1 compiles of generated methods &ge;&nbsp;~6.4&nbsp;KB fail with <code>out of virtual registers in linear scan</code>
      (failed: 6,415 / 6,471 / 6,533 / 6,560 / 6,616 / 7,076 / 7,308 / 7,518 / 7,686 / 7,803 / 11,388 B; succeeded: 5,291 / 5,973 / 6,375 / 6,512 / 6,566 B). The method then stays
      <em>interpreted</em> until C2 is ready. Packing hot chunks to 7&ndash;8&nbsp;KB (both blind and pgo_default do) therefore lengthens warm-up.</li>
  <li><strong>Long-running loops are OSR-compiled.</strong> The profiles show the hot functions are entered rarely: Lua <code>luaV_execute</code> (func 434) has <strong>10</strong> entries for
      75.8% of all block executions, i8080 func 4 and binjgb func 7 have <strong>1</strong> entry. Their speed depends on OSR compiles of whatever chunk holds the loop.</li>
</ul>

<h3 id="s8-3">8.3 Finding 2 &mdash; the &sect;6 &ldquo;stock blind&rdquo; baseline was (most likely) this branch&rsquo;s no-profile mode</h3>
<table>
  <thead><tr><th>binjgb 200 frames (steady)</th><th class="num">&sect;6 table</th><th class="num">this run</th></tr></thead>
  <tbody>
    <tr><td>&ldquo;stock_blind&rdquo; (&sect;6) vs upstream <code>8007f554</code> <code>withMethodSplitting(true)</code></td><td class="num">430.21</td><td class="num"><strong>902.38</strong></td></tr>
    <tr><td>this branch, splitting on, no profile (<code>no_profile_opt</code>)</td><td class="num">&mdash;</td><td class="num"><strong>421.15</strong></td></tr>
    <tr><td><code>pgo_default</code></td><td class="num">471.52</td><td class="num">462.61</td></tr>
    <tr><td><code>pgo_inline7k_hub</code></td><td class="num">394.36</td><td class="num">388.63</td></tr>
  </tbody>
</table>
<p>The PGO arms reproduce &sect;6 within 2%, but &sect;6&rsquo;s blind number matches the <em>branch&rsquo;s own</em> no-profile mode (which already contains liveness pruning, multi-entry chunks,
exit-specific stores, sparse switches &hellip;), not upstream. &ldquo;PGO vs blind&rdquo; in &sect;6 therefore measured <em>the profile&rsquo;s marginal value on top of the new structural splitter</em> &mdash;
which really is small (&sect;8.9) &mdash; not the value of this work vs upstream (SQLite&rsquo;s &sect;6 blind number 610.7 does match upstream 578.9 &plusmn; noise, so the mix-up may be per-workload).</p>

<h3 id="s8-4">8.4 Steady-state results (all arms)</h3>
<div class="fig">
@@fig_speedup@@
  <p class="cap"><strong>Figure 5.</strong> Steady-state speedup over <strong>upstream</strong> stock blind splitting (higher is better). <em>x_rec</em> = recommended configuration from &sect;8.10
  (cold chunks &le;&nbsp;8&nbsp;KB, cold-exit sharing, <code>inlineLimit=7000</code>, hub threading). i8080 <code>pgo_default</code> is below 1.0 (2,480 ms; other forks 2,757/2,783 ms).</p>
</div>
<table>
  <thead><tr><th>Workload (ms, median of last N)</th><th class="num">unsplit</th><th class="num">unsplit + C2 forced<br><small><code>-DontCompileHugeMethods</code></small></th><th class="num">stock blind<br><small>upstream</small></th><th class="num">no-profile opt</th><th class="num">no-profile<br>i7k+hub</th><th class="num">pgo_default</th><th class="num">pgo i7k</th><th class="num">pgo i7k+hub</th><th class="num"><strong>x_rec</strong></th></tr></thead>
  <tbody>
    <tr><td>Lua AWFY Bounce</td><td class="num">72.74</td><td class="num">11.03</td><td class="num">11.30</td><td class="num">10.49</td><td class="num">8.93</td><td class="num">10.59</td><td class="num">9.57</td><td class="num">8.93</td><td class="num"><strong>8.88</strong></td></tr>
    <tr><td>Lua AWFY Queens</td><td class="num">66.13</td><td class="num">9.28</td><td class="num">9.42 / 9.86 / 9.80</td><td class="num">8.32</td><td class="num">7.19</td><td class="num">8.23 / 8.49 / 8.41</td><td class="num">7.85</td><td class="num"><strong>6.90</strong> / 7.08 / 6.97</td><td class="num">7.12</td></tr>
    <tr><td>Lua AWFY Sieve</td><td class="num">34.16</td><td class="num">4.52</td><td class="num">4.48</td><td class="num">3.79</td><td class="num">3.36</td><td class="num">4.07</td><td class="num">3.59</td><td class="num">3.24</td><td class="num"><strong>3.11</strong></td></tr>
    <tr><td>QJS AWFY Bounce</td><td class="num">&mdash;</td><td class="num">&mdash;</td><td class="num">48.75</td><td class="num">46.07</td><td class="num">45.15</td><td class="num">47.54</td><td class="num">&mdash;</td><td class="num">45.11</td><td class="num"><strong>44.42</strong>&#8224;</td></tr>
    <tr><td>QJS AWFY Queens</td><td class="num">&mdash;</td><td class="num">&mdash;</td><td class="num">49.42</td><td class="num">46.80</td><td class="num">&mdash;</td><td class="num">48.51</td><td class="num">&mdash;</td><td class="num">45.44</td><td class="num"><strong>45.10</strong>&#8224;</td></tr>
    <tr><td>QJS AWFY Sieve</td><td class="num">&mdash;</td><td class="num">&mdash;</td><td class="num">42.90</td><td class="num">40.01</td><td class="num">&mdash;</td><td class="num">41.38</td><td class="num">&mdash;</td><td class="num"><strong>38.95</strong></td><td class="num">40.54</td></tr>
    <tr><td>SQLite 3.53</td><td class="num">&mdash;</td><td class="num">&mdash;</td><td class="num">578.92</td><td class="num">588.55</td><td class="num">582.56</td><td class="num"><strong>539.59</strong></td><td class="num">&mdash;</td><td class="num">549.34</td><td class="num">555.94</td></tr>
    <tr><td>i8080</td><td class="num">&mdash;</td><td class="num">2,463</td><td class="num">2,420</td><td class="num">1,740</td><td class="num">1,528</td><td class="num">2,480 / 2,757 / 2,783</td><td class="num">1,480</td><td class="num">1,504</td><td class="num"><strong>1,266</strong> / 1,242&#8224;</td></tr>
    <tr><td>binjgb (200 frames)</td><td class="num">1,945</td><td class="num">&mdash;</td><td class="num">902</td><td class="num">421</td><td class="num">376</td><td class="num">463</td><td class="num">388</td><td class="num">389</td><td class="num"><strong>359</strong></td></tr>
  </tbody>
</table>
<p><small>&#8224; same knobs without the 8&nbsp;KB cold cap (<code>x_coldexit_i7k_hub</code>). Multiple values = independent JVM forks. Compile time (SQLite): stock 1.2&nbsp;s, no-profile 3.3&nbsp;s,
pgo_default 9.7&nbsp;s, pgo i7k+hub 9.9&nbsp;s, cold-exit prototype 15.3&nbsp;s, <strong>x_rec 3.4&nbsp;s</strong>. Raw lines: <code>pgo-investigation/results/*.txt</code>.</small></p>
<p><strong>Notable:</strong> good splitting beats letting C2 compile the <em>whole</em> unsplit function (column 2): i8080 1,266 vs 2,463&nbsp;ms, Lua 1.24&ndash;1.45&times;. Splitting on HotSpot is not just
about clearing the 8,000&nbsp;B <code>HugeMethodLimit</code> gate &mdash; it is how C2 gets inlining budget back (&sect;8.5).</p>

<h3 id="s8-5">8.5 How HotSpot C1/C2 actually treat the chunks</h3>
<p><strong>Plain version:</strong> every Wasm memory access becomes a call to a tiny helper (<code>Shaded.memoryReadInt</code> &rarr; <code>Memory.readInt</code> &rarr; <code>ByteBuffer.getInt</code> &hellip;). It is only fast if
C2 <em>inlines</em> that call chain. C2 inlines into one compiled method until the method plus everything inlined reaches 8,000 bytecode bytes. A chunk that is itself 7&nbsp;KB therefore has room
for about four memory accesses &mdash; the rest become real calls. So on HotSpot a <em>small</em> hot chunk is fast, and a big one is slow even if nothing ever leaves it.</p>
<div class="fig">
@@fig_dml@@
  <p class="cap"><strong>Figure 6.</strong> Root bytecode size vs C2&rsquo;s <code>DesiredMethodLimit</code> (<code>ClipInlining</code> compares <code>count_inline_bcs()</code> &mdash; root + inlined &mdash; against 8,000).
  Numbers from i8080 <code>LogCompilation</code> tier-4 tasks (<code>jit-summaries/i8080_*.txt</code>).</p>
</div>
<table>
  <thead><tr><th>HotSpot mechanism (JDK 25 defaults)</th><th>Effect on Endive chunks (measured)</th><th>Consequence for the splitter</th></tr></thead>
  <tbody>
    <tr><td><code>DontCompileHugeMethods</code> + <code>HugeMethodLimit=8000</code></td><td>Methods &gt;&nbsp;8,000&nbsp;B are never JIT-compiled (interpreted forever).</td><td>Applies to <em>packed cold chunks</em> too (up to 44&nbsp;KB today) &rarr; profile-mismatch cliff (&sect;8.7).</td></tr>
    <tr><td>C2 <code>DesiredMethodLimit=8000</code> / <code>ClipInlining</code></td><td>Inline cost per helper root, incl. its whole inline tree, measured from <code>&lt;parse&gt;</code> trees:
        <code>ByteBufferMemory</code>: readInt 223, writeInt 241, readLong 226, writeLong 248, readShort 223, readByte 85, writeByte 93, readGlobal 107, writeGlobal 109 B.
        <code>ByteArrayMemory</code>: readByte 49, writeByte 54, readInt/Short 290, writeInt/Short 359 B.</td><td>The branch&rsquo;s 230/100 B charges are right for int accesses, 2.5&ndash;4.7&times; too high for byte accesses and too low for ByteArray int/short. Charge per width &amp; backend.</td></tr>
    <tr><td>C2 <code>MinInlineFrequencyRatio=0.0085</code></td><td><code>low call site frequency</code>: in a multi-entry chunk invoked once per crossing, each of 240 handlers runs on &lt;&nbsp;1% of invocations &rarr; 634 refusals in i8080 <code>pgo_default</code> chunk2.</td><td>Multi-entry &ldquo;all handlers&rdquo; chunks lose inlining twice; setting the ratio to 0 did <em>not</em> rescue it (2,857&nbsp;ms) because the crossings remain.</td></tr>
    <tr><td>C1 linear-scan register allocator</td><td>Bails out &ge;&nbsp;~6.4&nbsp;KB generated bytecode (&sect;8.2).</td><td>Hot chunks &le;&nbsp;~6&nbsp;KB also warm up faster.</td></tr>
    <tr><td>OSR + tiered deopt/recompile</td><td>Single-entry emulator loops run in OSR code; hot chunks recompiled 2&ndash;7&times;.</td><td>Steady state needs seconds, not 12 invocations.</td></tr>
    <tr><td>C2 does intra-method PGO itself</td><td>Tier-3 branch/call profiles &rarr; uncommon traps for never-taken paths, frequency-based block layout, profile-driven inlining.</td><td><strong>The Endive profile only adds information at method boundaries</strong> (which blocks share a chunk). That is why its marginal value is small on HotSpot, unlike V8/Binaryen where Wasm tiers do not speculate on branch profiles.</td></tr>
  </tbody>
</table>
<p><strong>Flag experiments (i8080, ms):</strong> lifting the inline cap helps the blind layouts but not <code>pgo_default</code>, proving its problem is structural:
stock blind 2,420 &rarr; 1,668 (<code>-ClipInlining</code> + <code>MinInlineFrequencyRatio=0</code>); no-profile 1,740 &rarr; 1,562 (<code>-ClipInlining</code>);
<code>pgo_default</code> 2,480 &rarr; 2,809&ndash;3,058 (worse). Forcing helper inlining with <code>CompileCommand=inline</code> (4,732 forced, 801 still refused by DML): stock 2,178, pgo_default 2,851,
x_rec 1,246 &mdash; the fixed layout already gets the inlining without JVM flags.
<strong>Module-wide C2 helper-root inlines (OK / refused):</strong> i8080 pgo_default 121 / 1,201; i8080 hot-trimmed 476 / 621; i8080 unsplit-C2 78 / 1,860;
Lua blind 1,689 / 1,851; Lua pgo_default 1,689 / 2,064; Lua pgo inline7k 1,799 / 1,039. In Lua, unsplit sub-8&nbsp;KB functions are starved too
(<code>func_515</code> 6,566&nbsp;B: 10 inlined / 391 refused; <code>chunk0_func_254</code> 6,533&nbsp;B: 12 / 252&ndash;254) &mdash; untouched by every split mode.</p>

<h3 id="s8-6">8.6 Finding 3 &mdash; why blind really beat PGO on i8080/binjgb: the exit-store price isolates the dispatch hub</h3>
<p><strong>Plain version:</strong> an emulator loop is &ldquo;fetch &rarr; big switch (hub) &rarr; one of 240 handlers &rarr; back&rdquo;. On i8080 <strong>two</strong> handlers cover 98.8% of all dispatches,
and the whole hot cycle is only 1.3&nbsp;KB &mdash; it fits in one chunk with room to spare. But the partitioner believed putting the hub into the hot chunk would cost 9.2&nbsp;KB, because every one of
the 241 switch targets that stay outside would get its own exit stub with its own &ldquo;store these locals back&rdquo; sequence. So it kept the hub out, and every emulated instruction had to leave
the chunk and come back.</p>
<div class="fig">
@@fig_hub@@
  <p class="cap"><strong>Figure 7.</strong> i8080 func 4 (13,475&nbsp;B, 1 entry, 237.8&nbsp;M block executions). Left: <code>pgo_default</code> puts hub b12 into chunk1 and the loop + handlers into chunk2 (159 entries);
  predicted crossings <strong>67,942,624 = 2 &times; 33,971,311</strong> emulated instructions. Right: with cold exits priced/emitted via the shared tail, the hub joins the loop.</p>
</div>
<table>
  <thead><tr><th><code>priceBlocks</code> of the 8 blocks with count &ge;&nbsp;1% of hottest (i8080)</th><th class="num">body</th><th class="num">exit stubs</th><th class="num">extra exit stores</th><th class="num">estimate</th><th class="num">rung budget</th></tr></thead>
  <tbody>
    <tr><td>branch as-is (<code>exitSpecificStoreBacks=true</code>)</td><td class="num">1,295</td><td class="num">2,410</td><td class="num"><strong>5,269</strong></td><td class="num"><strong>9,177</strong></td><td class="num">7,936 &rarr; infeasible</td></tr>
    <tr><td>&ldquo;never-taken exits share the tail&rdquo; (count == 0)</td><td class="num">1,295</td><td class="num">2,410</td><td class="num">4,620</td><td class="num">8,528</td><td class="num">still infeasible (212 of 240 handlers ran &ge;&nbsp;once)</td></tr>
    <tr><td><strong>exits taken &le;&nbsp;0.1% of the chunk&rsquo;s hottest block share the tail</strong></td><td class="num">1,295</td><td class="num">2,410</td><td class="num"><strong>44</strong></td><td class="num"><strong>~3,900</strong></td><td class="num">fits</td></tr>
    <tr><td><code>exitSpecificStoreBacks=false</code> (existing option)</td><td class="num">1,295</td><td class="num">2,410</td><td class="num">0</td><td class="num">3,908</td><td class="num">fits</td></tr>
  </tbody>
</table>
<p>Growth trace (<code>pgo.x.trace</code>): from seed b5 the partitioner adds b8, b253, b9, b10, b204, b135 (estimate 546&nbsp;B), then tries the hub b12 &rarr; 8,528&ndash;9,810&nbsp;B, <code>fits=false</code>,
and <em>re-prices it at least 13 more times</em> as its frontier weight decays (each retry is a full re-price). The rest of the function is then packed around the isolated hub.
<strong>binjgb</strong> func 7 shows the same pattern: <code>pgo_default</code> handler chunk 7,805&nbsp;B with 83 entries and 366 memory sites, 3.2&nbsp;M crossings; with cold-exit sharing 0.46&nbsp;M (&minus;86%).
<strong>Handler skew</strong> (from the profiles): i8080 2 of 240 targets cover 98.8%; binjgb 3 of 256 cover 99%; Lua 16 of 83 cover 90%; QJS 26 of 220 cover 90%.</p>
<p><strong>Effect (i8080, ms):</strong> pgo_default 2,480 &rarr; exit-stores off 1,786 &rarr; + inline7k 1,384; cold-exit sharing 1,791; cold-exit + hot-trim 1,416;
cold-exit + inline7k 1,390 &rarr; + hub <strong>1,242&ndash;1,266</strong> (profile-free inline7k + hub: 1,528); with <code>ByteArrayMemory</code> cold-exit + inline7k reaches <strong>796</strong> (stock blind on ByteArrayMemory: 1,522).</p>

<h3 id="s8-7">8.7 Finding 4 &mdash; &ldquo;fill the chunk to the budget&rdquo; is the wrong objective for C2</h3>
<p>Once the hub is in, the seed chunk keeps growing over lukewarm handlers until the 7.2&ndash;7.9&nbsp;KB rung is full (i8080 chunk6: 7,095&nbsp;B, 100 blocks, 221 memory sites, 100% weight). C2 then
refuses 211&ndash;212 helper-root inlines in it (10&ndash;11 inlined). Crossings and inline budget pull in opposite directions, and on HotSpot the budget usually wins:</p>
<table>
  <thead><tr><th>Lua func 434 (luaV_execute) partition</th><th class="num">predicted crossings</th><th class="num">Bounce</th><th class="num">Queens</th><th class="num">Sieve</th></tr></thead>
  <tbody>
    <tr><td><code>pgo_default</code> (hot chunk 6.5&nbsp;KB, 70% weight)</td><td class="num">430,456</td><td class="num">10.59</td><td class="num">8.23</td><td class="num">4.07</td></tr>
    <tr><td>cold-exit + hot-trim (few big hot chunks)</td><td class="num"><strong>5,636</strong></td><td class="num">12.73</td><td class="num">9.72</td><td class="num">4.90</td></tr>
    <tr><td>cold-exit + trim + inline7k (executed-site charges)</td><td class="num">652,730</td><td class="num">9.05</td><td class="num">7.37</td><td class="num">3.73</td></tr>
    <tr><td>x_rec (cold-exit + inline7k + hub + cold&nbsp;&le;&nbsp;8&nbsp;KB)</td><td class="num">(hub replicas)</td><td class="num"><strong>8.88</strong></td><td class="num">7.12</td><td class="num"><strong>3.11</strong></td></tr>
  </tbody>
</table>
<p>98.7% fewer crossings made Lua <em>slower</em>; the marginal crossing cost measured on i8080 is only ~1.3&nbsp;ns for a single-entry chunk (68.1&nbsp;M vs 0.76&nbsp;M crossings: 1,480 vs 1,390&nbsp;ms) and
~10&nbsp;ns into a 159-entry chunk. The right objective is <em>minimise crossings subject to every hot chunk&rsquo;s C2 demand (bytes + executed helper charges) &le;&nbsp;DML</em>, i.e. what
<code>inlineLimit</code> approximates &mdash; which is why <code>inlineLimit=7000</code> is the single most effective knob and should not default to 0.</p>

<h3 id="s8-8">8.8 Finding 5 <span class="badge warn">bug</span> &mdash; packed cold chunks &gt;&nbsp;8&nbsp;KB fall off the JIT under profile mismatch</h3>
<p><strong>Plain version:</strong> code the training run never executed is packed into big &ldquo;cold&rdquo; methods (up to 48&nbsp;KB). HotSpot refuses to JIT-compile any method above 8,000&nbsp;B. If production
input does run that code, it runs in the bytecode interpreter forever. Binaryen&rsquo;s <code>cold-limit@60000</code> is harmless in V8, but on HotSpot it is a cliff.</p>
<table>
  <thead><tr><th>Lua, profile trained on <strong>Sieve only</strong></th><th class="num">Bounce</th><th class="num">Queens</th></tr></thead>
  <tbody>
    <tr><td>stock blind (no profile)</td><td class="num">11.30</td><td class="num">9.42</td></tr>
    <tr><td><code>pgo_default</code></td><td class="num"><strong>17.30</strong> (53% slower)</td><td class="num"><strong>11.11</strong> (18% slower)</td></tr>
    <tr><td><code>pgo_inline7k_hub</code></td><td class="num">16.44</td><td class="num">10.22</td></tr>
    <tr><td>cold-exit + inline7k + hub (cold 32&nbsp;KB)</td><td class="num">17.40</td><td class="num">9.04</td></tr>
    <tr><td><strong>inline7k + hub + <code>coldChunkLimit=8000</code></strong></td><td class="num"><strong>8.80</strong></td><td class="num"><strong>7.29</strong></td></tr>
  </tbody>
</table>
<p>With matched profiles the 8&nbsp;KB cap costs nothing (Lua 8.97/7.26/3.12, binjgb 363, i8080 x_rec 1,266, QJS Sieve 39.95) and it <strong>cuts SQLite PGO compile time from 9.7&nbsp;s to 3.2&nbsp;s</strong>
(the cubic pricing, &sect;8.11, was dominated by packing 48&nbsp;KB cold chunks). <strong>Fix:</strong> default <code>coldChunkLimit = hugeMethodLimit</code> (8,000).</p>

<h3 id="s8-9">8.9 Finding 6 &mdash; how much is the profile itself worth? (answer to &ldquo;~10% seems low&rdquo;)</h3>
<table>
  <thead><tr><th>Workload</th><th class="num">split function&rsquo;s share of block executions</th><th class="num">no profile, inline7k+hub</th><th class="num">best with profile</th><th class="num">profile&rsquo;s own gain</th></tr></thead>
  <tbody>
    <tr><td>Lua AWFY (B/Q/S)</td><td class="num">75.8% (func 434)</td><td class="num">8.93 / 7.19 / 3.36</td><td class="num">8.88 / 6.90 / 3.11</td><td class="num">1% / 4% / 8%</td></tr>
    <tr><td>QJS AWFY Bounce</td><td class="num">21.7% (func 45)</td><td class="num">45.15</td><td class="num">44.09&ndash;44.42</td><td class="num">2%</td></tr>
    <tr><td>SQLite</td><td class="num">34.5% (func 77)</td><td class="num">582.56</td><td class="num">539.59</td><td class="num">8%</td></tr>
    <tr><td>binjgb</td><td class="num">31.0% (func 7)</td><td class="num">375.75</td><td class="num">358.65</td><td class="num">5%</td></tr>
    <tr><td>i8080</td><td class="num">100% (func 4)</td><td class="num">1,528</td><td class="num">1,242&ndash;1,266</td><td class="num">21%</td></tr>
  </tbody>
</table>
<p>Reasons the profile&rsquo;s value is bounded on HotSpot: <strong>(1) Amdahl</strong> &mdash; for QJS/SQLite the over-limit function is only 22&ndash;35% of the work; the rest is sub-8&nbsp;KB code no splitter touches
(<code>coldDmlSplitting</code> on: QJS 44.09 vs 45.11, Lua unchanged &mdash; negligible). <strong>(2)</strong> Both blind and PGO already remove the dominant cliff (interpreter &rarr; JIT, 2&ndash;25&times;).
<strong>(3)</strong> C2 already does intra-method PGO (&sect;8.5), so the Endive profile only decides chunk membership. <strong>(4)</strong> The binding constraint (C2 inline budget) is mostly profile-independent.
<strong>(5)</strong> In <code>pgo_default</code> the profile-specific decisions were partly <em>harmful</em> (hub isolation, 48&nbsp;KB cold chunks). The profile matters most where hot code is highly skewed and the whole
function is hot (i8080).</p>

<h3 id="s8-10">8.10 Recommendations (prioritised, with evidence)</h3>
<table>
  <thead><tr><th>#</th><th>Change</th><th>Evidence</th><th>Effort</th><th>Status (2026-11-27)</th></tr></thead>
  <tbody>
    <tr><td><span class="badge warn">P0</span></td><td><code>coldChunkLimit</code> default <strong>8,000</strong> (= <code>hugeMethodLimit</code>); hard-cap any chunk &lt;&nbsp;32,000&nbsp;B.</td><td>&sect;8.8 (53% slower than blind &rarr; 28% faster), &sect;8.12 crash, SQLite compile 9.7&rarr;3.2&nbsp;s.</td><td>1 line</td><td><span class="badge done">applied</span> &sect;8.15</td></tr>
    <tr><td><span class="badge warn">P0</span></td><td>Default <code>inlineLimit=7000</code> and <code>dispatchHubThreading=true</code> (also without profile).</td><td>Lua 1.27&ndash;1.38&times;, i8080 1.61&times;, binjgb 2.32&times; vs upstream; no-profile i7k+hub &asymp; best PGO on Lua.</td><td>defaults</td><td><span class="badge done">applied</span> &sect;8.15</td></tr>
    <tr><td><span class="badge plan">P1</span></td><td><strong>Cold-exit sharing:</strong> exits taken &le;&nbsp;0.1% of the chunk&rsquo;s hottest block use the shared union store tail (pricing <em>and</em> emission; the emitter already picks the shared tail when the set equals <code>stores</code>). Optionally dedupe identical exit store sets into shared tails.</td><td>i8080 hub price 9,177&rarr;3,908&nbsp;B; crossings 67.9&nbsp;M&rarr;248; i8080 2,480&rarr;1,266&nbsp;ms; binjgb 389&rarr;359.</td><td>~25 lines (patch below)</td><td><span class="badge done">applied</span> &sect;8.15</td></tr>
    <tr><td><span class="badge plan">P1</span></td><td>Width- and backend-aware inline charges; charge only executed sites (<code>blockCount&nbsp;&gt;&nbsp;0</code>).</td><td>&sect;8.5 cost table (byte 49&ndash;93 B vs int 223&ndash;359 B).</td><td>small</td><td><span class="badge warn">tried, reverted</span> &sect;8.15</td></tr>
    <tr><td><span class="badge plan">P1</span></td><td>Compile time: do not order blocks inside incremental pricing (only the <code>3&nbsp;B&nbsp;&times;&nbsp;brokenFallthroughs</code> term needs it), cache <code>fallsThroughToNext</code> per block, never retry a super-node that already failed <code>fits</code> at the same chunk size.</td><td>JFR: 75% of SQLite PGO compile in <code>priceBlocks</code>; 61% in <code>orderBlocksForFallthrough</code> (O(n&sup2;) per call &rArr; O(n&sup3;) growth).</td><td>small</td><td><span class="badge done">applied</span> &sect;8.15</td></tr>
    <tr><td><span class="badge plan">P2</span></td><td>Hub-aware seeding: seed = loop + hub + handlers greedily by <code>edgeWeight / (bytes + executed charges)</code> until C2 demand &le;&nbsp;DML&minus;margin; remaining handlers into small single-entry chunks with hub threading.</td><td>Handler skew &sect;8.6; &sect;8.7 objective.</td><td>medium</td><td><span class="badge drop">open</span></td></tr>
    <tr><td><span class="badge plan">P2</span></td><td>Keep hot chunks &le;&nbsp;~6&nbsp;KB (C1 bailout) and make resident mode possible when the hot loop does not contain block&nbsp;0.</td><td>&sect;8.2 C1 list; i8080/binjgb hot loops never resident.</td><td>small</td><td><span class="badge drop">open</span></td></tr>
    <tr><td><span class="badge plan">P2</span></td><td>Runtime: slimmer memory-helper inline trees (each int access burns 223&ndash;359 B of DML) or a ByteArray-backed default for emulator-style guests.</td><td>i8080 1,390&rarr;796&nbsp;ms with <code>ByteArrayMemory</code>.</td><td>runtime change</td><td><span class="badge drop">open</span></td></tr>
    <tr><td><span class="badge drop">P3</span></td><td>Methodology: time-based steady state (&ge;&nbsp;10&nbsp;s or CV&nbsp;&lt;&nbsp;1%), &ge;&nbsp;3 forks, upstream as the blind baseline, cross-validated profiles; consider JDK&nbsp;25 AOT cache with AOT method profiling (JEP&nbsp;515) for build-time-compiled modules to shorten warm-up.</td><td>&sect;8.2&ndash;8.3; i8080 pgo_default bimodal.</td><td>harness</td><td><span class="badge plan">harness only</span></td></tr>
  </tbody>
</table>

<h3 id="s8-11">8.11 Further oversights found while reading the code</h3>
<ul>
  <li><strong>Cubic partitioning cost.</strong> <code>growSuper</code> re-prices the whole chunk for every candidate (<code>priceSupers</code> &rarr; <code>priceBlocks</code>), and <code>priceBlocks</code> calls
      <code>orderBlocksForFallthrough</code>, whose outer loop rescans all blocks for the next start. A rejected candidate stays reachable through <code>expandFrontier</code> and is re-priced again
      (the i8080 hub &ge;&nbsp;14&times;). This plus 4 rungs &times; 2 emit modes is the 1.2&nbsp;s &rarr; 9.7&nbsp;s SQLite compile.</li>
  <li><strong><code>predictedCrossings</code> over-counts with hub threading</strong>: replicated hub blocks count their out-edges once per replica (Lua inline7k+hub reports 13.9&nbsp;M crossings for 2.5&nbsp;M block executions).</li>
  <li><strong>Hot chunk is only resident if it contains block&nbsp;0</strong> (<code>residentEligible</code> needs <code>chunk0Set.get(0)</code>). For single-entry loops the hot loop never contains block&nbsp;0, so it always runs behind the driver (partition dumps: i8080 and binjgb <code>resident=false</code> except binjgb <code>pgo_default</code>). Not measured in isolation.</li>
  <li><strong><code>emitChunkBlock</code> rebuilds a <code>HashSet</code> of the chunk&rsquo;s blocks for every block</strong> (O(blocks&sup2;) per chunk emission, repeated by <code>measureAllSizes</code>).</li>
  <li><strong>The inline cap only applies to &ldquo;hot&rdquo; pieces:</strong> the <code>inlineLimit</code> cap in <code>fits</code> only applies to &ldquo;hot&rdquo; pieces (<code>inlineHeat=0.01</code>); lukewarm pieces escape it although C2
      still inlines their executed sites in OSR compiles (invocation count 1 &rArr; every executed site passes <code>MinInlineFrequencyRatio</code>).</li>
</ul>

<h3 id="s8-12">8.12 Finding 7 <span class="badge warn">bug</span> &mdash; cold chunks &gt;&nbsp;32&nbsp;KB can crash ASM</h3>
<p>With QJS + cold-exit sharing, a 45,425&nbsp;B cold chunk (1,747 blocks, 273 entries) made the <em>whole module</em> fail to compile:</p>
<pre>java.lang.ArrayIndexOutOfBoundsException: Index 69164 out of bounds for length 42779
	at org.objectweb.asm.ClassReader.readLabel(ClassReader.java:2718)
	at org.objectweb.asm.ClassReader.createLabel(ClassReader.java:2734)
	at org.objectweb.asm.ClassReader.readCode(ClassReader.java:1765)
	at org.objectweb.asm.ClassWriter.replaceAsmInstructions(ClassWriter.java:830)   &larr; goto_w rewrite for branch offsets &gt; 32,767
	at org.objectweb.asm.ClassWriter.toByteArray(ClassWriter.java:789)
	at run.endive.compiler.internal.Compiler.compileExtraClass(Compiler.java:1355)</pre>
<p>It compiles with <code>coldChunkLimit</code> 30,000 or 40,000 and the branch&rsquo;s own configurations happen to avoid it (46,069&nbsp;B chunk compiled fine), so it depends on branch distances, not size alone.
Any chunk &gt;&nbsp;32,767&nbsp;B is exposed. Capping chunks below 32&nbsp;KB (P0) removes the risk; a per-function fallback that catches this and retries with a smaller cold rung would make it fail-safe.</p>

<h3 id="s8-13">8.13 Prototype patch used for the &ldquo;x_*&rdquo; arms</h3>
<p>Investigation-only, behind system properties, in a scratch worktree. Cold-exit sharing from this patch is now a real option in the branch (&sect;8.15); hot-trim and executed-only charging are not. Full diff incl. debug dumps: <code>pgo-investigation/prototype-knobs.patch</code>. The functional part:</p>
<pre>// PgoPartitioner.priceBlocks(...) after exitStores &amp;= writes:
if (COLD_EXIT_SHARED &amp;&amp; hasProfile) {                  // -Dpgo.x.coldExitShared=true
    for (var e : exitStores.entrySet()) {
        long w = 0;
        for (int p : cfg.blocks[e.getKey()].predecessors)
            if (inside.get(p)) w += edgeWeight(p, e.getKey());
        if (w &lt;= COLD_EXIT_FRAC * pieceHottest)          // default 0.001
            e.setValue(null);                              // -&gt; replaced by a clone of `stores`
    }
}
...
BitSet stores = writes &amp; exitLive;
for (var e : exitStores.entrySet())
    if (e.getValue() == null) e.setValue((BitSet) stores.clone());   // emitter uses shared tail

// growSuper(...): optional hot-trim of the seed chunk           -Dpgo.x.hotTrim=0.001
if (!cold &amp;&amp; hasProfile &amp;&amp; HOT_TRIM &gt; 0 &amp;&amp; id == 0 &amp;&amp; superMaxCount[cand] &lt; HOT_TRIM * funcHottest) continue;

// priceBlocks: charge inline cost only for executed blocks     -Dpgo.x.inlineExecOnly=true
if (!cold &amp;&amp; (!INLINE_EXECUTED_ONLY || !hasProfile || blockCounts[b] &gt; 0)) inlineCharge += blk.inlineCharge;</pre>
<p><strong>x_rec</strong> = <code>-Dpgo.x.coldExitShared=true</code> + <code>withColdChunkLimit(8000)</code> + <code>withInlineLimit(7000)</code> + <code>withDispatchHubThreading(true)</code>.
Semantics are preserved by construction (the union store tail writes a superset of the live locals); all x_* arms matched the unsplit stdout hash.</p>

<h3 id="s8-14">8.14 Artifact index &amp; how to reproduce</h3>
<ul>
  <li><code>pgo-investigation/harness/</code> &mdash; <code>PgoBench.java</code> (harness), <code>campaign.sh</code> (all arm definitions), <code>arm.sh</code>, <code>gate.sh</code> (load gate), <code>env.sh</code>
      (classpaths: branch, upstream worktree, scratch worktree), <code>logcomp.py</code> (LogCompilation summariser), <code>profrank.py</code>, <code>hubskew.py</code>, <code>PgoDebug.java</code>.</li>
  <li><code>pgo-investigation/results/</code> &mdash; one JSON line per arm (compile/first/median/min, stdout hash, sample count). <code>profiles/</code> &mdash; all <code>ExecutionProfile</code> JSONs.
      <code>jit-summaries/</code> &mdash; per-task tier-4 tables for every LogCompilation run (the raw 40&ndash;50&nbsp;MB XML logs were left in the session scratchpad).</li>
  <li>Example: <code>pgo-investigation/harness/campaign.sh i8080 16 4 stock_blind pgo_default x_rec</code> (needs the two worktrees from <code>env.sh</code>:
      <code>git worktree add --detach &lt;dir&gt;/upstream 8007f554</code> and <code>git worktree add --detach &lt;dir&gt;/pgodbg 6ad3faf6</code> + <code>git apply prototype-knobs.patch</code>).</li>
  <li><code>python3 pgo-investigation/build_section8.py</code> regenerates this section from the result files.</li>
</ul>

@@fixes_section@@

@@section_816@@

@@section_817@@

@@section_818@@

@@section_819@@
<!-- S8-END -->
"""

def fig_amdahl():
    """Figure 8: per-iteration time split into split-function time and the rest (blind = 100).
    Shares from results/jfr/*.txt (jfrattr.py), medians from the same JFR runs
    (results/jfr/jfr_runs.txt; Lua Sieve re-run medians 4.49 / 3.11 ms; SQLite/QJS fixed 536.41 / 38.38 ms)."""
    data = [  # label, blind total ms, blind split share, pgo total ms, pgo split share
        ("Lua Sieve", 4.49, 0.781, 3.11, 0.686),
        ("QuickJS Sieve", 41.73, 0.342, 38.38, 0.286),
        ("SQLite", 584.52, 0.429, 536.41, 0.398),
    ]
    W, H = 760, 300
    x0, scale = 150, 5.2  # px per percent
    out = ['<svg viewBox="0 0 %d %d" width="100%%" role="img" aria-label="time split per workload">' % (W, H),
           '<style>.lbl{font:600 12px -apple-system,Segoe UI,sans-serif;fill:#222}.sm{font:11px -apple-system,Segoe UI,sans-serif;fill:#555}'
           '.num{font:600 10px ui-monospace,Menlo,monospace;fill:#fff}.numd{font:600 10px ui-monospace,Menlo,monospace;fill:#333}</style>']
    y = 28
    for name, bt, bs, pt, ps in data:
        out.append('<text class="lbl" x="8" y="%d">%s</text>' % (y + 26, name))
        for mode, tot, share in (("blind", bt, bs), ("PGO", pt, ps)):
            rel = 100.0 * tot / bt
            sp = rel * share
            rest = rel - sp
            out.append('<text class="sm" x="%d" y="%d" text-anchor="end">%s</text>' % (x0 - 8, y + 14, mode))
            out.append('<rect x="%d" y="%d" width="%.1f" height="20" fill="#2f6db5"/>' % (x0, y, sp * scale))
            out.append('<rect x="%.1f" y="%d" width="%.1f" height="20" fill="#c9d6e6"/>' % (x0 + sp * scale, y, rest * scale))
            if sp * scale > 40:
                out.append('<text class="num" x="%.1f" y="%d" text-anchor="middle">%.0f</text>' % (x0 + sp * scale / 2, y + 14, sp))
            out.append('<text class="numd" x="%.1f" y="%d" text-anchor="middle">%.0f</text>' % (x0 + (sp + rest / 2) * scale, y + 14, rest))
            out.append('<text class="sm" x="%.1f" y="%d">%.0f</text>' % (x0 + rel * scale + 6, y + 14, rel))
            y += 26
        y += 22
    yl = y + 2
    out.append('<rect x="%d" y="%d" width="12" height="12" fill="#2f6db5"/><text class="sm" x="%d" y="%d">time in split (over-limit) functions</text>' % (x0, yl, x0 + 18, yl + 10))
    out.append('<rect x="%d" y="%d" width="12" height="12" fill="#c9d6e6"/><text class="sm" x="%d" y="%d">all other code (untouched by any splitter)</text>' % (x0 + 250, yl, x0 + 268, yl + 10))
    out.append('<line x1="%d" y1="18" x2="%d" y2="%d" stroke="#999" stroke-dasharray="3,3"/>' % (x0 + 100 * scale, x0 + 100 * scale, y - 16))
    out.append('<text class="sm" x="%d" y="13" text-anchor="middle">upstream blind = 100</text>' % (x0 + 100 * scale))
    out.append('</svg>')
    return "\n".join(out)


def fixes_section():
    """Section 8.15: fixes applied on 2026-11-27, with the re-measured steady state (2 forks)."""
    rows = {}
    for line in (RES / "fixes_final.txt").read_text().splitlines():
        if "{" not in line:
            continue
        wl = line.split()[1]
        # Older campaign.sh runs cut lines at 175 chars, so parse fields instead of the JSON.
        d = {k: re.search(r'"%s":"?([^",}]+)' % k, line).group(1)
             for k in ("label", "compile_ms", "median_ms", "stdout_fnv")}
        r = rows.setdefault(wl, {}).setdefault(d["label"], {"med": [], "comp": [], "fnv": set()})
        r["med"].append(float(d["median_ms"]))
        r["comp"].append(float(d["compile_ms"]))
        r["fnv"].add(d["stdout_fnv"])
    arms = ["stock_blind", "pgo_default", "x_rec", "new_default", "new_noprof"]
    names = {"stock_blind": "upstream<br>blind", "pgo_default": "branch before<br>fixes (PGO)",
             "x_rec": "prototype<br>x_rec", "new_default": "<strong>fixed defaults</strong><br>(PGO)",
             "new_noprof": "fixed defaults<br>no profile"}
    hashes_ok = all(len(set().union(*(r[a]["fnv"] for a in arms if a in r))) == 1 for r in rows.values())
    mean = lambda xs: sum(xs) / len(xs)
    def ms(v):
        return ("{:,.0f}".format(v)) if v >= 100 else ("%.2f" % v)
    head = "".join('<th class="num">%s</th>' % names[a] for a in arms)
    body, comp = [], []
    for wl, r in rows.items():
        base = mean(r["stock_blind"]["med"])
        best = min(mean(r[a]["med"]) for a in arms if a in r)
        cells = []
        for a in arms:
            if a not in r:
                cells.append('<td class="num">&mdash;</td>')
                continue
            v = mean(r[a]["med"])
            txt = "%s<br><small>%.2f&times;</small>" % (" / ".join(ms(x) for x in r[a]["med"]), base / v)
            cells.append('<td class="num">%s</td>' % (("<strong>%s</strong>" % txt) if v == best else txt))
        body.append("<tr><td><code>%s</code></td>%s</tr>" % (wl, "".join(cells)))
        if all(a in r for a in ("stock_blind", "pgo_default", "x_rec", "new_default")):
            comp.append('<tr><td><code>%s</code></td>%s</tr>' % (wl, "".join(
                '<td class="num">%.2f</td>' % (mean(r[a]["comp"]) / 1e3)
                for a in ("stock_blind", "pgo_default", "x_rec", "new_default"))))
    return FIXES_TEMPLATE.replace("@@table_head@@", head).replace("@@table_body@@", "\n".join(body)) \
        .replace("@@compile_body@@", "\n".join(comp)) \
        .replace("@@hashes@@", "Every arm produced the same guest-output hash per workload" if hashes_ok else
                 "<strong>WARNING: guest-output hashes differ between arms</strong>")


FIXES_TEMPLATE = (ROOT / "pgo-investigation" / "section8_15.html").read_text()

def scope(svg, prefix):
    """SVG <style> rules are page-global: prefix every class so figures never restyle each other."""
    svg = re.sub(r"\.([A-Za-z][\w-]*)\{", lambda m: "." + prefix + m.group(1) + "{", svg)
    return re.sub(r'class="([^"]+)"', lambda m: 'class="' + " ".join(prefix + c for c in m.group(1).split()) + '"', svg)

for _i, _f in enumerate((fig_warmup, fig_speedup, fig_dml, fig_hub)):
    SECTION = SECTION.replace("@@" + _f.__name__ + "@@", scope(_f(), "s8f%d-" % (_i + 4)))
SECTION = SECTION.replace("@@fixes_section@@", fixes_section())
SECTION = SECTION.replace("@@section_816@@", (ROOT / "pgo-investigation" / "section8_16.html").read_text()
                          .replace("@@fig_amdahl@@", scope(fig_amdahl(), "s8f8-")))
SECTION = SECTION.replace("@@section_817@@", (ROOT / "pgo-investigation" / "section8_17.html").read_text())
SECTION = SECTION.replace("@@section_818@@", (ROOT / "pgo-investigation" / "section8_18.html").read_text())
SECTION = SECTION.replace("@@section_819@@", (ROOT / "pgo-investigation" / "section8_19.html").read_text())

S6_NOTE = """<!-- S8-NOTE --><div class="callout amber">
  <p><strong>Superseded (see <a href="#s8">&sect;8</a>):</strong> the 5&nbsp;warm-up&nbsp;+&nbsp;7 window below falls inside HotSpot&rsquo;s compile storm, and the &ldquo;stock_blind&rdquo; column does not match upstream
  <code>8007f554</code> for every workload. Steady-state numbers against upstream are in &sect;8.4.</p>
</div><!-- /S8-NOTE -->
"""

html = HTML.read_text()
if "<!-- S8-BEGIN -->" in html:
    html = re.sub(r"\n<!-- S8-BEGIN -->.*?<!-- S8-END -->\n", lambda m: SECTION, html, flags=re.S)
else:
    html = html.replace("<footer>", SECTION.lstrip("\n") + "\n<footer>", 1)
if 'href="#s8"' not in html.split("</nav>")[0]:
    html = html.replace('    <li><a href="#s7">Findings &amp; Limitations</a></li>\n',
                        '    <li><a href="#s7">Findings &amp; Limitations</a></li>\n'
                        '    <li><a href="#s8">Deep-Dive: PGO Effectiveness &amp; HotSpot Behaviour</a></li>\n', 1)
if "<!-- S8-NOTE -->" not in html:
    html = html.replace('<h2 id="s6">6. Short Local Benchmarks (Load-Gated)</h2>\n',
                        '<h2 id="s6">6. Short Local Benchmarks (Load-Gated)</h2>\n\n' + S6_NOTE, 1)
HTML.write_text(html)
print("section 8 written:", len(SECTION), "chars")
