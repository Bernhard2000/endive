#!/bin/bash
# arm.sh <label> <tree:UP|PGO> <mode> <wasm> <warm> <reps> <jvmflags...> -- guest args
. /tmp/claude-1000/-home-bernhard-Dokumente-MasterThesis-Endive-endive-pgo-splitting/d475b00f-62f2-4d47-ac28-b00536ce8a86/scratchpad/env.sh
label=$1; tree=$2; mode=$3; wasm=$4; warm=$5; reps=$6; shift 6
flags=(); while [ "$1" != "--" ] && [ $# -gt 0 ]; do flags+=("$1"); shift; done
eval cp=\$CP_$tree
java -Xmx2g -Dbench.label=$label "${flags[@]}" -cp $S/harness/out:$cp PgoBench $wasm $mode $warm $reps "$@" 2>/dev/null | grep '^{'
