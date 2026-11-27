package run.endive.compiler.internal;

import run.endive.compiler.ExecutionProfile;

/** Investigation-only partition dump (scratch worktree, not part of the branch). */
final class PgoDebug {
    private PgoDebug() {}

    static void dump(SplitterCfg cfg, PgoPartitioner.Result res, ExecutionProfile.FunctionProfile prof,
            int rung, boolean resident, int[] sizes) {
        long total = 0;
        for (int b = 0; b < cfg.blocks.length; b++) {
            total += prof != null ? prof.blockCount(b) : 0;
        }
        long entries = prof != null ? prof.entryCount() : 0;
        StringBuilder sb = new StringBuilder();
        sb.append("PGODBG func=").append(cfg.funcId).append(" bytes=").append(cfg.totalBytes)
                .append(" rung=").append(rung).append(" resident=").append(resident)
                .append(" chunks=").append(res.chunks.length)
                .append(" root=").append(sizes[res.chunks.length])
                .append(" blockExec=").append(total).append(" entries=").append(entries)
                .append(" crossings=").append(res.predictedCrossings)
                .append(String.format(java.util.Locale.ROOT, " cross/1kBlk=%.2f",
                        total > 0 ? 1000.0 * res.predictedCrossings / total : 0.0));
        System.err.println(sb);
        for (int c = 0; c < res.chunks.length; c++) {
            var ch = res.chunks[c];
            long w = 0;
            for (int b : ch.blocks) {
                w += prof != null ? prof.blockCount(b) : 0;
            }
            // outgoing dynamic crossings of this chunk
            java.util.BitSet in = new java.util.BitSet();
            for (int b : ch.blocks) in.set(b);
            long out = 0;
            for (int b : ch.blocks) {
                for (int s : cfg.blocks[b].successors) {
                    if (!in.get(s) && prof != null) out += prof.edgeCount(b, s);
                }
            }
            if (w == 0 && c > 3 && !Boolean.getBoolean("endive.pgoDebugAll")) continue;
            System.err.println(String.format(java.util.Locale.ROOT,
                    "PGODBG   chunk%d %s blocks=%d est=%d inl=%d emitted=%d entries=%d loads=%d stores=%d mem=%d weight=%.1f%% exits=%d",
                    c, ch.cold ? "COLD" : "hot ", ch.blocks.length, ch.estimatedBytes, ch.inlineBytes,
                    (resident && c == 0) ? sizes[res.chunks.length] : sizes[c], ch.entries.length,
                    ch.loads.cardinality(), ch.stores.cardinality(), ch.memorySites,
                    total > 0 ? 100.0 * w / total : 0.0, out));
        }
    }
}
