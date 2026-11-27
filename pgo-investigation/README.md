# PGO splitting deep-dive (2026-11-26) — artifacts

Findings are written up in `../pgo-splitting-plan.html` §8 (regenerate with `python3 build_section8.py`
from the repo root). The investigation itself did not modify the branch code; the P0/P1 fixes from
§8.10 were applied afterwards (2026-11-27, see §8.15).

- `harness/PgoBench.java` — benchmark harness (modes `unsplit`, `blind`, `pgo`, `profile`; `-Dpgo.*` knobs,
  `-Dbench.seconds` time-based steady state, `-Dbench.mount=/awfy=<dir>`, `-Dbench.memory=bytearray`).
- `harness/campaign.sh <workload> <seconds> <reps> <arm...>` — all arm definitions (stock_blind, noprof_opt,
  pgo_default, pgo_i7k_hub, x_rec, new_default, new_noprof, …). `pgo` mode only overrides the
  options given as `-Dpgo.*`, so it measures each tree's own defaults: since the fixes, the
  pre-fix arms (`pgo_default`, `noprof_opt`, `pgo_i7k*`) run on the `DBG` tree (= `6ad3faf6` with
  the inactive prototype knobs), and `new_*` arms run on the fixed branch (`PGO`). `harness/env.sh` holds the classpaths; it points at the session
  scratchpad (`$S/upstream` = worktree of `8007f554`, `$S/pgodbg` = worktree of `6ad3faf6` +
  `prototype-knobs.patch`). Re-create those worktrees and set `S` before re-running.
- `harness/jfrattr.py <rec.jfr> --split <ids>` — charges JFR execution samples to Wasm functions (innermost
  generated frame) and classifies the top frame (wasm code, inlined memory accessor, runtime helper, JDK);
  used for §8.16 (outputs in `results/jfr/`, raw `.jfr` recordings stayed in the scratchpad).
- `harness/logcomp.py <LogCompilation.xml> [regex] --tasks` — per-task C2 summary incl. helper inline OK/refused.
- `prototype-knobs.patch` — investigation-only partitioner knobs (`pgo.x.coldExitShared`, `pgo.x.hotTrim`,
  `pgo.x.inlineExecOnly`, `pgo.x.trace`) and the `endive.pgoDebug` partition dump.
- `results/fixes_final.txt` — §8.15 campaign of the applied fixes (2 forks for `new_default`/`x_rec`);
  `results/fixes_steady.txt` — the first run with the later-reverted inline-charge refinement;
  `results/fixes_i8080_ablation.txt` — the ablation that led to reverting it. `section8_15.html` … `section8_19.html` are the
  §8.15–§8.19 templates filled by `build_section8.py`. §8.17 data: `results/inline_flags.txt`. §8.18 data:
  `results/binaryen_cold_pieces.txt` (planned vs emitted cold-piece sizes from the Binaryen repo's retained trampoline reports).
  §8.18 experiments: `results/footprint_gating_sqlite.txt` (Endive with/without the func-77 profile, blind; SQLite forks),
  `results/split_report_{sqlite,qjs}.jsonl` (the new `-Dendive.methodSplitReport` output); the Binaryen arms and their
  timings are committed in the Binaryen repo under `results/2026-11-27/endive-backport/`. §8.19: `results/handler_granularity.txt`. §8.16 data: `results/qjs_sqlite_coldrung.txt`,
  `results/qjs_sqlite_trigger.txt`, `results/jfr/`, `jit-summaries/{qjs,sqlite}_fixed_pgo.txt`.
- `results/` — one JSON line per arm; `profiles/` — ExecutionProfile JSONs; `jit-summaries/` — LogCompilation
  summaries (raw XML logs were not kept).
- `pgo-splitting-plan.before-s8.html` — the plan as it was before §8 was added.
