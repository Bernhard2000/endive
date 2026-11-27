#!/bin/bash
. /tmp/claude-1000/-home-bernhard-Dokumente-MasterThesis-Endive-endive-pgo-splitting/d475b00f-62f2-4d47-ac28-b00536ce8a86/scratchpad/env.sh
L="-Dbench.mount=/awfy=$AW/Lua"; P=-Dpgo.profile=$S/prof/lua_awfy.json; T="-Dbench.seconds=${SECS:-12}"
for b in Bounce Queens Sieve; do
 for arm in "unsplit PGO unsplit" "stock_blind UP blind" "noprof_opt PGO blind" "pgo_default PGO pgo $P" "pgo_i7k PGO pgo $P -Dpgo.inlineLimit=7000" "pgo_i7k_hub PGO pgo $P -Dpgo.inlineLimit=7000 -Dpgo.hub=true"; do
  set -- $arm; n=$1; t=$2; m=$3; shift 3
  $S/gate.sh; echo "$(cut -d' ' -f1 /proc/loadavg) $b $(./arm.sh $n $t $m $W/lua/lua_awfy_wasi.wasm 0 30 $L $T "$@" -- /awfy/harness.lua $b 1 1 | cut -c1-200)"
 done
done
