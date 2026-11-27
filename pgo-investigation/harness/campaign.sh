#!/bin/bash
# campaign.sh <workload> <seconds> <reps> <arm...>; arms by name from table below
. /tmp/claude-1000/-home-bernhard-Dokumente-MasterThesis-Endive-endive-pgo-splitting/d475b00f-62f2-4d47-ac28-b00536ce8a86/scratchpad/env.sh
wl=$1; secs=$2; reps=$3; shift 3
case $wl in
  lua:*)  b=${wl#lua:}; WASM=$W/lua/lua_awfy_wasi.wasm; PROF=$S/prof/lua_awfy.json; EXTRA="-Dbench.mount=/awfy=$AW/Lua"; GA="/awfy/harness.lua $b 1 1";;
  qjs:*)  b=${wl#qjs:}; WASM=$W/quickjs/qjs_awfy_wasi.wasm; PROF=$S/prof/qjs_awfy.json; EXTRA="-Dbench.mount=/awfy=$AW/JavaScript"; GA="/awfy/harness.js $b 1 1";;
  i8080)  WASM=$W/i8080/i8080_wasi.wasm; PROF=$S/prof/i8080.json; EXTRA=""; GA="";;
  binjgb) WASM=$W/binjgb/binjgb_wasi.wasm; PROF=$S/prof/binjgb.json; EXTRA=""; GA="200";;
  sqlite) WASM=$W/sqlite/sqlite_wasi.wasm; PROF=$S/prof/sqlite.json; EXTRA=""; GA="";;
esac
P="-Dpgo.profile=$PROF"; X="-Dpgo.x.coldExitShared=true -Dpgo.x.hotTrim=0.001 -Dpgo.coldLimit=32000"
for arm in "$@"; do
  case $arm in
    unsplit) spec="PGO unsplit";;
    stock_blind) spec="UP blind";;
    # Since the 2026-11-27 fixes the PGO tree's defaults changed; DBG (= 6ad3faf6 + inactive
    # prototype knobs) keeps the original branch defaults.
    noprof_opt) spec="DBG blind";;
    pgo_default) spec="DBG pgo $P";;
    new_default) spec="PGO pgo $P";;
    new_noprof) spec="PGO blind";;
    new_noshare) spec="PGO pgo $P -Dpgo.coldExitSharing=false";;
    new_c32k) spec="PGO pgo $P -Dpgo.coldLimit=32000";;
    pgo_i7k) spec="DBG pgo $P -Dpgo.inlineLimit=7000";;
    pgo_i7k_hub) spec="DBG pgo $P -Dpgo.inlineLimit=7000 -Dpgo.hub=true";;
    pgo_noexit) spec="DBG pgo $P -Dpgo.exitStores=false";;
    x_best) spec="DBG pgo $P $X";;
    x_best_i7k) spec="DBG pgo $P $X -Dpgo.inlineLimit=7000 -Dpgo.x.inlineExecOnly=true";;
    x_best_hub) spec="DBG pgo $P $X -Dpgo.hub=true";;
    x_coldexit) spec="DBG pgo $P -Dpgo.x.coldExitShared=true";;
    x_coldexit_i7k_hub) spec="DBG pgo $P -Dpgo.coldLimit=32000 -Dpgo.x.coldExitShared=true -Dpgo.inlineLimit=7000 -Dpgo.hub=true";;
    pgo_i7k_hub_dml) spec="DBG pgo $P -Dpgo.inlineLimit=7000 -Dpgo.hub=true -Dpgo.coldDml=true";;
    x_all) spec="DBG pgo $P -Dpgo.coldLimit=32000 -Dpgo.x.coldExitShared=true -Dpgo.inlineLimit=7000 -Dpgo.hub=true -Dpgo.coldDml=true";;
    pgo_i7k_hub_c8k) spec="DBG pgo $P -Dpgo.inlineLimit=7000 -Dpgo.hub=true -Dpgo.coldLimit=8000";;
    x_rec) spec="DBG pgo $P -Dpgo.coldLimit=8000 -Dpgo.x.coldExitShared=true -Dpgo.inlineLimit=7000 -Dpgo.hub=true";;
    noprof_i7k_hub) spec="DBG pgo -Dpgo.inlineLimit=7000 -Dpgo.hub=true";;
    *) echo "unknown arm $arm"; continue;;
  esac
  set -- $spec; t=$1; m=$2; shift 2
  $S/gate.sh
  echo "$(cut -d' ' -f1 /proc/loadavg) $wl $($S/arm.sh $arm $t $m $WASM 0 $reps $EXTRA -Dbench.seconds=$secs "$@" -- $GA)"
done
