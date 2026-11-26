package run.endive.compiler;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import run.endive.compiler.internal.ProfileRegistry;

/**
 * Collects block and edge execution counts from Endive-compiled instrumented modules.
 *
 * <p>Attach an instance via {@link MachineFactoryCompiler.Builder#withProfileCollector} and run
 * representative workloads; call {@link #snapshot()} afterwards to obtain an {@link
 * ExecutionProfile} for PGO splitting.
 */
public final class ProfileCollector {

    public enum Scope {
        /** Instrument candidate functions eligible for method splitting (> 200 instructions). */
        CANDIDATES,
        /** Instrument all non-interpreted functions in the module. */
        ALL_FUNCTIONS
    }

    private final Scope scope;
    private final int collectorId;
    private final Map<Integer, FunctionSpec> specs = new LinkedHashMap<>();
    private String moduleDigest;
    private long[] counters = new long[0];

    public ProfileCollector() {
        this(Scope.CANDIDATES);
    }

    public ProfileCollector(Scope scope) {
        this.scope = scope;
        this.collectorId = ProfileRegistry.allocateId();
        ProfileRegistry.register(collectorId, this.counters);
    }

    public Scope scope() {
        return scope;
    }

    public int collectorId() {
        return collectorId;
    }

    /** Internal registration called by Compiler during instrumented compilation. */
    public synchronized void initializeLayout(
            String moduleDigest, int totalCounters, Map<Integer, FunctionSpec> functionSpecs) {
        if (this.moduleDigest != null
                && moduleDigest != null
                && !this.moduleDigest.equals(moduleDigest)) {
            throw new IllegalStateException(
                    "ProfileCollector already bound to module digest " + this.moduleDigest);
        }
        this.moduleDigest = moduleDigest;
        if (this.specs.isEmpty()) {
            this.specs.putAll(functionSpecs);
            this.counters = new long[totalCounters];
            ProfileRegistry.register(collectorId, this.counters);
        }
    }

    public synchronized void reset() {
        Arrays.fill(counters, 0L);
    }

    /** Returns an immutable {@link ExecutionProfile} snapshot of the accumulated counters. */
    public synchronized ExecutionProfile snapshot() {
        Map<Integer, ExecutionProfile.FunctionProfile> functions = new LinkedHashMap<>();
        for (var entry : specs.entrySet()) {
            int funcId = entry.getKey();
            var spec = entry.getValue();
            long entryCount =
                    spec.entryCounterSlot >= 0 && spec.entryCounterSlot < counters.length
                            ? counters[spec.entryCounterSlot]
                            : 0L;
            long[] blockCounts = new long[spec.blockStarts.length];
            for (int b = 0; b < spec.blockStarts.length; b++) {
                int slot = spec.blockCounterBase + b;
                blockCounts[b] = slot >= 0 && slot < counters.length ? counters[slot] : 0L;
            }
            long[] edgeCounts = new long[spec.edgeFrom.length];
            for (int e = 0; e < spec.edgeFrom.length; e++) {
                int slot = spec.edgeCounterSlots[e];
                if (slot >= 0 && slot < counters.length) {
                    edgeCounts[e] = counters[slot];
                } else if (slot == -1) {
                    // Single-successor fallthrough/goto: edge count equals source block count.
                    edgeCounts[e] = blockCounts[spec.edgeFrom[e]];
                }
            }
            functions.put(
                    funcId,
                    new ExecutionProfile.FunctionProfile(
                            funcId,
                            spec.instructionCount,
                            entryCount,
                            spec.blockStarts,
                            blockCounts,
                            spec.edgeFrom,
                            spec.edgeTo,
                            edgeCounts));
        }
        return new ExecutionProfile(moduleDigest, functions);
    }

    /** Metadata describing one instrumented function's counter layout. */
    public static final class FunctionSpec {
        final int instructionCount;
        final int entryCounterSlot;
        final int[] blockStarts;
        final int blockCounterBase;
        final int[] edgeFrom;
        final int[] edgeTo;
        final int[] edgeCounterSlots; // >=0: explicit counter slot; -1: equals source block count

        public FunctionSpec(
                int instructionCount,
                int entryCounterSlot,
                int[] blockStarts,
                int blockCounterBase,
                int[] edgeFrom,
                int[] edgeTo,
                int[] edgeCounterSlots) {
            this.instructionCount = instructionCount;
            this.entryCounterSlot = entryCounterSlot;
            this.blockStarts = blockStarts;
            this.blockCounterBase = blockCounterBase;
            this.edgeFrom = edgeFrom;
            this.edgeTo = edgeTo;
            this.edgeCounterSlots = edgeCounterSlots;
        }
    }
}
