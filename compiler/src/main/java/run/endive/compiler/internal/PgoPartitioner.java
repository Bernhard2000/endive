package run.endive.compiler.internal;

import static run.endive.compiler.internal.CompilerUtil.abiEntries;
import static run.endive.compiler.internal.CompilerUtil.localType;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.TreeMap;
import run.endive.compiler.ExecutionProfile;
import run.endive.compiler.MethodSplittingOptions;
import run.endive.wasm.types.ValType;

/**
 * Profile-guided, liveness-aware basic-block graph partitioner for {@link MethodSplitter}.
 *
 * <p>Ports the partitioning pipeline from Binaryen's {@code SplitTrampolinePartition}: hot loop
 * header seeding, density-weighted frontier growth, separate cold-chunk packing, bounded 4-pass
 * cut refinement, optional dispatch-hub threading (TR2b), intra-chunk hot fallthrough ordering,
 * liveness-pruned loads/stores, exit-specific store sets, per-entry load specialization, and C2
 * {@code DesiredMethodLimit} inline budgeting.
 */
final class PgoPartitioner {

    static final class ChunkPlan {
        final int id;
        final int[] blocks; // ordered block IDs in emission order
        final int[] entries; // ordered entry block IDs (localEntry 0..E-1)
        final BitSet loads;
        final BitSet stores;
        final Map<Integer, BitSet> exitStores; // targetBlockId -> stores live at that exit
        final List<EntryLoadSpec> entryChain; // largest-first subset load chain
        final boolean cold;
        final int estimatedBytes;
        final int inlineBytes;
        final int memorySites;

        ChunkPlan(
                int id,
                int[] blocks,
                int[] entries,
                BitSet loads,
                BitSet stores,
                Map<Integer, BitSet> exitStores,
                List<EntryLoadSpec> entryChain,
                boolean cold,
                int estimatedBytes,
                int inlineBytes,
                int memorySites) {
            this.id = id;
            this.blocks = blocks;
            this.entries = entries;
            this.loads = loads;
            this.stores = stores;
            this.exitStores = exitStores;
            this.entryChain = entryChain;
            this.cold = cold;
            this.estimatedBytes = estimatedBytes;
            this.inlineBytes = inlineBytes;
            this.memorySites = memorySites;
        }
    }

    static final class EntryLoadSpec {
        final int entryBlock;
        final BitSet neededLoads;

        EntryLoadSpec(int entryBlock, BitSet neededLoads) {
            this.entryBlock = entryBlock;
            this.neededLoads = neededLoads;
        }
    }

    static final class Result {
        final ChunkPlan[] chunks;
        final int[] blockToChunk;
        final int[] blockToEntryIdx; // -1 if not an external entry
        final boolean[] frameLocals; // locals live across >=1 chunk boundary
        final boolean residentEligible;
        final long predictedCrossings;

        Result(
                ChunkPlan[] chunks,
                int[] blockToChunk,
                int[] blockToEntryIdx,
                boolean[] frameLocals,
                boolean residentEligible,
                long predictedCrossings) {
            this.chunks = chunks;
            this.blockToChunk = blockToChunk;
            this.blockToEntryIdx = blockToEntryIdx;
            this.frameLocals = frameLocals;
            this.residentEligible = residentEligible;
            this.predictedCrossings = predictedCrossings;
        }
    }

    /**
     * An exit whose profiled weight is at most this fraction of the chunk's hottest block count
     * shares the union store-back tail (see {@link MethodSplittingOptions#coldExitSharing()}).
     */
    static final double COLD_EXIT_FRACTION = 0.001;

    static final int HANDLER_MIN_TARGETS = 8;
    static final double HANDLER_MIN_FRACTION = 0.005;
    static final int MAX_DEDICATED_HANDLERS = 48;

    private final SplitterCfg cfg;
    private final ExecutionProfile.FunctionProfile profile;
    private final MethodSplittingOptions options;
    private final boolean hasProfile;
    private final long[] blockCounts;
    private final long funcHottest;
    private final Map<Long, Long> edgeWeights = new HashMap<>();
    private final boolean[] fallsThrough; // block b falls through to block b + 1

    // Union-find atomic super-nodes (guarantees every chunk entry has entryEligible == true).
    private final int numSuper;
    private final int[] blockToSuper;
    private final int[][] superBlocks;
    private final int[] superBytes;
    private final int[] superInlineCharge;
    private final boolean[] superLoopHeader;
    private final boolean[] superObservedCold;
    private final long[] superMaxCount;
    private final List<Map<Integer, Long>> superAdj; // undirected weighted super-node graph
    private final int[] superRpo;

    PgoPartitioner(
            SplitterCfg cfg,
            ExecutionProfile.FunctionProfile profile,
            MethodSplittingOptions options) {
        this.cfg = cfg;
        this.options = options;

        int numBlocks = cfg.blocks.length;
        if (profile != null) {
            int[] starts = new int[numBlocks];
            for (int b = 0; b < numBlocks; b++) {
                starts[b] = cfg.blocks[b].startIdx;
            }
            if (!profile.matchesShape(cfg.instructions.size(), starts)) {
                throw new IllegalArgumentException(
                        "ExecutionProfile shape mismatch for funcId " + cfg.funcId);
            }
            this.profile = profile;
            this.hasProfile = true;
        } else {
            this.profile = null;
            this.hasProfile = false;
        }

        this.blockCounts = new long[numBlocks];
        long maxC = 0L;
        for (int b = 0; b < numBlocks; b++) {
            if (!cfg.blocks[b].reachable) {
                continue;
            }
            long c = hasProfile ? this.profile.blockCount(b) : 1L;
            blockCounts[b] = c;
            if (c > maxC) {
                maxC = c;
            }
        }
        this.funcHottest = maxC;

        this.fallsThrough = new boolean[numBlocks];
        for (int b = 0; b < numBlocks; b++) {
            fallsThrough[b] = computeFallsThroughToNext(b);
        }

        // Record directed edge weights (exact from profile, or structural heuristic without
        // profile).
        for (int b = 0; b < numBlocks; b++) {
            var blk = cfg.blocks[b];
            if (!blk.reachable) {
                continue;
            }
            for (int s : blk.successors) {
                long w;
                if (hasProfile) {
                    w = this.profile.edgeCount(b, s);
                } else {
                    boolean loopEdge = blk.loopHeader || cfg.blocks[s].loopHeader || s <= b;
                    w = loopEdge ? 100L : 10L;
                }
                edgeWeights.put(edgeKey(b, s), w);
            }
        }

        // Contract !entryEligible blocks with their reachable predecessors into super-nodes.
        int[] uf = new int[numBlocks];
        for (int b = 0; b < numBlocks; b++) {
            uf[b] = b;
        }
        for (int b = 0; b < numBlocks; b++) {
            if (!cfg.blocks[b].reachable) {
                continue;
            }
            for (int s : cfg.blocks[b].successors) {
                if (!cfg.blocks[s].entryEligible) {
                    union(uf, b, s);
                }
            }
        }
        // Group reachable blocks by UF root.
        Map<Integer, List<Integer>> rootMap = new LinkedHashMap<>();
        this.blockToSuper = new int[numBlocks];
        Arrays.fill(this.blockToSuper, -1);
        for (int b = 0; b < numBlocks; b++) {
            if (!cfg.blocks[b].reachable) {
                continue;
            }
            int r = find(uf, b);
            rootMap.computeIfAbsent(r, k -> new ArrayList<>()).add(b);
        }
        this.numSuper = rootMap.size();
        this.superBlocks = new int[numSuper][];
        this.superBytes = new int[numSuper];
        this.superInlineCharge = new int[numSuper];
        this.superLoopHeader = new boolean[numSuper];
        this.superObservedCold = new boolean[numSuper];
        this.superMaxCount = new long[numSuper];
        this.superAdj = new ArrayList<>(numSuper);
        int g = 0;
        for (var list : rootMap.values()) {
            superBlocks[g] = new int[list.size()];
            int bytes = 0;
            int inlineCh = 0;
            boolean loop = false;
            boolean allCold = hasProfile;
            long maxCnt = 0L;
            for (int i = 0; i < list.size(); i++) {
                int b = list.get(i);
                superBlocks[g][i] = b;
                blockToSuper[b] = g;
                bytes += cfg.blocks[b].bytes;
                inlineCh += cfg.blocks[b].inlineCharge;
                loop |= cfg.blocks[b].loopHeader;
                if (hasProfile && blockCounts[b] > 0) {
                    allCold = false;
                }
                maxCnt = Math.max(maxCnt, blockCounts[b]);
            }
            superBytes[g] = bytes;
            superInlineCharge[g] = inlineCh;
            superLoopHeader[g] = loop;
            superObservedCold[g] = allCold;
            superMaxCount[g] = maxCnt;
            superAdj.add(new LinkedHashMap<>());
            g++;
        }

        // Build undirected weighted adjacency between super-nodes.
        for (int b = 0; b < numBlocks; b++) {
            int su = blockToSuper[b];
            if (su < 0) {
                continue;
            }
            for (int s : cfg.blocks[b].successors) {
                int sv = blockToSuper[s];
                if (sv < 0 || su == sv) {
                    continue;
                }
                long w = edgeWeight(b, s);
                if (w > 0) {
                    superAdj.get(su).merge(sv, w, Long::sum);
                    superAdj.get(sv).merge(su, w, Long::sum);
                }
            }
        }

        // Reverse postorder over super-nodes starting from block 0's super-node.
        this.superRpo = computeSuperRpo();
    }

    /** Partitions the CFG for a given hot budget and cold budget. Returns null if <2 chunks. */
    Result partition(int hotBudget, int coldBudget) {
        int[] assign = new int[numSuper];
        Arrays.fill(assign, -1);

        List<List<Integer>> chunkSupers = new ArrayList<>();
        List<Boolean> chunkCold = new ArrayList<>();
        List<Boolean> chunkSingleEntry = new ArrayList<>();

        // 1. Seed Chunk 0 with hottest loop header super-node (or super-node of block 0).
        int seed = blockToSuper[0];
        if (hasProfile) {
            long bestLoop = -1L;
            for (int g : superRpo) {
                if (superLoopHeader[g] && superMaxCount[g] > bestLoop) {
                    bestLoop = superMaxCount[g];
                    seed = g;
                }
            }
            if (bestLoop <= 0 && blockCounts[0] == 0) {
                // Acyclic or cold entry: pick hottest super-node overall.
                long bestAny = -1L;
                for (int g : superRpo) {
                    if (superMaxCount[g] > bestAny) {
                        bestAny = superMaxCount[g];
                        seed = g;
                    }
                }
            }
        } else {
            // Unprofiled: pick first loop header if any, else entry super-node 0.
            for (int g : superRpo) {
                if (superLoopHeader[g]) {
                    seed = g;
                    break;
                }
            }
        }

        int nextId = 0;
        List<Integer> initialSeeds = buildHotSeeds(seed, hotBudget, coldBudget);
        chunkSupers.add(growSuper(nextId, initialSeeds, assign, hotBudget, coldBudget, false));
        chunkCold.add(false);
        chunkSingleEntry.add(false);
        nextId++;

        // 1b. Optional handler-granular hot chunks: extract dominated hot dispatch targets as
        // dedicated single-entry chunks so each handler keeps its own C2 inline budget.
        if (options.handlerGranularHotChunks()) {
            nextId =
                    extractSingleEntryHandlers(
                            nextId,
                            assign,
                            chunkSupers,
                            chunkCold,
                            chunkSingleEntry,
                            hotBudget,
                            coldBudget);
        }

        // 2. Heavy-flow cluster seeding for remaining super-nodes with incident positive flow.
        while (true) {
            int bestStart = -1;
            long heaviest = 0L;
            for (int g : superRpo) {
                if (assign[g] >= 0 || superObservedCold[g]) {
                    continue;
                }
                long flow = 0L;
                for (var e : superAdj.get(g).entrySet()) {
                    if (assign[e.getKey()] < 0 || !superObservedCold[e.getKey()]) {
                        flow += e.getValue();
                    }
                }
                if (flow > heaviest) {
                    heaviest = flow;
                    bestStart = g;
                }
            }
            if (bestStart < 0) {
                break;
            }
            chunkSupers.add(growSuper(nextId, bestStart, assign, hotBudget, coldBudget, false));
            chunkCold.add(false);
            chunkSingleEntry.add(false);
            nextId++;
        }

        // 3. Pack observed-cold super-nodes in RPO up to coldBudget.
        if (hasProfile && coldBudget > 0) {
            List<Integer> pending = new ArrayList<>();
            for (int g : superRpo) {
                if (assign[g] >= 0 || !superObservedCold[g]) {
                    continue;
                }
                List<Integer> cand = new ArrayList<>(pending);
                cand.add(g);
                if (!pending.isEmpty()
                        && !fits(priceSupers(nextId, cand, true), hotBudget, coldBudget)) {
                    for (int pg : pending) {
                        assign[pg] = nextId;
                    }
                    chunkSupers.add(new ArrayList<>(pending));
                    chunkCold.add(true);
                    chunkSingleEntry.add(false);
                    pending.clear();
                    nextId++;
                }
                pending.add(g);
            }
            if (!pending.isEmpty()) {
                for (int pg : pending) {
                    assign[pg] = nextId;
                }
                chunkSupers.add(pending);
                chunkCold.add(true);
                chunkSingleEntry.add(false);
                nextId++;
            }
        }

        // 4. Pack any remaining unknown-flow super-nodes in RPO up to hotBudget.
        List<Integer> pending = new ArrayList<>();
        for (int g : superRpo) {
            if (assign[g] >= 0) {
                continue;
            }
            List<Integer> cand = new ArrayList<>(pending);
            cand.add(g);
            if (!pending.isEmpty()
                    && !fits(priceSupers(nextId, cand, false), hotBudget, coldBudget)) {
                for (int pg : pending) {
                    assign[pg] = nextId;
                }
                chunkSupers.add(new ArrayList<>(pending));
                chunkCold.add(false);
                chunkSingleEntry.add(false);
                pending.clear();
                nextId++;
            }
            pending.add(g);
        }
        if (!pending.isEmpty()) {
            for (int pg : pending) {
                assign[pg] = nextId;
            }
            chunkSupers.add(pending);
            chunkCold.add(false);
            chunkSingleEntry.add(false);
            nextId++;
        }

        // 5. Bounded 4-pass refinement over executed non-cold chunks.
        for (int pass = 0; pass < 4; pass++) {
            boolean moved = false;
            for (int g : superRpo) {
                int from = assign[g];
                if (from < 0
                        || chunkCold.get(from)
                        || chunkSingleEntry.get(from)
                        || chunkSupers.get(from).size() <= 1) {
                    continue;
                }
                // Keep block 0 in its chunk if it is already in chunk 0? Actually allow moving
                // unless it empties chunk 0; block 0 will simply be an entry of wherever it sits.
                Map<Integer, Long> flow = new HashMap<>();
                for (var e : superAdj.get(g).entrySet()) {
                    int targetChunk = assign[e.getKey()];
                    if (targetChunk >= 0) {
                        flow.merge(targetChunk, e.getValue(), Long::sum);
                    }
                }
                long stay = flow.getOrDefault(from, 0L);
                List<Map.Entry<Integer, Long>> ranked = new ArrayList<>();
                for (var e : flow.entrySet()) {
                    int to = e.getKey();
                    if (to != from && !chunkCold.get(to) && e.getValue() > stay) {
                        ranked.add(e);
                    }
                }
                ranked.sort(
                        (a, b) -> {
                            int cmp = Long.compare(b.getValue(), a.getValue());
                            return cmp != 0 ? cmp : Integer.compare(a.getKey(), b.getKey());
                        });
                for (var e : ranked) {
                    int to = e.getKey();
                    List<Integer> a = new ArrayList<>(chunkSupers.get(from));
                    a.remove(Integer.valueOf(g));
                    List<Integer> b = new ArrayList<>(chunkSupers.get(to));
                    b.add(g);
                    ChunkPlan pricedTo = priceSupers(to, b, false);
                    if (chunkSingleEntry.get(to) && pricedTo.entries.length > 1) {
                        continue;
                    }
                    if (fits(priceSupers(from, a, false), hotBudget, coldBudget)
                            && fits(pricedTo, hotBudget, coldBudget)) {
                        chunkSupers.set(from, a);
                        chunkSupers.set(to, b);
                        assign[g] = to;
                        moved = true;
                        break;
                    }
                }
            }
            if (!moved) {
                break;
            }
        }

        // Keep block 0 in chunk 0 when it fits, or keep the hot loop as chunk 0 when resident mode
        // is enabled (emitResidentRoot bounces from entry into trampolineHelper and re-enters chunk
        // 0). Otherwise swap so block 0 sits in chunk 0.
        int chunkOfEntry = assign[blockToSuper[0]];
        if (chunkOfEntry > 0) {
            int entrySuper = blockToSuper[0];
            boolean absorbed = false;
            if (options.residentHotChunk() && !chunkCold.get(0) && !chunkCold.get(chunkOfEntry)) {
                List<Integer> cand0 = new ArrayList<>(chunkSupers.get(0));
                cand0.add(entrySuper);
                List<Integer> candFrom = new ArrayList<>(chunkSupers.get(chunkOfEntry));
                candFrom.remove(Integer.valueOf(entrySuper));
                boolean fromOk =
                        candFrom.isEmpty()
                                ? chunkSupers.size() >= 3
                                : fits(
                                        priceSupers(chunkOfEntry, candFrom, false),
                                        hotBudget,
                                        coldBudget);
                if (fromOk && fits(priceSupers(0, cand0, false), hotBudget, coldBudget)) {
                    chunkSupers.set(0, cand0);
                    assign[entrySuper] = 0;
                    if (candFrom.isEmpty()) {
                        chunkSupers.remove(chunkOfEntry);
                        chunkCold.remove(chunkOfEntry);
                        for (int g = 0; g < numSuper; g++) {
                            if (assign[g] > chunkOfEntry) {
                                assign[g]--;
                            }
                        }
                    } else {
                        chunkSupers.set(chunkOfEntry, candFrom);
                    }
                    absorbed = true;
                }
            }
            if (!absorbed && (!options.residentHotChunk() || chunkCold.get(0))) {
                var tmpS = chunkSupers.get(0);
                chunkSupers.set(0, chunkSupers.get(chunkOfEntry));
                chunkSupers.set(chunkOfEntry, tmpS);
                var tmpC = chunkCold.get(0);
                chunkCold.set(0, chunkCold.get(chunkOfEntry));
                chunkCold.set(chunkOfEntry, tmpC);
                for (int g = 0; g < numSuper; g++) {
                    if (assign[g] == 0) {
                        assign[g] = chunkOfEntry;
                    } else if (assign[g] == chunkOfEntry) {
                        assign[g] = 0;
                    }
                }
            }
        }

        // Expand super-node lists to ordered block lists per chunk.
        int numChunks = chunkSupers.size();
        if (numChunks < 2) {
            return null;
        }
        int[] blockToChunk = new int[cfg.blocks.length];
        Arrays.fill(blockToChunk, -1);
        List<List<Integer>> chunkBlocks = new ArrayList<>(numChunks);
        for (int c = 0; c < numChunks; c++) {
            List<Integer> list = expandAndOrderBlocks(chunkSupers.get(c));
            for (int b : list) {
                blockToChunk[b] = c;
            }
            chunkBlocks.add(list);
        }

        // 6. Optional TR2b dispatch-hub threading: replicate hub + short fetch path into
        // non-cold chunks that jump toward it.
        if (options.dispatchHubThreading()) {
            threadDispatchHub(chunkBlocks, chunkCold, hotBudget, coldBudget);
        }

        // Finalize ChunkPlan[] and cross-chunk frame locals.
        return buildResult(chunkBlocks, chunkCold, blockToChunk);
    }

    private List<Integer> buildHotSeeds(int seed, int hotBudget, int coldBudget) {
        int hub = findDispatchHub();
        if (hub < 0 || cfg.blocks[hub].switchDistinctTargets < 8) {
            return List.of(seed);
        }
        if (hasProfile && blockCounts[hub] <= 0) {
            return List.of(seed);
        }
        int hubSuper = blockToSuper[hub];
        if (hubSuper < 0 || hubSuper == seed || (hasProfile && superObservedCold[hubSuper])) {
            return List.of(seed);
        }
        // Shortest directed path from seed to hubSuper (by C2 demand, max 16 hops) so a hot
        // dispatch loop starts with both its loop header and dispatch hub together.
        double[] dist = new double[numSuper];
        Arrays.fill(dist, Double.POSITIVE_INFINITY);
        int[] prev = new int[numSuper];
        int[] hops = new int[numSuper];
        Arrays.fill(prev, -1);
        PriorityQueue<Integer> pq = new PriorityQueue<>(Comparator.comparingDouble(g -> dist[g]));
        dist[seed] = 0.0;
        pq.add(seed);
        while (!pq.isEmpty()) {
            int cur = pq.poll();
            if (cur == hubSuper) {
                break;
            }
            if (hops[cur] >= 16) {
                continue;
            }
            for (int b : superBlocks[cur]) {
                for (int s : cfg.blocks[b].successors) {
                    int sg = blockToSuper[s];
                    if (sg < 0 || sg == cur || (hasProfile && superObservedCold[sg])) {
                        continue;
                    }
                    double step =
                            superBytes[sg]
                                    + (options.inlineLimit() > 0 ? superInlineCharge[sg] : 0);
                    double nd = dist[cur] + Math.max(1.0, step);
                    if (nd < dist[sg]) {
                        dist[sg] = nd;
                        prev[sg] = cur;
                        hops[sg] = hops[cur] + 1;
                        pq.add(sg);
                    }
                }
            }
        }
        if (prev[hubSuper] < 0) {
            return List.of(seed);
        }
        List<Integer> preseed = new ArrayList<>();
        for (int g = hubSuper; g >= 0; g = prev[g]) {
            preseed.add(g);
            if (g == seed) {
                break;
            }
        }
        java.util.Collections.reverse(preseed);
        if (preseed.get(0) != seed) {
            return List.of(seed);
        }
        if (fits(priceSupers(0, preseed, false), hotBudget, coldBudget)) {
            return preseed;
        }
        return List.of(seed);
    }

    private int extractSingleEntryHandlers(
            int nextId,
            int[] assign,
            List<List<Integer>> chunkSupers,
            List<Boolean> chunkCold,
            List<Boolean> chunkSingleEntry,
            int hotBudget,
            int coldBudget) {
        int hub = findDispatchHub();
        if (hub < 0 || cfg.blocks[hub].switchDistinctTargets < HANDLER_MIN_TARGETS) {
            return nextId;
        }
        int entrySuper = blockToSuper[0];
        int hubSuper = blockToSuper[hub];
        Map<Integer, Long> targetScores = new HashMap<>();
        Map<Integer, Integer> targetBlocks = new HashMap<>();
        for (int s : cfg.blocks[hub].successors) {
            if (!cfg.blocks[s].reachable) {
                continue;
            }
            int sg = blockToSuper[s];
            if (sg < 0 || sg == entrySuper || sg == hubSuper || assign[sg] >= 0) {
                continue;
            }
            if (hasProfile && superObservedCold[sg]) {
                continue;
            }
            long w = edgeWeight(hub, s);
            targetScores.merge(sg, w, Long::sum);
            targetBlocks.putIfAbsent(sg, s);
        }
        if (targetScores.isEmpty()) {
            return nextId;
        }
        double minWeight =
                hasProfile && blockCounts[hub] > 0 ? HANDLER_MIN_FRACTION * blockCounts[hub] : 0.0;
        List<Map.Entry<Integer, Long>> ranked = new ArrayList<>();
        for (var e : targetScores.entrySet()) {
            if (hasProfile && (e.getValue() <= 0 || e.getValue() < minWeight)) {
                continue;
            }
            ranked.add(e);
        }
        ranked.sort(
                (a, b) -> {
                    int cmp = Long.compare(b.getValue(), a.getValue());
                    return cmp != 0 ? cmp : Integer.compare(a.getKey(), b.getKey());
                });
        if (ranked.size() > MAX_DEDICATED_HANDLERS) {
            ranked = ranked.subList(0, MAX_DEDICATED_HANDLERS);
        }
        java.util.Set<Integer> allHubTargetSupers = targetScores.keySet();
        for (var e : ranked) {
            int g = e.getKey();
            if (assign[g] >= 0) {
                continue;
            }
            int entryBlk = targetBlocks.get(g);
            if (entryBlk == 0) {
                continue;
            }
            BitSet dom = computeDominatedBlocks(entryBlk);
            BitSet allowed = new BitSet(numSuper);
            List<Integer> allAllowed = new ArrayList<>();
            allAllowed.add(g);
            allowed.set(g);
            for (int s = 0; s < numSuper; s++) {
                if (s == g
                        || assign[s] >= 0
                        || (hasProfile && superObservedCold[s])
                        || s == entrySuper
                        || s == hubSuper
                        || allHubTargetSupers.contains(s)) {
                    continue;
                }
                boolean allDom = true;
                for (int b : superBlocks[s]) {
                    if (!dom.get(b)) {
                        allDom = false;
                        break;
                    }
                }
                if (allDom) {
                    allowed.set(s);
                    allAllowed.add(s);
                }
            }
            List<Integer> chosen = null;
            ChunkPlan allPriced = priceSupers(nextId, allAllowed, false);
            if (allPriced.entries.length == 1 && fits(allPriced, hotBudget, coldBudget)) {
                for (int s : allAllowed) {
                    assign[s] = nextId;
                }
                chosen = allAllowed;
            } else {
                List<Integer> grown =
                        growSuperFiltered(
                                nextId, List.of(g), assign, hotBudget, coldBudget, false, allowed);
                ChunkPlan grownPriced = priceSupers(nextId, grown, false);
                if (grownPriced.entries.length == 1 && fits(grownPriced, hotBudget, coldBudget)) {
                    chosen = grown;
                } else {
                    for (int s : grown) {
                        assign[s] = -1;
                    }
                }
            }
            if (chosen != null) {
                chunkSupers.add(chosen);
                chunkCold.add(false);
                chunkSingleEntry.add(true);
                nextId++;
            }
        }
        return nextId;
    }

    private BitSet computeDominatedBlocks(int rootBlk) {
        int numBlocks = cfg.blocks.length;
        BitSet visitedWithoutRoot = new BitSet(numBlocks);
        java.util.ArrayDeque<Integer> q = new java.util.ArrayDeque<>();
        visitedWithoutRoot.set(0);
        q.add(0);
        while (!q.isEmpty()) {
            int cur = q.poll();
            for (int s : cfg.blocks[cur].successors) {
                if (s != rootBlk && cfg.blocks[s].reachable && !visitedWithoutRoot.get(s)) {
                    visitedWithoutRoot.set(s);
                    q.add(s);
                }
            }
        }
        BitSet dom = new BitSet(numBlocks);
        for (int b = 0; b < numBlocks; b++) {
            if (cfg.blocks[b].reachable && (b == rootBlk || !visitedWithoutRoot.get(b))) {
                dom.set(b);
            }
        }
        return dom;
    }

    private List<Integer> growSuper(
            int id, int seed, int[] assign, int hotBudget, int coldBudget, boolean cold) {
        return growSuper(id, List.of(seed), assign, hotBudget, coldBudget, cold);
    }

    private List<Integer> growSuper(
            int id,
            List<Integer> initialSupers,
            int[] assign,
            int hotBudget,
            int coldBudget,
            boolean cold) {
        return growSuperFiltered(id, initialSupers, assign, hotBudget, coldBudget, cold, null);
    }

    private List<Integer> growSuperFiltered(
            int id,
            List<Integer> initialSupers,
            int[] assign,
            int hotBudget,
            int coldBudget,
            boolean cold,
            BitSet allowedSupers) {
        List<Integer> list = new ArrayList<>(initialSupers);
        for (int s : initialSupers) {
            assign[s] = id;
        }
        Map<Integer, Long> frontier = new LinkedHashMap<>();
        for (int s : initialSupers) {
            expandFrontier(s, assign, frontier);
        }
        for (int s : initialSupers) {
            frontier.remove(s);
        }
        // A candidate that did not fit is not priced again when another neighbour re-adds it to
        // the frontier: the chunk only grows, so it would (almost always) fail again, and the
        // re-pricing made growth quadratic in the number of pricing calls.
        BitSet rejected = new BitSet(numSuper);

        while (!frontier.isEmpty()) {
            int best = -1;
            double bestDensity = -1.0;
            for (var e : frontier.entrySet()) {
                int cand = e.getKey();
                if (rejected.get(cand)
                        || (!cold && superObservedCold[cand])
                        || (allowedSupers != null && !allowedSupers.get(cand))) {
                    continue;
                }
                double cost =
                        superBytes[cand]
                                + (!cold && options.inlineLimit() > 0
                                        ? superInlineCharge[cand]
                                        : 0);
                double density = e.getValue() / Math.max(1.0, cost);
                if (density > bestDensity) {
                    bestDensity = density;
                    best = cand;
                }
            }
            if (best < 0) {
                break;
            }
            frontier.remove(best);
            list.add(best);
            assign[best] = id;
            if (!fits(priceSupers(id, list, cold), hotBudget, coldBudget)) {
                list.subList(list.size() - 1, list.size()).clear();
                assign[best] = -1;
                rejected.set(best);
                continue;
            }
            expandFrontier(best, assign, frontier);
            frontier.remove(best);
        }
        return list;
    }

    private void expandFrontier(int g, int[] assign, Map<Integer, Long> frontier) {
        for (var e : superAdj.get(g).entrySet()) {
            int m = e.getKey();
            if (assign[m] < 0) {
                frontier.merge(m, e.getValue(), Long::sum);
            }
        }
    }

    private int findDispatchHub() {
        int numBlocks = cfg.blocks.length;
        int hub = -1;
        long hubCount = -1L;
        int hubTargets = 0;
        for (int b = 0; b < numBlocks; b++) {
            var blk = cfg.blocks[b];
            if (!blk.reachable || !blk.hasSwitch || blk.switchDistinctTargets < 3) {
                continue;
            }
            long c = blockCounts[b];
            if (hub < 0
                    || c > hubCount
                    || (c == hubCount && blk.switchDistinctTargets > hubTargets)) {
                hub = b;
                hubCount = c;
                hubTargets = blk.switchDistinctTargets;
            }
        }
        return hub;
    }

    private void threadDispatchHub(
            List<List<Integer>> chunkBlocks,
            List<Boolean> chunkCold,
            int hotBudget,
            int coldBudget) {
        int numBlocks = cfg.blocks.length;
        int hub = findDispatchHub();
        if (hub < 0) {
            return;
        }
        // Shortest byte distance backward to hub (only via entryEligible blocks so no partial stack
        // states break!).
        double[] dist = new double[numBlocks];
        Arrays.fill(dist, Double.POSITIVE_INFINITY);
        int[] toward = new int[numBlocks];
        Arrays.fill(toward, -1);
        PriorityQueue<int[]> pq = new PriorityQueue<>(Comparator.comparingDouble(a -> dist[a[0]]));
        dist[hub] = cfg.blocks[hub].bytes;
        pq.add(new int[] {hub});
        while (!pq.isEmpty()) {
            int cur = pq.poll()[0];
            for (int pred : cfg.blocks[cur].predecessors) {
                if (!cfg.blocks[pred].reachable || !cfg.blocks[pred].entryEligible) {
                    continue;
                }
                double nd = dist[cur] + cfg.blocks[pred].bytes + 1.0;
                if (nd < dist[pred]) {
                    dist[pred] = nd;
                    toward[pred] = cur;
                    pq.add(new int[] {pred});
                }
            }
        }

        for (int c = 0; c < chunkBlocks.size(); c++) {
            if (chunkCold.get(c)) {
                continue;
            }
            List<Integer> blocks = chunkBlocks.get(c);
            BitSet inside = new BitSet(numBlocks);
            for (int b : blocks) {
                inside.set(b);
            }
            if (inside.get(hub)) {
                continue;
            }
            List<Integer> targets = new ArrayList<>();
            for (int b : blocks) {
                for (int s : cfg.blocks[b].successors) {
                    if (!inside.get(s) && !targets.contains(s)) {
                        targets.add(s);
                    }
                }
            }
            for (int target : targets) {
                if (dist[target] > hotBudget * 0.5) {
                    continue;
                }
                List<Integer> cand = new ArrayList<>(blocks);
                BitSet candSet = (BitSet) inside.clone();
                int cur = target;
                int steps = 0;
                boolean reached = false;
                while (cur >= 0 && steps++ < 32) {
                    if (!candSet.get(cur)) {
                        cand.add(cur);
                        candSet.set(cur);
                    }
                    if (cur == hub) {
                        reached = true;
                        break;
                    }
                    cur = toward[cur];
                }
                if (!reached || cand.size() == blocks.size()) {
                    continue;
                }
                boolean allTargetsEligible = true;
                for (int b : cand) {
                    for (int s : cfg.blocks[b].successors) {
                        if (!candSet.get(s) && !cfg.blocks[s].entryEligible) {
                            allTargetsEligible = false;
                            break;
                        }
                    }
                    if (!allTargetsEligible) {
                        break;
                    }
                }
                if (!allTargetsEligible) {
                    continue;
                }
                ChunkPlan priced = priceBlocks(c, cand, false);
                if (fits(priced, hotBudget, coldBudget)) {
                    blocks.clear();
                    blocks.addAll(cand);
                    inside = candSet;
                }
            }
        }
    }

    private Result buildResult(
            List<List<Integer>> chunkBlocks, List<Boolean> chunkCold, int[] blockToChunk) {
        int numChunks = chunkBlocks.size();
        int numBlocks = cfg.blocks.length;

        // Collect all cross-chunk targets (including edges from replicated hub blocks) so every
        // target receives a valid entry slot in its owning chunk.
        BitSet forcedEntries = new BitSet(numBlocks);
        for (int c = 0; c < numChunks; c++) {
            BitSet inside = new BitSet(numBlocks);
            for (int b : chunkBlocks.get(c)) {
                inside.set(b);
            }
            for (int b : chunkBlocks.get(c)) {
                for (int s : cfg.blocks[b].successors) {
                    if (!inside.get(s)) {
                        forcedEntries.set(s);
                    }
                }
            }
        }

        ChunkPlan[] plans = new ChunkPlan[numChunks];
        int[] blockToEntryIdx = new int[numBlocks];
        Arrays.fill(blockToEntryIdx, -1);
        boolean[] frameLocals = new boolean[cfg.totalLocals];

        for (int c = 0; c < numChunks; c++) {
            plans[c] =
                    priceBlocks(
                            c, chunkBlocks.get(c), chunkCold.get(c), forcedEntries, blockToChunk);
            for (int e = 0; e < plans[c].entries.length; e++) {
                int entryBlk = plans[c].entries[e];
                if (blockToChunk[entryBlk] == c) {
                    blockToEntryIdx[entryBlk] = e;
                }
            }
            for (int v = plans[c].loads.nextSetBit(0);
                    v >= 0;
                    v = plans[c].loads.nextSetBit(v + 1)) {
                frameLocals[v] = true;
            }
            for (int v = plans[c].stores.nextSetBit(0);
                    v >= 0;
                    v = plans[c].stores.nextSetBit(v + 1)) {
                frameLocals[v] = true;
            }
        }

        // Verify every external edge targets a valid owned entry.
        for (int c = 0; c < numChunks; c++) {
            BitSet inside = new BitSet(numBlocks);
            for (int b : plans[c].blocks) {
                inside.set(b);
            }
            for (int b : plans[c].blocks) {
                for (int s : cfg.blocks[b].successors) {
                    if (!inside.get(s) && (blockToChunk[s] < 0 || blockToEntryIdx[s] < 0)) {
                        return null;
                    }
                }
            }
        }

        long crossings = 0L;
        long chunk0Weight = 0L;
        long chunk0ExitWeight = 0L;
        BitSet chunk0Set = new BitSet(numBlocks);
        for (int b : plans[0].blocks) {
            chunk0Set.set(b);
            chunk0Weight += blockCounts[b];
        }
        for (int c = 0; c < numChunks; c++) {
            BitSet inside = new BitSet(numBlocks);
            for (int b : plans[c].blocks) {
                inside.set(b);
            }
            for (int b : plans[c].blocks) {
                // Skip replicated blocks in non-primary chunks so hub threading does not multiply
                // the hub's outgoing edge weights across replicas.
                if (blockToChunk[b] != c) {
                    continue;
                }
                for (int s : cfg.blocks[b].successors) {
                    if (!inside.get(s)) {
                        long w = edgeWeight(b, s);
                        crossings += w;
                        if (c == 0) {
                            chunk0ExitWeight += w;
                        }
                    }
                }
            }
        }

        boolean hasExternalPredIntoChunk0 = false;
        if (!chunk0Set.get(0)) {
            for (int c = 1; c < numChunks && !hasExternalPredIntoChunk0; c++) {
                for (int b : plans[c].blocks) {
                    for (int s : cfg.blocks[b].successors) {
                        if (chunk0Set.get(s)) {
                            hasExternalPredIntoChunk0 = true;
                            break;
                        }
                    }
                    if (hasExternalPredIntoChunk0) {
                        break;
                    }
                }
            }
        }

        boolean allOtherCold = hasProfile;
        for (int c = 1; c < numChunks; c++) {
            if (!plans[c].cold) {
                allOtherCold = false;
                break;
            }
        }
        boolean lowExitShare =
                hasProfile && chunk0Weight > 0 && chunk0ExitWeight * 10 <= chunk0Weight;
        boolean residentEligible =
                options.residentHotChunk()
                        && (chunk0Set.get(0) || hasExternalPredIntoChunk0)
                        && (allOtherCold || lowExitShare)
                        && plans[0].estimatedBytes <= options.hugeMethodLimit() - 128;

        return new Result(
                plans, blockToChunk, blockToEntryIdx, frameLocals, residentEligible, crossings);
    }

    private ChunkPlan priceSupers(int id, List<Integer> supers, boolean cold) {
        List<Integer> blocks = new ArrayList<>();
        for (int g : supers) {
            for (int b : superBlocks[g]) {
                blocks.add(b);
            }
        }
        return priceBlocks(id, blocks, cold);
    }

    private ChunkPlan priceBlocks(int id, List<Integer> rawBlocks, boolean cold) {
        return priceBlocks(id, rawBlocks, cold, null, null);
    }

    private ChunkPlan priceBlocks(
            int id,
            List<Integer> rawBlocks,
            boolean cold,
            BitSet forcedEntries,
            int[] blockToChunk) {
        int numBlocks = cfg.blocks.length;
        BitSet inside = new BitSet(numBlocks);
        for (int b : rawBlocks) {
            inside.set(b);
        }

        // Order blocks to maximize hot fallthroughs.
        int[] ordered = orderBlocksForFallthrough(rawBlocks, inside);

        // Identify entries (block 0, any block in chunk with a reachable predecessor outside, or
        // any
        // cross-chunk target forced by replicated blocks).
        List<Integer> entryList = new ArrayList<>();
        for (int b : ordered) {
            if (b == 0
                    || (forcedEntries != null
                            && blockToChunk != null
                            && forcedEntries.get(b)
                            && blockToChunk[b] == id)) {
                entryList.add(b);
                continue;
            }
            for (int pred : cfg.blocks[b].predecessors) {
                if (cfg.blocks[pred].reachable && !inside.get(pred)) {
                    entryList.add(b);
                    break;
                }
            }
        }
        int[] entries = entryList.stream().mapToInt(Integer::intValue).toArray();

        BitSet writes = new BitSet(cfg.totalLocals);
        BitSet touched = new BitSet(cfg.totalLocals);
        BitSet exitLive = new BitSet(cfg.totalLocals);
        Map<Integer, BitSet> exitStores = new TreeMap<>();
        int bodyBytes = 0;
        int inlineCharge = 0;
        int memSites = 0;
        long pieceHottest = 0L;
        int entrySpillLoadBytes = 0;
        int exitStubBytes = 0;

        for (int b : ordered) {
            var blk = cfg.blocks[b];
            bodyBytes += blk.bytes;
            if (!cold) {
                inlineCharge += blk.inlineCharge;
            }
            memSites += blk.memorySites;
            pieceHottest = Math.max(pieceHottest, blockCounts[b]);
            writes.or(blk.def);
            touched.or(blk.mayTouch);
            for (int s : blk.successors) {
                if (!inside.get(s)) {
                    exitLive.or(cfg.blocks[s].liveIn);
                    if (!exitStores.containsKey(s)) {
                        BitSet es = (BitSet) cfg.blocks[s].liveIn.clone();
                        exitStores.put(s, es);
                        int spillSlots =
                                cfg.blocks[s].entryStack != null
                                        ? abiCount(cfg.blocks[s].entryStack)
                                        : 0;
                        exitStubBytes += 10 + 12 * spillSlots;
                    }
                }
            }
        }
        for (var es : exitStores.values()) {
            es.and(writes);
        }

        BitSet stores = (BitSet) writes.clone();
        stores.and(exitLive);

        // Cold-exit sharing: an exit-specific store set costs ~11 B per stored local in every
        // exit stub. For exits the profile (almost) never takes, reuse the union store tail
        // (the emitter jumps to it when the set equals {@code stores}). Storing extra locals is
        // sound because {@code loads} contains {@code stores}, so unwritten ones hold their
        // loaded value. This keeps dispatch hubs with hundreds of rarely taken targets cheap.
        if (options.coldExitSharing() && options.exitSpecificStoreBacks() && hasProfile) {
            double threshold = COLD_EXIT_FRACTION * pieceHottest;
            for (var e : exitStores.entrySet()) {
                int target = e.getKey();
                long w = 0L;
                for (int pred : cfg.blocks[target].predecessors) {
                    if (inside.get(pred)) {
                        w += edgeWeight(pred, target);
                    }
                }
                if (w <= threshold) {
                    e.setValue((BitSet) stores.clone());
                }
            }
        }

        BitSet loads = new BitSet(cfg.totalLocals);
        for (int e : entries) {
            loads.or(cfg.blocks[e].liveIn);
            if (cfg.blocks[e].entryStack != null && cfg.blocks[e].entryStack.length > 0) {
                entrySpillLoadBytes += 11 * abiCount(cfg.blocks[e].entryStack);
            }
        }
        loads.and(touched);
        // Soundness: a write on one internal path must preserve the old value on other paths.
        loads.or(stores);

        // Optional per-entry load specialization chain (largest subset first).
        List<EntryLoadSpec> entryChain = new ArrayList<>();
        if (options.perEntryLoads() && options.maxChainedEntries() > 0 && entries.length > 1) {
            entryChain = buildEntryChain(entries, inside, touched, stores, loads);
        }

        // Count broken fallthroughs.
        int brokenFallthroughs = 0;
        for (int i = 0; i < ordered.length; i++) {
            int b = ordered[i];
            if (fallsThroughToNext(b)) {
                int nextInLayout = i + 1 < ordered.length ? ordered[i + 1] : -1;
                if (inside.get(b + 1) && nextInLayout != b + 1) {
                    brokenFallthroughs++;
                }
            }
        }

        int abiLoads = countAbiLocals(loads);
        int abiStores = countAbiLocals(stores);
        int entrySwitchBytes =
                entries.length <= 1 ? 0 : (entries.length == 2 ? 7 : 16 + 4 * entries.length);
        int extraExitStoreBytes = 0;
        if (options.exitSpecificStoreBacks() && exitStores.size() > 1) {
            for (var es : exitStores.values()) {
                if (!es.equals(stores)) {
                    extraExitStoreBytes += 11 * countAbiLocals(es);
                }
            }
        }
        int estimatedBytes =
                bodyBytes
                        + 48
                        + entrySwitchBytes
                        + entrySpillLoadBytes
                        + 12 * abiLoads
                        + 12 * abiStores
                        + exitStubBytes
                        + extraExitStoreBytes
                        + 10 * entryChain.size()
                        + 3 * brokenFallthroughs;

        boolean limited =
                options.inlineHeat() <= 0.0
                        || (!cold
                                && (!hasProfile
                                        || (funcHottest > 0
                                                && pieceHottest
                                                        >= options.inlineHeat() * funcHottest)));
        int inlineBytes = estimatedBytes + (limited ? inlineCharge : 0);

        return new ChunkPlan(
                id,
                ordered,
                entries,
                loads,
                stores,
                exitStores,
                entryChain,
                cold,
                estimatedBytes,
                inlineBytes,
                memSites);
    }

    private List<EntryLoadSpec> buildEntryChain(
            int[] entries, BitSet inside, BitSet touched, BitSet stores, BitSet unionLoads) {
        List<long[]> ranked = new ArrayList<>();
        Map<Integer, BitSet> needMap = new HashMap<>();
        int unionSlots = countAbiLocals(unionLoads);
        for (int e : entries) {
            long inflow = 0L;
            for (int p : cfg.blocks[e].predecessors) {
                if (cfg.blocks[p].reachable && !inside.get(p)) {
                    inflow += edgeWeight(p, e);
                }
            }
            BitSet need = (BitSet) cfg.blocks[e].liveIn.clone();
            need.and(touched);
            need.or(stores);
            int saved = unionSlots - countAbiLocals(need);
            if (inflow > 0 && saved > 0) {
                needMap.put(e, need);
                ranked.add(new long[] {inflow * saved, e});
            }
        }
        ranked.sort(
                (a, b) -> {
                    int cmp = Long.compare(b[0], a[0]);
                    return cmp != 0 ? cmp : Long.compare(a[1], b[1]);
                });
        List<EntryLoadSpec> chain = new ArrayList<>();
        for (long[] r : ranked) {
            if (chain.size() >= options.maxChainedEntries()) {
                break;
            }
            int e = (int) r[1];
            BitSet need = needMap.get(e);
            boolean nests = true;
            for (var other : chain) {
                if (!isSubset(need, other.neededLoads) && !isSubset(other.neededLoads, need)) {
                    nests = false;
                    break;
                }
            }
            if (nests) {
                chain.add(new EntryLoadSpec(e, need));
            }
        }
        chain.sort(
                (a, b) ->
                        Integer.compare(b.neededLoads.cardinality(), a.neededLoads.cardinality()));
        return chain;
    }

    private static boolean isSubset(BitSet a, BitSet b) {
        BitSet copy = (BitSet) a.clone();
        copy.andNot(b);
        return copy.isEmpty();
    }

    private boolean fits(ChunkPlan p, int hotBudget, int coldBudget) {
        int cap = p.cold ? coldBudget : hotBudget;
        if (p.estimatedBytes > cap) {
            return false;
        }
        boolean applyInlineLimits =
                !p.cold
                        && (options.inlineHeat() <= 0.0
                                || !hasProfile
                                || (funcHottest > 0 && p.inlineBytes > 0 && isHotPiece(p)));
        if (options.inlineLimit() > 0
                && applyInlineLimits
                && p.inlineBytes > options.inlineLimit()) {
            return false;
        }
        if (options.maxMemorySites() > 0
                && applyInlineLimits
                && p.memorySites > options.maxMemorySites()) {
            return false;
        }
        return true;
    }

    private boolean isHotPiece(ChunkPlan p) {
        long hottest = 0L;
        for (int b : p.blocks) {
            hottest = Math.max(hottest, blockCounts[b]);
        }
        return funcHottest > 0 && hottest >= options.inlineHeat() * funcHottest;
    }

    private List<Integer> expandAndOrderBlocks(List<Integer> superList) {
        List<Integer> raw = new ArrayList<>();
        for (int g : superList) {
            for (int b : superBlocks[g]) {
                raw.add(b);
            }
        }
        return raw;
    }

    private int[] orderBlocksForFallthrough(List<Integer> rawBlocks, BitSet inside) {
        int n = rawBlocks.size();
        if (n <= 1) {
            return rawBlocks.stream().mapToInt(Integer::intValue).toArray();
        }
        Integer[] sorted = rawBlocks.toArray(new Integer[0]);
        Arrays.sort(sorted);
        // Chain starts: eligible blocks by (count desc, id asc), i.e. the first block in ID order
        // with the highest count. Both lists are consumed with monotone cursors because placed
        // blocks never become unplaced; this keeps ordering O(n log n) instead of O(n^2).
        List<Integer> startOrder = new ArrayList<>(n);
        for (int b : sorted) {
            if (b == 0 || cfg.blocks[b].entryEligible) {
                startOrder.add(b);
            }
        }
        startOrder.sort(
                (a, b) -> {
                    int cmp = Long.compare(blockCounts[b], blockCounts[a]);
                    return cmp != 0 ? cmp : Integer.compare(a, b);
                });
        int startCursor = 0;
        int anyCursor = 0;
        BitSet placed = new BitSet(cfg.blocks.length);
        int[] out = new int[n];
        int outIdx = 0;

        // Prefer starting with block 0 if present, else external entry with highest inflow, else
        // lowest block ID.
        while (outIdx < n) {
            int cur = -1;
            if (outIdx == 0 && inside.get(0)) {
                cur = 0;
            } else {
                while (startCursor < startOrder.size() && placed.get(startOrder.get(startCursor))) {
                    startCursor++;
                }
                if (startCursor < startOrder.size()) {
                    cur = startOrder.get(startCursor);
                } else {
                    while (anyCursor < sorted.length && placed.get(sorted[anyCursor])) {
                        anyCursor++;
                    }
                    cur = anyCursor < sorted.length ? sorted[anyCursor] : -1;
                }
            }
            while (cur >= 0 && !placed.get(cur)) {
                placed.set(cur);
                out[outIdx++] = cur;
                // Follow fallthrough if internal and unplaced and heaviest/natural, else heaviest
                // internal successor.
                int next = -1;
                if (fallsThroughToNext(cur) && inside.get(cur + 1) && !placed.get(cur + 1)) {
                    next = cur + 1;
                } else {
                    long bestW = -1L;
                    for (int s : cfg.blocks[cur].successors) {
                        if (inside.get(s) && !placed.get(s)) {
                            long w = edgeWeight(cur, s);
                            if (next < 0 || w > bestW) {
                                bestW = w;
                                next = s;
                            }
                        }
                    }
                }
                cur = next;
            }
        }
        return out;
    }

    private boolean fallsThroughToNext(int blockId) {
        return fallsThrough[blockId];
    }

    private boolean computeFallsThroughToNext(int blockId) {
        if (blockId + 1 >= cfg.blocks.length) {
            return false;
        }
        for (int s : cfg.blocks[blockId].successors) {
            if (s == blockId + 1) {
                var last = cfg.instructions.get(cfg.blocks[blockId].endIdx - 1).opcode();
                return last != CompilerOpCode.GOTO
                        && last != CompilerOpCode.SWITCH
                        && last != CompilerOpCode.RETURN
                        && last != CompilerOpCode.TRAP
                        && last != CompilerOpCode.THROW
                        && last != CompilerOpCode.THROW_REF
                        && last != CompilerOpCode.RETURN_CALL
                        && last != CompilerOpCode.RETURN_CALL_INDIRECT
                        && last != CompilerOpCode.RETURN_CALL_REF;
            }
        }
        return false;
    }

    private int countAbiLocals(BitSet locals) {
        int count = 0;
        for (int v = locals.nextSetBit(0); v >= 0; v = locals.nextSetBit(v + 1)) {
            count += abiEntries(localType(cfg.type, cfg.body, v));
        }
        return count;
    }

    private static int abiCount(ValType[] stack) {
        int count = 0;
        for (var t : stack) {
            count += abiEntries(t);
        }
        return count;
    }

    private long edgeWeight(int from, int to) {
        return edgeWeights.getOrDefault(edgeKey(from, to), 0L);
    }

    private static long edgeKey(int from, int to) {
        return (((long) from) << 32) | (to & 0xFFFFFFFFL);
    }

    private int[] computeSuperRpo() {
        int startSuper = blockToSuper[0];
        boolean[] seen = new boolean[numSuper];
        List<Integer> post = new ArrayList<>(numSuper);
        List<int[]> stack = new ArrayList<>();
        stack.add(new int[] {startSuper, 0});
        while (!stack.isEmpty()) {
            int[] top = stack.remove(stack.size() - 1);
            int g = top[0];
            if (top[1] == 1) {
                post.add(g);
                continue;
            }
            if (seen[g]) {
                continue;
            }
            seen[g] = true;
            stack.add(new int[] {g, 1});
            // Push successors of member blocks in reverse so natural order is visited first.
            List<Integer> succSupers = new ArrayList<>();
            for (int b : superBlocks[g]) {
                for (int s : cfg.blocks[b].successors) {
                    int sg = blockToSuper[s];
                    if (sg >= 0 && sg != g && !seen[sg] && !succSupers.contains(sg)) {
                        succSupers.add(sg);
                    }
                }
            }
            for (int i = succSupers.size() - 1; i >= 0; i--) {
                stack.add(new int[] {succSupers.get(i), 0});
            }
        }
        // Reverse postorder.
        int[] rpo = new int[numSuper];
        int idx = 0;
        for (int i = post.size() - 1; i >= 0; i--) {
            rpo[idx++] = post.get(i);
        }
        for (int g = 0; g < numSuper; g++) {
            if (!seen[g]) {
                rpo[idx++] = g;
            }
        }
        return rpo;
    }

    private static int find(int[] uf, int x) {
        while (uf[x] != x) {
            uf[x] = uf[uf[x]];
            x = uf[x];
        }
        return x;
    }

    private static void union(int[] uf, int a, int b) {
        int ra = find(uf, a);
        int rb = find(uf, b);
        if (ra != rb) {
            uf[rb] = ra;
        }
    }
}
