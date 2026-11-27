package run.endive.compiler.internal;

import static java.lang.invoke.MethodType.methodType;
import static org.objectweb.asm.Type.INT_TYPE;
import static org.objectweb.asm.Type.LONG_TYPE;
import static org.objectweb.asm.Type.getType;
import static org.objectweb.asm.commons.InstructionAdapter.OBJECT_TYPE;
import static run.endive.compiler.internal.Compiler.emitFunction;
import static run.endive.compiler.internal.Compiler.emitInstruction;
import static run.endive.compiler.internal.Compiler.emitLocalsDefaultInit;
import static run.endive.compiler.internal.CompilerUtil.MAX_METHOD_PARAMETER_SLOTS;
import static run.endive.compiler.internal.CompilerUtil.abiEntries;
import static run.endive.compiler.internal.CompilerUtil.emitInvokeStatic;
import static run.endive.compiler.internal.CompilerUtil.emitJvmToLong;
import static run.endive.compiler.internal.CompilerUtil.emitLoadAbiValue;
import static run.endive.compiler.internal.CompilerUtil.emitLoadValue;
import static run.endive.compiler.internal.CompilerUtil.emitLongToJvm;
import static run.endive.compiler.internal.CompilerUtil.emitStoreAbiValue;
import static run.endive.compiler.internal.CompilerUtil.emitStoreValue;
import static run.endive.compiler.internal.CompilerUtil.hasTooManyParameters;
import static run.endive.compiler.internal.CompilerUtil.jvmParameterTypes;
import static run.endive.compiler.internal.CompilerUtil.jvmReturnType;
import static run.endive.compiler.internal.CompilerUtil.jvmTypes;
import static run.endive.compiler.internal.CompilerUtil.localType;
import static run.endive.compiler.internal.CompilerUtil.slotCount;
import static run.endive.compiler.internal.Emitters.emitDefaultReturn;
import static run.endive.compiler.internal.ShadedRefs.CHECK_INTERRUPTION;

import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.InstructionAdapter;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Frame;
import run.endive.compiler.ExecutionProfile;
import run.endive.compiler.MethodSplittingOptions;
import run.endive.runtime.Instance;
import run.endive.runtime.Memory;
import run.endive.wasm.types.FunctionBody;
import run.endive.wasm.types.FunctionType;
import run.endive.wasm.types.ValType;

/**
 * Splits functions too large for HotSpot to JIT into smaller methods. See
 * compiler/METHOD_SPLITTING.md.
 */
final class MethodSplitter {

    /** How to split one function. */
    static final class Plan {
        final int totalSize;
        final boolean trampoline;
        // index of the first instruction of each chunk (legacy / direct / profiling)
        final int[] starts;
        // trampoline only: operand-stack types each chunk receives through the frame
        final ValType[][] entryStacks;
        // optional profiling plan when auto-splitting an instrumented function
        final ProfileInstrumenter.FunctionPlan profilePlan;
        final String mainInternalClassName;
        // PGO-partitioned plan fields (non-null when emitted via PgoSplitterEmitter)
        final SplitterCfg cfg;
        final PgoPartitioner.Result pgoResult;
        final MethodSplittingOptions options;
        final ExecutionProfile.FunctionProfile funcProfile;
        final boolean resident;
        // Decision record (compiler/METHOD_SPLITTING.md, "Decision report"): which planner built
        // this plan, the hot budget it was built at, why a PGO-planned trampoline was not used,
        // per-chunk bytecode sizes, and the hot footprint of the profiled function.
        String planner = "";
        int rungBudget = -1;
        String fallbackReason;
        int hotFootprint = -1;
        int[] chunkSizes;

        private Plan(
                int totalSize,
                boolean trampoline,
                int[] starts,
                ValType[][] entryStacks,
                ProfileInstrumenter.FunctionPlan profilePlan,
                String mainInternalClassName,
                SplitterCfg cfg,
                PgoPartitioner.Result pgoResult,
                MethodSplittingOptions options,
                ExecutionProfile.FunctionProfile funcProfile,
                boolean resident) {
            this.totalSize = totalSize;
            this.trampoline = trampoline;
            this.starts = starts;
            this.entryStacks = entryStacks;
            this.profilePlan = profilePlan;
            this.mainInternalClassName = mainInternalClassName;
            this.cfg = cfg;
            this.pgoResult = pgoResult;
            this.options = options;
            this.funcProfile = funcProfile;
            this.resident = resident;
        }

        boolean isTrampoline() {
            return trampoline;
        }

        int chunkCount() {
            return pgoResult != null ? pgoResult.chunks.length : starts.length;
        }
    }

    /** Details recorded when an over-limit function could not be split by any planner. */
    static final class PlanFailure {
        final int totalSize;
        final boolean profiled;
        final int hotFootprint;
        final String reason;

        PlanFailure(int totalSize, boolean profiled, int hotFootprint, String reason) {
            this.totalSize = totalSize;
            this.profiled = profiled;
            this.hotFootprint = hotFootprint;
            this.reason = reason;
        }
    }

    private static final Type LONG_ARRAY_TYPE = Type.getType(long[].class);
    private static final ValType[] EMPTY_STACK = new ValType[0];

    static final int MIN_INSTRUCTIONS = 200;
    // Sizes are estimates, so stay well under the JVM's 64 KB even with a raised limit.
    private static final int MAX_CHUNK_SIZE = Math.min(Compiler.HUGE_METHOD_LIMIT, 48000);
    // Hard cap for every PGO-planned method. Above 32,767 B, branch offsets need goto_w, and ASM's
    // ClassWriter rewrite of those (replaceAsmInstructions) was seen to throw
    // ArrayIndexOutOfBoundsException on a 45 KB multi-entry cold chunk, failing the whole module.
    static final int MAX_SAFE_CHUNK_BYTES = 32000;
    private static final int SWITCH_CUT_MIN_TARGETS = 8;
    private static final int MAX_TRAMPOLINE_CHUNKS = 4096;
    private static final int MAX_SPILL = 8;
    private static final int CHUNK_BASE_COST = 64;
    private static final int LOCAL_SYNC_COST = 10;
    private static final int PC_DONE = -1;

    private final Context ctx;
    private final FunctionType type;
    private final FunctionBody body;
    private final List<CompilerInstruction> instructions;
    private final int totalLocals;
    // trampoline frame: the locals (a v128 takes two), the PC, then the spilled operand stack
    private final int[] frameIndex;
    private final int pcIndex;
    private final int spillBase;
    private final Type returnType;
    private final String funcName;
    private final String chunkClass;
    private final Map<Long, Label> labels = new HashMap<>();
    private final Map<Long, Integer> labelPositions = new HashMap<>();
    private final Set<Long> visitedTargets = new HashSet<>();

    private int[] sizes;
    private final Map<Long, Frame<BasicValue>> labelFrames = new HashMap<>();

    private MethodSplitter(Context ctx, List<CompilerInstruction> instructions) {
        this.ctx = ctx;
        this.type = ctx.getType();
        this.body = ctx.getBody();
        this.instructions = instructions;
        this.totalLocals = type.params().size() + body.localTypes().size();
        this.frameIndex = new int[totalLocals];
        int index = 0;
        for (int i = 0; i < totalLocals; i++) {
            frameIndex[i] = index;
            index += abiEntries(localType(type, body, i));
        }
        this.pcIndex = index;
        this.spillBase = index + 1;
        this.returnType = getType(jvmReturnType(type));
        this.funcName = ctx.methodNameForFunc(ctx.getId());
        this.chunkClass = ctx.classNameForFuncGroup(ctx.internalClassName(), ctx.getId());
        for (var ins : instructions) {
            for (long target : ins.labelTargets()) {
                labels.putIfAbsent(target, new Label());
            }
        }
        for (int i = 0; i < instructions.size(); i++) {
            var ins = instructions.get(i);
            if (ins.opcode() == CompilerOpCode.LABEL && labels.containsKey(ins.operand(0))) {
                labelPositions.put(ins.operand(0), i);
            }
        }
    }

    /** Returns how to split the function compiled by {@code ctx}, or null to keep it whole. */
    static Plan plan(Context ctx, List<CompilerInstruction> instructions) {
        return plan(ctx, null, instructions, MethodSplittingOptions.defaults());
    }

    /**
     * Returns a PGO-aware split plan for {@code ctx} using {@code options}, or null to keep the
     * function whole.
     */
    static Plan plan(
            Context ctx,
            Context frameCtx,
            List<CompilerInstruction> instructions,
            MethodSplittingOptions options) {
        return plan(ctx, frameCtx, instructions, options, null);
    }

    static Plan plan(
            Context ctx,
            Context frameCtx,
            List<CompilerInstruction> instructions,
            MethodSplittingOptions options,
            PlanFailure[] failureOut) {
        if (!options.enabled()) {
            return null;
        }
        var type = ctx.getType();
        if (instructions.size() <= MIN_INSTRUCTIONS
                || hasTooManyParameters(type)
                || type.hasObjectRefParams()
                || type.hasObjectRefReturns()
                || ctx.getBody().localTypes().stream().anyMatch(ValType::isObjectRef)) {
            return null;
        }
        SplitterCfg cfg = SplitterCfg.build(ctx, instructions, options.sparseSwitchLowering());
        if (cfg == null) {
            return null;
        }
        int limit = Math.min(options.hugeMethodLimit(), 48000);
        ExecutionProfile profile = options.executionProfile();
        ExecutionProfile.FunctionProfile funcProfile =
                profile != null ? profile.function(ctx.getId()) : null;

        boolean overHugeLimit = cfg.totalBytes > limit;
        boolean coldDmlTrigger = false;
        if (!overHugeLimit
                && options.coldDmlSplitting()
                && options.inlineLimit() > 0
                && funcProfile != null
                && funcProfile.hottestBlockCount() > 0) {
            int[] bStarts = new int[cfg.blocks.length];
            for (int b = 0; b < cfg.blocks.length; b++) {
                bStarts[b] = cfg.blocks[b].startIdx;
            }
            if (funcProfile.matchesShape(instructions.size(), bStarts)) {
                int inlineSum = cfg.totalBytes;
                int coldBytes = 0;
                for (int b = 0; b < cfg.blocks.length; b++) {
                    if (cfg.blocks[b].reachable) {
                        if (funcProfile.blockCount(b) == 0) {
                            coldBytes += cfg.blocks[b].bytes;
                        } else {
                            inlineSum += cfg.blocks[b].inlineCharge;
                        }
                    }
                }
                if (inlineSum > options.inlineLimit() && coldBytes >= 1000) {
                    coldDmlTrigger = true;
                }
            }
        }
        if (!overHugeLimit && !coldDmlTrigger) {
            return null;
        }

        var splitter = new MethodSplitter(ctx, instructions);
        splitter.sizes = cfg.instructionEndSizes;
        splitter.labelFrames.putAll(cfg.labelFrames);
        var branches = splitter.branches();
        if (branches == null) {
            return null;
        }

        if (overHugeLimit && splitter.canSplitDirect()) {
            int[] starts =
                    splitter.planDirectWithProfile(
                            branches, cfg, funcProfile, Math.min(limit, MAX_SAFE_CHUNK_BYTES));
            if (starts != null) {
                var direct =
                        new Plan(
                                cfg.totalBytes,
                                false,
                                starts,
                                null,
                                null,
                                null,
                                cfg,
                                null,
                                options,
                                funcProfile,
                                false);
                direct.chunkSizes = computeStartChunkSizes(starts, cfg.instructionEndSizes);
                return describe(direct, "direct", cfg, funcProfile, instructions.size(), null);
            }
        }

        if (frameCtx == null) {
            if (!overHugeLimit) {
                return null;
            }
            Plan structural = splitter.planTrampoline(cfg.totalBytes, branches, null, null);
            if (structural != null) {
                structural.chunkSizes =
                        computeStartChunkSizes(structural.starts, cfg.instructionEndSizes);
                return describe(
                        structural,
                        "structural-trampoline",
                        cfg,
                        funcProfile,
                        instructions.size(),
                        null);
            }
            if (failureOut != null && failureOut.length > 0) {
                failureOut[0] =
                        new PlanFailure(
                                cfg.totalBytes,
                                funcProfile != null,
                                hotFootprint(cfg, funcProfile, instructions.size(), 0.9),
                                "structural trampoline failed");
            }
            return null;
        }
        var why = new StringBuilder();
        Plan pgoPlan =
                planPgoTrampoline(
                        ctx,
                        frameCtx,
                        cfg,
                        funcProfile,
                        options,
                        limit,
                        coldDmlTrigger && !overHugeLimit,
                        why);
        if (pgoPlan != null) {
            return describe(pgoPlan, "trampoline", cfg, funcProfile, instructions.size(), null);
        }
        if (overHugeLimit) {
            String reason = why.length() > 0 ? why.toString() : "no partition on any rung";
            Plan structural = splitter.planTrampoline(cfg.totalBytes, branches, null, null);
            if (structural != null) {
                structural.chunkSizes =
                        computeStartChunkSizes(structural.starts, cfg.instructionEndSizes);
                return describe(
                        structural,
                        "structural-trampoline",
                        cfg,
                        funcProfile,
                        instructions.size(),
                        reason);
            }
            if (failureOut != null && failureOut.length > 0) {
                failureOut[0] =
                        new PlanFailure(
                                cfg.totalBytes,
                                funcProfile != null,
                                hotFootprint(cfg, funcProfile, instructions.size(), 0.9),
                                reason + "; structural trampoline also failed");
            }
        }
        return null;
    }

    private static int[] computeStartChunkSizes(int[] starts, int[] instructionEndSizes) {
        int[] out = new int[starts.length];
        int totalIns = instructionEndSizes.length;
        for (int c = 0; c < starts.length; c++) {
            int startIdx = starts[c];
            int endIdx = c + 1 < starts.length ? starts[c + 1] : totalIns;
            int prevBytes = startIdx > 0 ? instructionEndSizes[startIdx - 1] : 0;
            out[c] = instructionEndSizes[endIdx - 1] - prevBytes;
        }
        return out;
    }

    private static Plan describe(
            Plan plan,
            String planner,
            SplitterCfg cfg,
            ExecutionProfile.FunctionProfile funcProfile,
            int instructionCount,
            String fallbackReason) {
        if (plan != null) {
            plan.planner = planner;
            plan.fallbackReason = fallbackReason;
            plan.hotFootprint = hotFootprint(cfg, funcProfile, instructionCount, 0.9);
        }
        return plan;
    }

    /**
     * Bytecode bytes plus C2 inline charge of the fewest blocks that cover {@code share} of the
     * function's block executions, or -1 without a matching profile. On HotSpot it predicts what
     * a profile can buy: below ~8 KB the hot path fits one C2 compilation, above ~25 KB blind and
     * profile-guided layouts were within a few percent (pgo-splitting plan 8.16).
     */
    static int hotFootprint(
            SplitterCfg cfg,
            ExecutionProfile.FunctionProfile funcProfile,
            int instructionCount,
            double share) {
        if (funcProfile == null) {
            return -1;
        }
        int[] starts = new int[cfg.blocks.length];
        for (int b = 0; b < starts.length; b++) {
            starts[b] = cfg.blocks[b].startIdx;
        }
        if (!funcProfile.matchesShape(instructionCount, starts)) {
            return -1;
        }
        List<Integer> executed = new ArrayList<>();
        double total = 0;
        for (int b = 0; b < cfg.blocks.length; b++) {
            long count = funcProfile.blockCount(b);
            if (cfg.blocks[b].reachable && count > 0) {
                executed.add(b);
                total += count;
            }
        }
        executed.sort((x, y) -> Long.compare(funcProfile.blockCount(y), funcProfile.blockCount(x)));
        double covered = 0;
        int bytes = 0;
        for (int b : executed) {
            if (covered >= share * total) {
                break;
            }
            bytes += cfg.blocks[b].bytes + cfg.blocks[b].inlineCharge;
            covered += funcProfile.blockCount(b);
        }
        return bytes;
    }

    private static Plan planPgoTrampoline(
            Context entryCtx,
            Context frameCtx,
            SplitterCfg cfg,
            ExecutionProfile.FunctionProfile funcProfile,
            MethodSplittingOptions options,
            int limit,
            boolean requireResidentColdOnly,
            StringBuilder why) {
        PgoPartitioner partitioner = new PgoPartitioner(cfg, funcProfile, options);
        int chunkLimit = Math.min(limit, MAX_SAFE_CHUNK_BYTES);
        int coldLimit =
                Math.min(
                        options.coldChunkLimit() > 0
                                ? Math.max(options.coldChunkLimit(), chunkLimit)
                                : chunkLimit,
                        MAX_SAFE_CHUNK_BYTES);
        int[] rungs = {
            Math.max(512, chunkLimit - 64),
            Math.max(512, (int) (chunkLimit * 0.90)),
            Math.max(512, (int) (chunkLimit * 0.80)),
            Math.max(512, (int) (chunkLimit * 0.70))
        };

        for (int rungBudget : rungs) {
            // Cold chunks are packed against a budget that shrinks with the rung like the hot
            // one: the partitioner's estimate can undershoot the emitted size by a few dozen
            // bytes, and with a fixed cold budget every rung would reproduce the same
            // oversized cold chunk and the whole function would fall back to the structural
            // splitter (seen on SQLite's 88 KB VDBE loop and a 37 KB QuickJS function).
            int coldRung = Math.max(512, (int) ((long) coldLimit * rungBudget / chunkLimit));
            PgoPartitioner.Result res = partitioner.partition(rungBudget, coldRung);
            if (res == null) {
                note(why, rungBudget, "no partition");
                continue;
            }
            if (requireResidentColdOnly) {
                if (!res.residentEligible) {
                    note(why, rungBudget, "not resident-eligible");
                    continue;
                }
                boolean allCold = true;
                for (int c = 1; c < res.chunks.length; c++) {
                    if (!res.chunks[c].cold) {
                        allCold = false;
                        break;
                    }
                }
                if (!allCold) {
                    note(why, rungBudget, "executed code outside the resident root");
                    continue;
                }
            }
            boolean[] modes =
                    res.residentEligible && !requireResidentColdOnly
                            ? new boolean[] {true, false}
                            : new boolean[] {res.residentEligible};
            for (boolean resident : modes) {
                var emitter =
                        new PgoSplitterEmitter(
                                cfg, res, options, funcProfile, frameCtx, entryCtx, resident);
                int[] sizes = emitter.measureAllSizes();
                int numChunks = res.chunks.length;
                int rootSize = sizes[numChunks];
                int helperSize = resident ? sizes[numChunks + 1] : 0;
                int rootCap = resident ? chunkLimit : MAX_SAFE_CHUNK_BYTES;
                int helperCap = MAX_SAFE_CHUNK_BYTES;
                String mode = resident ? " resident" : "";
                if (rootSize > rootCap || helperSize > helperCap) {
                    note(
                            why,
                            rungBudget,
                            rootSize > rootCap
                                    ? (resident
                                            ? "root resident est "
                                                    + res.chunks[0].estimatedBytes
                                                    + " emitted "
                                                    + rootSize
                                                    + ">"
                                                    + rootCap
                                            : "driver emitted " + rootSize + ">" + rootCap)
                                    : "resident helper emitted " + helperSize + ">" + helperCap);
                    continue;
                }
                boolean ok = true;
                int startChunk = resident ? 1 : 0;
                for (int c = startChunk; c < numChunks; c++) {
                    int cap = res.chunks[c].cold ? coldLimit : chunkLimit;
                    if (sizes[c] > cap) {
                        note(
                                why,
                                rungBudget,
                                (res.chunks[c].cold ? "cold" : "hot")
                                        + " chunk "
                                        + c
                                        + mode
                                        + " est "
                                        + res.chunks[c].estimatedBytes
                                        + " emitted "
                                        + sizes[c]
                                        + ">"
                                        + cap);
                        ok = false;
                        break;
                    }
                }
                if (ok) {
                    Plan pgo =
                            new Plan(
                                    cfg.totalBytes,
                                    true,
                                    null,
                                    null,
                                    null,
                                    null,
                                    cfg,
                                    res,
                                    options,
                                    funcProfile,
                                    resident);
                    pgo.rungBudget = rungBudget;
                    int[] chunkSizes = new int[numChunks];
                    if (resident) {
                        chunkSizes[0] = rootSize;
                        System.arraycopy(sizes, 1, chunkSizes, 1, numChunks - 1);
                    } else {
                        System.arraycopy(sizes, 0, chunkSizes, 0, numChunks);
                    }
                    pgo.chunkSizes = chunkSizes;
                    return pgo;
                }
            }
        }
        return null;
    }

    private static void note(StringBuilder why, int rungBudget, String what) {
        if (why != null) {
            why.append(why.length() == 0 ? "" : "; ").append("rung ").append(rungBudget);
            why.append(": ").append(what);
        }
    }

    /** Auto-splits an instrumented function whose counter-instrumented bytecode exceeds the limit. */
    static Plan planForProfiling(
            Context ctx,
            ProfileInstrumenter.FunctionPlan profilePlan,
            String mainInternalClassName,
            int[] instrumentedSizes) {
        var instructions = profilePlan.cfg.instructions;
        int totalSize = instrumentedSizes[instructions.size() - 1];
        if (totalSize <= MAX_CHUNK_SIZE) {
            return null;
        }
        var splitter = new MethodSplitter(ctx, instructions);
        splitter.sizes = instrumentedSizes;
        splitter.labelFrames.putAll(profilePlan.cfg.labelFrames);
        var branches = splitter.branches();
        if (branches == null) {
            return null;
        }
        int[] starts = splitter.canSplitDirect() ? splitter.planDirect(branches) : null;
        if (starts != null) {
            return new Plan(
                    totalSize,
                    false,
                    starts,
                    null,
                    profilePlan,
                    mainInternalClassName,
                    null,
                    null,
                    null,
                    null,
                    false);
        }
        return splitter.planTrampoline(totalSize, branches, profilePlan, mainInternalClassName);
    }

    /** Emits the function compiled by {@code ctx} as split by {@code plan}. */
    static void emit(
            Plan plan,
            ClassVisitor classWriter,
            Context ctx,
            Context frameCtx,
            List<CompilerInstruction> instructions,
            InstructionAdapter asm) {
        if (plan.pgoResult != null) {
            new PgoSplitterEmitter(
                            plan.cfg,
                            plan.pgoResult,
                            plan.options,
                            plan.funcProfile,
                            frameCtx,
                            ctx,
                            plan.resident)
                    .emit(classWriter, asm);
        } else if (plan.trampoline) {
            new MethodSplitter(frameCtx, instructions).emitTrampoline(plan, classWriter, ctx, asm);
        } else {
            new MethodSplitter(ctx, instructions).emitDirect(plan, classWriter, asm);
        }
    }

    // Every branch as {source index, target index}, or null if a target is not placed.
    private List<int[]> branches() {
        List<int[]> branches = new ArrayList<>();
        for (int i = 0; i < instructions.size(); i++) {
            var ins = instructions.get(i);
            switch (ins.opcode()) {
                case GOTO:
                case IFEQ:
                case IFNE:
                case SWITCH:
                    for (long target : ins.labelTargets()) {
                        Integer pos = labelPositions.get(target);
                        if (pos == null) {
                            return null;
                        }
                        branches.add(new int[] {i, pos});
                    }
                    break;
                default:
                    break;
            }
        }
        return branches;
    }

    private boolean canSplitDirect() {
        int slots = 2; // Memory, Instance
        for (ValType param : type.params()) {
            slots += slotCount(param);
        }
        for (ValType local : body.localTypes()) {
            slots += slotCount(local);
        }
        return slots <= MAX_METHOD_PARAMETER_SLOTS
                && instructions.stream()
                        .noneMatch(ins -> ins.opcode() == CompilerOpCode.TRY_CATCH_BLOCK);
    }

    // Chunk starts for a direct split with optional PGO cut selection.
    private int[] planDirectWithProfile(
            List<int[]> branches,
            SplitterCfg cfg,
            ExecutionProfile.FunctionProfile funcProfile,
            int limit) {
        if (funcProfile == null) {
            return planDirect(branches, limit);
        }
        int[] bStarts = new int[cfg.blocks.length];
        for (int b = 0; b < cfg.blocks.length; b++) {
            bStarts[b] = cfg.blocks[b].startIdx;
        }
        if (!funcProfile.matchesShape(instructions.size(), bStarts)) {
            throw new IllegalArgumentException(
                    "ExecutionProfile shape mismatch for funcId " + cfg.funcId);
        }
        Set<Integer> loopHeaders = new HashSet<>();
        for (int[] branch : branches) {
            if (branch[1] <= branch[0]) {
                loopHeaders.add(branch[1]);
            }
        }
        TreeSet<Integer> baseCandidates = new TreeSet<>();
        for (var label : labelPositions.entrySet()) {
            int pos = label.getValue();
            if (!loopHeaders.contains(pos)
                    && !isCrossed(branches, pos, -1)
                    && isStackEmpty(label.getKey())) {
                baseCandidates.add(pos);
            }
        }
        // First try without mandatory SWITCH cuts so hot switch arms aren't forcibly cut.
        int[] minCutStarts = planDirectMinCut(baseCandidates, cfg, funcProfile, limit);
        if (minCutStarts != null && switchesAlignedWithStarts(minCutStarts)) {
            return minCutStarts;
        }
        // Fallback: include SWITCH targets as mandatory cuts, as in upstream planDirect.
        TreeSet<Integer> allCandidates = new TreeSet<>(baseCandidates);
        for (int i = 0; i < instructions.size(); i++) {
            var ins = instructions.get(i);
            if (ins.opcode() != CompilerOpCode.SWITCH
                    || ins.operands().distinct().count() < SWITCH_CUT_MIN_TARGETS) {
                continue;
            }
            for (long target : ins.operands().distinct().toArray()) {
                Integer pos = labelPositions.get(target);
                if (pos == null
                        || loopHeaders.contains(pos)
                        || isCrossed(branches, pos, i)
                        || !isStackEmpty(target)) {
                    continue;
                }
                allCandidates.add(pos);
            }
        }
        int[] fallbackStarts = planDirectMinCut(allCandidates, cfg, funcProfile, limit);
        if (fallbackStarts != null && switchesAlignedWithStarts(fallbackStarts)) {
            return fallbackStarts;
        }
        return planDirect(branches, limit);
    }

    private int[] planDirectMinCut(
            Set<Integer> candidates,
            SplitterCfg cfg,
            ExecutionProfile.FunctionProfile funcProfile,
            int limit) {
        List<Integer> list = new ArrayList<>(candidates);
        List<Integer> cuts = new ArrayList<>();
        int chunkStart = 0;
        int chunkStartSize = 0;
        int totalSize = sizes[sizes.length - 1];
        int i = 0;
        while (totalSize - chunkStartSize > limit) {
            int bestPos = -1;
            long bestWeight = Long.MAX_VALUE;
            while (i < list.size() && sizes[list.get(i)] - chunkStartSize <= limit) {
                int pos = list.get(i);
                if (pos > chunkStart) {
                    int b = cfg.instructionBlock[pos];
                    long w = b >= 0 ? funcProfile.blockCount(b) : Long.MAX_VALUE;
                    if (w < bestWeight || (w == bestWeight && pos > bestPos)) {
                        bestWeight = w;
                        bestPos = pos;
                    }
                }
                i++;
            }
            if (bestPos <= chunkStart) {
                return null;
            }
            cuts.add(bestPos);
            chunkStart = bestPos;
            chunkStartSize = sizes[bestPos];
            // Rewind i to first candidate > bestPos.
            while (i > 0 && list.get(i - 1) > bestPos) {
                i--;
            }
        }
        if (cuts.isEmpty()) {
            return null;
        }
        int[] starts = new int[cuts.size() + 1];
        for (int k = 0; k < cuts.size(); k++) {
            starts[k + 1] = cuts.get(k) + 1;
        }
        return starts;
    }

    private boolean switchesAlignedWithStarts(int[] starts) {
        for (int i = 0; i < instructions.size(); i++) {
            var ins = instructions.get(i);
            if (ins.opcode() != CompilerOpCode.SWITCH) {
                continue;
            }
            for (int t = 0; t < ins.operandCount(); t++) {
                Integer pos = labelPositions.get(ins.operand(t));
                if (pos == null) {
                    return false;
                }
                if (chunkOf(starts, pos) != chunkOf(starts, i)
                        && Arrays.binarySearch(starts, pos + 1) < 0) {
                    return false;
                }
            }
        }
        return true;
    }

    private int[] planDirect(List<int[]> branches) {
        return planDirect(branches, MAX_CHUNK_SIZE);
    }

    // Chunk starts for a direct split, or null. A cut after a label ends a chunk with it.
    private int[] planDirect(List<int[]> branches, int limit) {
        Set<Integer> loopHeaders = new HashSet<>();
        for (int[] branch : branches) {
            if (branch[1] <= branch[0]) {
                loopHeaders.add(branch[1]);
            }
        }

        TreeSet<Integer> candidates = new TreeSet<>();
        for (var label : labelPositions.entrySet()) {
            int pos = label.getValue();
            if (!loopHeaders.contains(pos)
                    && !isCrossed(branches, pos, -1)
                    && isStackEmpty(label.getKey())) {
                candidates.add(pos);
            }
        }

        // Each target of a large br_table that can be cut must be, ignoring its own branches.
        Set<Integer> mandatory = new HashSet<>();
        for (int i = 0; i < instructions.size(); i++) {
            var ins = instructions.get(i);
            if (ins.opcode() != CompilerOpCode.SWITCH
                    || ins.operands().distinct().count() < SWITCH_CUT_MIN_TARGETS) {
                continue;
            }
            for (long target : ins.operands().distinct().toArray()) {
                Integer pos = labelPositions.get(target);
                if (pos == null
                        || loopHeaders.contains(pos)
                        || isCrossed(branches, pos, i)
                        || !isStackEmpty(target)) {
                    continue;
                }
                candidates.add(pos);
                mandatory.add(pos);
            }
        }

        List<Integer> cuts = new ArrayList<>();
        int chunkStart = 0;
        int chunkStartSize = 0;
        int lastCandidate = -1;
        for (int pos : candidates) {
            if (sizes[pos] - chunkStartSize > limit) {
                if (lastCandidate <= chunkStart) {
                    return null;
                }
                cuts.add(lastCandidate);
                chunkStart = lastCandidate;
                chunkStartSize = sizes[lastCandidate];
                if (sizes[pos] - chunkStartSize > limit) {
                    return null;
                }
            }
            if (!mandatory.contains(pos)) {
                lastCandidate = pos;
            } else if (pos > chunkStart) {
                cuts.add(pos);
                chunkStart = pos;
                chunkStartSize = sizes[pos];
            }
        }
        int totalSize = sizes[sizes.length - 1];
        if (totalSize - chunkStartSize > limit) {
            if (lastCandidate <= chunkStart) {
                return null;
            }
            cuts.add(lastCandidate);
            if (totalSize - sizes[lastCandidate] > limit) {
                return null;
            }
        }
        if (cuts.isEmpty()) {
            return null;
        }

        int[] starts = new int[cuts.size() + 1];
        for (int k = 0; k < cuts.size(); k++) {
            starts[k + 1] = cuts.get(k) + 1;
        }
        // A switch target in another chunk must be the label that ends a chunk.
        for (int i = 0; i < instructions.size(); i++) {
            var ins = instructions.get(i);
            if (ins.opcode() != CompilerOpCode.SWITCH) {
                continue;
            }
            for (int t = 0; t < ins.operandCount(); t++) {
                Integer pos = labelPositions.get(ins.operand(t));
                if (pos == null) {
                    return null;
                }
                if (chunkOf(starts, pos) != chunkOf(starts, i)
                        && Arrays.binarySearch(starts, pos + 1) < 0) {
                    return null;
                }
            }
        }
        return starts;
    }

    // True if a branch other than a forward one from skipSwitch jumps over the end of pos.
    private static boolean isCrossed(List<int[]> branches, int pos, int skipSwitch) {
        for (int[] branch : branches) {
            int from = Math.min(branch[0], branch[1]);
            int to = Math.max(branch[0], branch[1]);
            if (from != skipSwitch && from <= pos && pos < to) {
                return true;
            }
        }
        return false;
    }

    private boolean isStackEmpty(long label) {
        Frame<BasicValue> frame = labelFrames.get(label);
        return frame != null && frame.getStackSize() == 0;
    }

    private Plan planTrampoline(
            int totalSize,
            List<int[]> branches,
            ProfileInstrumenter.FunctionPlan profilePlan,
            String mainInternalClassName) {
        TreeSet<Integer> candidates = new TreeSet<>();
        Map<Integer, ValType[]> stacks = new HashMap<>();
        candidates.add(0);
        stacks.put(0, EMPTY_STACK);
        for (var label : labelPositions.entrySet()) {
            ValType[] stack = spillableStack(label.getKey());
            if (stack != null) {
                candidates.add(label.getValue());
                stacks.put(label.getValue(), stack);
            }
        }

        // A try_table's declaration, range and handler must be in one chunk.
        for (int i = 0; i < instructions.size(); i++) {
            var ins = instructions.get(i);
            if (ins.opcode() != CompilerOpCode.TRY_CATCH_BLOCK) {
                continue;
            }
            Integer start = labelPositions.get(ins.operand(0));
            Integer end = labelPositions.get(ins.operand(1));
            Integer handler = labelPositions.get(ins.operand(2));
            if (start == null || end == null || handler == null) {
                return null;
            }
            int lo = Math.min(i, Math.min(start, Math.min(end, handler)));
            int hi = Math.max(i, Math.max(start, Math.max(end, handler)));
            candidates.subSet(lo + 1, hi + 1).clear();
        }

        int budget =
                MAX_CHUNK_SIZE - CHUNK_BASE_COST - Math.min(totalLocals, 16) * LOCAL_SYNC_COST * 2;
        for (int attempt = 0; attempt < 3; attempt++) {
            int attemptBudget = budget - (budget / 4) * attempt;
            if (attemptBudget < 512) {
                break;
            }
            int[] starts = planTrampolineStarts(attemptBudget, candidates, branches);
            if (starts != null) {
                ValType[][] entryStacks = new ValType[starts.length][];
                for (int k = 0; k < starts.length; k++) {
                    entryStacks[k] = stacks.get(starts[k]);
                }
                return new Plan(
                        totalSize,
                        true,
                        starts,
                        entryStacks,
                        profilePlan,
                        mainInternalClassName,
                        null,
                        null,
                        null,
                        null,
                        false);
            }
        }
        return null;
    }

    private int[] planTrampolineStarts(
            int budget, NavigableSet<Integer> candidates, List<int[]> branches) {
        TreeSet<Integer> starts = new TreeSet<>();
        starts.add(0);
        int chunkBase = 0;
        int prev = -1;
        for (int c : candidates) {
            if (c == 0) {
                continue;
            }
            if (sizes[c - 1] - chunkBase > budget) {
                if (prev > starts.last()) {
                    starts.add(prev);
                    chunkBase = sizes[prev - 1];
                }
                if (sizes[c - 1] - chunkBase > budget) {
                    starts.add(c);
                    chunkBase = sizes[c - 1];
                }
            }
            prev = c;
        }

        for (int round = 0; ; round++) {
            for (int pass = 0; ; pass++) {
                List<Integer> forced = new ArrayList<>();
                for (int[] branch : branches) {
                    int sourceChunk = starts.floor(branch[0]);
                    int targetChunk = starts.floor(branch[1]);
                    if (sourceChunk != targetChunk && targetChunk != branch[1]) {
                        forced.add(branch[1]);
                    }
                }
                if (forced.isEmpty()) {
                    break;
                }
                for (int target : forced) {
                    if (!candidates.contains(target)) {
                        return null;
                    }
                    starts.add(target);
                }
                if (starts.size() > MAX_TRAMPOLINE_CHUNKS || pass > 64) {
                    return null;
                }
            }

            List<Integer> list = new ArrayList<>(starts);
            int oversized = -1;
            for (int k = 0; k < list.size(); k++) {
                int to = k + 1 < list.size() ? list.get(k + 1) : instructions.size();
                if (trampolineChunkCost(list.get(k), to) > MAX_CHUNK_SIZE) {
                    oversized = k;
                    break;
                }
            }
            if (oversized < 0) {
                break;
            }
            if (round > 64 || starts.size() > MAX_TRAMPOLINE_CHUNKS) {
                return null;
            }

            int from = list.get(oversized);
            int to = oversized + 1 < list.size() ? list.get(oversized + 1) : instructions.size();
            var inside = candidates.subSet(from + 1, to);
            if (inside.isEmpty()) {
                return null;
            }
            int split = inside.first();
            for (int c : inside) {
                if (trampolineChunkCost(from, c) > MAX_CHUNK_SIZE) {
                    break;
                }
                split = c;
            }
            starts.add(split);
        }

        if (starts.size() < 2 || starts.size() > MAX_TRAMPOLINE_CHUNKS) {
            return null;
        }
        return starts.stream().mapToInt(Integer::intValue).toArray();
    }

    private int trampolineChunkCost(int from, int to) {
        var slice = instructions.subList(from, to);
        boolean[] touched = localsUsed(slice, true);
        boolean[] written = localsUsed(slice, false);
        int synced = 0;
        for (int i = 0; i < totalLocals; i++) {
            synced += (touched[i] ? 1 : 0) + (written[i] ? 1 : 0);
        }
        int bytecode = sizes[to - 1] - (from == 0 ? 0 : sizes[from - 1]);
        return bytecode + CHUNK_BASE_COST + synced * LOCAL_SYNC_COST;
    }

    // Locals the slice writes, and also those it reads if withReads.
    private boolean[] localsUsed(List<CompilerInstruction> slice, boolean withReads) {
        boolean[] used = new boolean[totalLocals];
        for (var ins : slice) {
            switch (ins.opcode()) {
                case LOCAL_GET:
                    if (withReads) {
                        used[(int) ins.operand(0)] = true;
                    }
                    break;
                case LOCAL_SET:
                case LOCAL_TEE:
                    used[(int) ins.operand(0)] = true;
                    break;
                default:
                    break;
            }
        }
        return used;
    }

    // Operand-stack types at the label if a trampoline chunk can start there, else null.
    private ValType[] spillableStack(long label) {
        Frame<BasicValue> frame = labelFrames.get(label);
        if (frame == null || frame.getStackSize() > MAX_SPILL) {
            return null;
        }
        ValType[] stack = new ValType[frame.getStackSize()];
        for (int i = 0; i < stack.length; i++) {
            BasicValue value = frame.getStack(i);
            Type valueType = value == null ? null : value.getType();
            if (valueType == null) {
                return null;
            }
            switch (valueType.getSort()) {
                case Type.INT:
                    stack[i] = ValType.I32;
                    break;
                case Type.LONG:
                    stack[i] = ValType.I64;
                    break;
                case Type.FLOAT:
                    stack[i] = ValType.F32;
                    break;
                case Type.DOUBLE:
                    stack[i] = ValType.F64;
                    break;
                default:
                    return null;
            }
        }
        return stack;
    }

    private static int chunkOf(int[] starts, int pos) {
        int i = Arrays.binarySearch(starts, pos);
        return i >= 0 ? i : -i - 2;
    }

    private int labelChunk(int[] starts, long label) {
        return chunkOf(starts, labelPositions.get(label));
    }

    private List<CompilerInstruction> chunkInstructions(int[] starts, int chunk) {
        int end = chunk + 1 < starts.length ? starts[chunk + 1] : instructions.size();
        return instructions.subList(starts[chunk], end);
    }

    private void emitDirect(Plan plan, ClassVisitor classWriter, InstructionAdapter asm) {
        int[] starts = plan.starts;
        var chunkType = directChunkType();
        emitLocalsDefaultInit(ctx, type, body, asm);
        emitDirectChunk(plan, starts, 0, chunkType, asm);
        for (int k = 1; k < starts.length; k++) {
            int chunk = k;
            emitFunction(
                    classWriter,
                    chunkName(chunk),
                    chunkType,
                    true,
                    chunkAsm -> emitDirectChunk(plan, starts, chunk, chunkType, chunkAsm));
        }
    }

    private void emitDirectChunk(
            Plan plan, int[] starts, int chunk, MethodType chunkType, InstructionAdapter asm) {
        var profilePlan = plan.profilePlan;
        int countersSlot =
                profilePlan != null
                        ? ctx.trySaveBaseSlot() + profilePlan.cfg.maxTrySaveSlots + 40
                        : -1;
        if (profilePlan != null) {
            ProfileInstrumenter.emitLoadCountersLocal(
                    asm, plan.mainInternalClassName, countersSlot);
        }
        if (profilePlan != null && chunk == 0) {
            ProfileInstrumenter.emitCounterIncrement(
                    asm, countersSlot, profilePlan.entryCounterSlot);
        }
        int startIdx = starts[chunk];
        int endIdx = chunk + 1 < starts.length ? starts[chunk + 1] : instructions.size();
        Map<Long, Label> stubs = new HashMap<>();
        Set<Long> stubsEmitted = new HashSet<>();
        for (int idx = startIdx; idx < endIdx; idx++) {
            var ins = instructions.get(idx);
            if (profilePlan != null) {
                int b = profilePlan.cfg.instructionBlock[idx];
                if (b >= 0 && idx == profilePlan.cfg.blocks[b].startIdx) {
                    if (ins.opcode() == CompilerOpCode.LABEL) {
                        emitInstruction(ctx, labels, visitedTargets, ins, asm);
                        ProfileInstrumenter.emitCounterIncrement(
                                asm, countersSlot, profilePlan.blockSlot(b));
                        continue;
                    }
                    ProfileInstrumenter.emitCounterIncrement(
                            asm, countersSlot, profilePlan.blockSlot(b));
                }
                if (b >= 0 && profilePlan.cfg.blocks[b].successors.length > 1) {
                    if (ins.opcode() == CompilerOpCode.IFEQ
                            || ins.opcode() == CompilerOpCode.IFNE) {
                        emitDirectProfileBranch(profilePlan, b, idx, ins, countersSlot, asm);
                        continue;
                    }
                }
            }
            if (ins.opcode() == CompilerOpCode.SWITCH
                    && (ins.operands().anyMatch(target -> labelChunk(starts, target) != chunk)
                            || (plan.options != null
                                    && plan.options.sparseSwitchLowering()
                                    && SparseSwitchEmitter.shouldLower(ins))
                            || (profilePlan != null
                                    && profilePlan.cfg.instructionBlock[idx] >= 0
                                    && profilePlan
                                                    .cfg
                                                    .blocks[profilePlan.cfg.instructionBlock[idx]]
                                                    .successors
                                                    .length
                                            > 1))) {
                emitDirectSwitch(
                        plan,
                        starts,
                        chunk,
                        idx,
                        ins,
                        chunkType,
                        countersSlot,
                        stubs,
                        stubsEmitted,
                        asm);
            } else {
                emitInstruction(ctx, labels, visitedTargets, ins, asm);
            }
        }
        if (chunk + 1 < starts.length) {
            if (profilePlan != null) {
                int lastBlock = profilePlan.cfg.instructionBlock[endIdx - 1];
                int nextBlock = profilePlan.cfg.instructionBlock[endIdx];
                if (lastBlock >= 0 && nextBlock >= 0 && lastBlock != nextBlock) {
                    ProfileInstrumenter.emitCounterIncrement(
                            asm, countersSlot, profilePlan.edgeSlot(lastBlock, nextBlock));
                }
            }
            emitDirectChunkCall(chunk + 1, chunkType, asm);
        }
    }

    private void emitDirectProfileBranch(
            ProfileInstrumenter.FunctionPlan profilePlan,
            int blockId,
            int insIdx,
            CompilerInstruction ins,
            int countersSlot,
            InstructionAdapter asm) {
        var blk = profilePlan.cfg.blocks[blockId];
        Integer targetBlk = profilePlan.cfg.labelBlock.get(ins.operand(0));
        int takenSlot = targetBlk != null ? profilePlan.edgeSlot(blockId, targetBlk) : -1;
        int fallSlot =
                (insIdx == blk.endIdx - 1 && blockId + 1 < profilePlan.cfg.blocks.length)
                        ? profilePlan.edgeSlot(blockId, blockId + 1)
                        : -1;
        Label taken = new Label();
        if (ins.opcode() == CompilerOpCode.IFEQ) {
            asm.ifeq(taken);
        } else {
            asm.ifne(taken);
        }
        ProfileInstrumenter.emitCounterIncrement(asm, countersSlot, fallSlot);
        Label after = new Label();
        asm.goTo(after);
        asm.mark(taken);
        ProfileInstrumenter.emitCounterIncrement(asm, countersSlot, takenSlot);
        if (visitedTargets.contains(ins.operand(0))) {
            emitInvokeStatic(asm, CHECK_INTERRUPTION);
        }
        asm.goTo(labels.get(ins.operand(0)));
        asm.mark(after);
    }

    // Targets in other chunks jump to a stub that calls the chunk after the target label.
    private void emitDirectSwitch(
            Plan plan,
            int[] starts,
            int chunk,
            int insIdx,
            CompilerInstruction ins,
            MethodType chunkType,
            int countersSlot,
            Map<Long, Label> stubs,
            Set<Long> stubsEmitted,
            InstructionAdapter asm) {
        if (ins.operands().anyMatch(visitedTargets::contains)) {
            emitInvokeStatic(asm, CHECK_INTERRUPTION);
        }
        var profilePlan = plan.profilePlan;
        int blockId = profilePlan != null ? profilePlan.cfg.instructionBlock[insIdx] : -1;
        if (profilePlan == null
                && plan.options != null
                && plan.options.sparseSwitchLowering()
                && SparseSwitchEmitter.shouldLower(ins)) {
            java.util.function.LongFunction<Label> resolver =
                    t -> directSwitchLabel(starts, chunk, t, null, -1, stubs);
            Map<Long, Long> targetCounts = null;
            if (plan.funcProfile != null && plan.cfg != null) {
                int swBlock = plan.cfg.instructionBlock[insIdx];
                if (swBlock >= 0) {
                    targetCounts = new java.util.LinkedHashMap<>();
                    for (int k = 0; k < ins.operandCount(); k++) {
                        long lblId = ins.operand(k);
                        Integer tb = plan.cfg.labelBlock.get(lblId);
                        if (tb != null) {
                            targetCounts.put(lblId, plan.funcProfile.edgeCount(swBlock, tb));
                        }
                    }
                }
            }
            SparseSwitchEmitter.emit(ins, targetCounts, resolver, asm);
        } else {
            int n = ins.operandCount() - 1;
            Label[] table = new Label[n];
            for (int i = 0; i < n; i++) {
                table[i] =
                        directSwitchLabel(
                                starts, chunk, ins.operand(i), profilePlan, blockId, stubs);
            }
            Label defaultLabel =
                    directSwitchLabel(starts, chunk, ins.operand(n), profilePlan, blockId, stubs);
            asm.tableswitch(0, n - 1, defaultLabel, table);
        }

        for (long target : ins.operands().distinct().toArray()) {
            int targetChunk = labelChunk(starts, target);
            int edgeSlot = -1;
            if (profilePlan != null && blockId >= 0) {
                Integer targetBlk = profilePlan.cfg.labelBlock.get(target);
                if (targetBlk != null) {
                    edgeSlot = profilePlan.edgeSlot(blockId, targetBlk);
                }
            }
            if ((targetChunk != chunk || edgeSlot >= 0) && stubsEmitted.add(target)) {
                asm.mark(stubs.get(target));
                if (edgeSlot >= 0) {
                    ProfileInstrumenter.emitCounterIncrement(asm, countersSlot, edgeSlot);
                }
                if (targetChunk != chunk) {
                    emitDirectChunkCall(targetChunk + 1, chunkType, asm);
                } else {
                    asm.goTo(labels.get(target));
                }
            }
        }
    }

    private Label directSwitchLabel(
            int[] starts,
            int chunk,
            long target,
            ProfileInstrumenter.FunctionPlan profilePlan,
            int blockId,
            Map<Long, Label> stubs) {
        boolean needsCounter = false;
        if (profilePlan != null && blockId >= 0) {
            Integer targetBlk = profilePlan.cfg.labelBlock.get(target);
            needsCounter = targetBlk != null && profilePlan.edgeSlot(blockId, targetBlk) >= 0;
        }
        if (labelChunk(starts, target) == chunk && !needsCounter) {
            return labels.get(target);
        }
        return stubs.computeIfAbsent(target, t -> new Label());
    }

    // (params..., Memory, Instance, locals...)
    private MethodType directChunkType() {
        var params = new ArrayList<Class<?>>(List.of(jvmParameterTypes(type)));
        params.add(Memory.class);
        params.add(Instance.class);
        params.addAll(List.of(jvmTypes(body.localTypes())));
        return methodType(jvmReturnType(type), params.toArray(new Class<?>[0]));
    }

    private void emitDirectChunkCall(int chunk, MethodType chunkType, InstructionAdapter asm) {
        int paramCount = type.params().size();
        for (int i = 0; i < paramCount; i++) {
            emitLoadValue(asm, ctx.localSlotIndex(i), localType(type, body, i));
        }
        asm.load(ctx.memorySlot(), OBJECT_TYPE);
        asm.load(ctx.instanceSlot(), OBJECT_TYPE);
        for (int i = paramCount; i < totalLocals; i++) {
            emitLoadValue(asm, ctx.localSlotIndex(i), localType(type, body, i));
        }
        asm.invokestatic(chunkClass, chunkName(chunk), chunkType.toMethodDescriptorString(), false);
        asm.areturn(returnType);
    }

    // Ends in the function's name, so extractFuncId still finds the function.
    private String chunkName(int chunk) {
        return "chunk" + chunk + "_" + funcName;
    }

    private void emitTrampoline(
            Plan plan, ClassVisitor classWriter, Context entryCtx, InstructionAdapter asm) {
        int chunks = plan.starts.length;
        int maxSpill = 0;
        for (ValType[] stack : plan.entryStacks) {
            maxSpill = Math.max(maxSpill, stack.length);
        }
        var chunkType = methodType(jvmReturnType(type), long[].class, Memory.class, Instance.class);

        // slots from trySaveBaseSlot() on are free
        int frame = entryCtx.trySaveBaseSlot() + 8;
        if (plan.profilePlan != null) {
            int countersSlot =
                    entryCtx.trySaveBaseSlot() + plan.profilePlan.cfg.maxTrySaveSlots + 40;
            ProfileInstrumenter.emitLoadCountersLocal(
                    asm, plan.mainInternalClassName, countersSlot);
            ProfileInstrumenter.emitCounterIncrement(
                    asm, countersSlot, plan.profilePlan.entryCounterSlot);
        }
        asm.iconst(spillBase + maxSpill);
        asm.newarray(LONG_TYPE);
        asm.store(frame, LONG_ARRAY_TYPE);
        for (int i = 0; i < type.params().size(); i++) {
            emitLocalToFrame(asm, frame, i, entryCtx.localSlotIndex(i));
        }

        Label loop = new Label();
        Label invalidPc = new Label();
        Label[] cases = new Label[chunks];
        for (int k = 0; k < chunks; k++) {
            cases[k] = new Label();
        }
        asm.mark(loop);
        emitInvokeStatic(asm, CHECK_INTERRUPTION);
        asm.load(frame, LONG_ARRAY_TYPE);
        asm.iconst(pcIndex);
        asm.aload(LONG_TYPE);
        asm.visitInsn(Opcodes.L2I);
        asm.tableswitch(0, chunks - 1, invalidPc, cases);
        for (int k = 0; k < chunks; k++) {
            asm.mark(cases[k]);
            asm.load(frame, LONG_ARRAY_TYPE);
            asm.load(entryCtx.memorySlot(), OBJECT_TYPE);
            asm.load(entryCtx.instanceSlot(), OBJECT_TYPE);
            asm.invokestatic(chunkClass, chunkName(k), chunkType.toMethodDescriptorString(), false);
            asm.load(frame, LONG_ARRAY_TYPE);
            asm.iconst(pcIndex);
            asm.aload(LONG_TYPE);
            asm.visitInsn(Opcodes.L2I);
            asm.iconst(PC_DONE);
            Label next = new Label();
            asm.ificmpne(next);
            asm.areturn(returnType);
            asm.mark(next);
            if (returnType.getSize() == 2) {
                asm.pop2();
            } else if (returnType.getSize() == 1) {
                asm.pop();
            }
            asm.goTo(loop);
        }
        asm.mark(invalidPc);
        emitDefaultReturn(entryCtx, asm);

        for (int k = 0; k < chunks; k++) {
            int chunk = k;
            emitFunction(
                    classWriter,
                    chunkName(chunk),
                    chunkType,
                    true,
                    chunkAsm -> emitTrampolineChunk(plan, chunk, chunkAsm));
        }
    }

    private void emitTrampolineChunk(Plan plan, int chunk, InstructionAdapter asm) {
        var slice = chunkInstructions(plan.starts, chunk);
        var profilePlan = plan.profilePlan;
        int countersSlot =
                profilePlan != null
                        ? ctx.trySaveBaseSlot() + profilePlan.cfg.maxTrySaveSlots + 40
                        : -1;
        asm.load(0, LONG_ARRAY_TYPE);
        asm.iconst(pcIndex);
        asm.lconst(PC_DONE);
        asm.astore(LONG_TYPE);

        // a write may be on one path only, so written locals are loaded too
        boolean[] touched = localsUsed(slice, true);
        boolean[] written = localsUsed(slice, false);
        for (int i = 0; i < totalLocals; i++) {
            if (touched[i]) {
                var localType = localType(type, body, i);
                emitLoadAbiValue(asm, localType, () -> asm.load(0, LONG_ARRAY_TYPE), frameIndex[i]);
                emitStoreValue(asm, ctx.localSlotIndex(i), localType);
            }
        }
        if (profilePlan != null) {
            ProfileInstrumenter.emitLoadCountersLocal(
                    asm, plan.mainInternalClassName, countersSlot);
        }
        ValType[] stack = plan.entryStacks[chunk];
        for (int i = 0; i < stack.length; i++) {
            asm.load(0, LONG_ARRAY_TYPE);
            asm.iconst(spillBase + i);
            asm.aload(LONG_TYPE);
            emitLongToJvm(asm, stack[i]);
        }

        Label exit = new Label();
        Map<Integer, Label> stubs = new TreeMap<>();
        int startIdx = plan.starts[chunk];
        int endIdx = chunk + 1 < plan.starts.length ? plan.starts[chunk + 1] : instructions.size();
        for (int idx = startIdx; idx < endIdx; idx++) {
            var ins = instructions.get(idx);
            if (profilePlan != null) {
                int b = profilePlan.cfg.instructionBlock[idx];
                if (b >= 0 && idx == profilePlan.cfg.blocks[b].startIdx) {
                    if (ins.opcode() == CompilerOpCode.LABEL) {
                        emitInstruction(ctx, labels, visitedTargets, ins, asm);
                        ProfileInstrumenter.emitCounterIncrement(
                                asm, countersSlot, profilePlan.blockSlot(b));
                        continue;
                    }
                    ProfileInstrumenter.emitCounterIncrement(
                            asm, countersSlot, profilePlan.blockSlot(b));
                }
            }
            emitTrampolineInstruction(plan, chunk, idx, ins, countersSlot, exit, stubs, asm);
        }
        int nextChunk = chunk + 1 < plan.starts.length ? chunk + 1 : PC_DONE;
        if (profilePlan != null && nextChunk != PC_DONE) {
            int lastBlk = profilePlan.cfg.instructionBlock[endIdx - 1];
            int nextBlk = profilePlan.cfg.instructionBlock[endIdx];
            if (lastBlk >= 0 && nextBlk >= 0 && lastBlk != nextBlk) {
                ProfileInstrumenter.emitCounterIncrement(
                        asm, countersSlot, profilePlan.edgeSlot(lastBlk, nextBlk));
            }
        }
        emitTransition(plan, nextChunk, exit, asm);
        for (var stub : stubs.entrySet()) {
            asm.mark(stub.getValue());
            emitTransition(plan, stub.getKey(), exit, asm);
        }

        asm.mark(exit);
        for (int i = 0; i < totalLocals; i++) {
            if (written[i]) {
                emitLocalToFrame(asm, 0, i, ctx.localSlotIndex(i));
            }
        }
        asm.load(0, LONG_ARRAY_TYPE);
        asm.iconst(pcIndex);
        asm.load(ctx.trySaveBaseSlot() + 8, INT_TYPE);
        asm.visitInsn(Opcodes.I2L);
        asm.astore(LONG_TYPE);
        emitDefaultReturn(ctx, asm);
    }

    // [] -> [], local i from its JVM slot into the frame in frameSlot
    private void emitLocalToFrame(InstructionAdapter asm, int frameSlot, int i, int slot) {
        asm.load(frameSlot, LONG_ARRAY_TYPE);
        emitStoreAbiValue(asm, localType(type, body, i), slot, frameIndex[i]);
        asm.pop();
    }

    // Like emitInstruction, but a branch to another chunk becomes a transition.
    private void emitTrampolineInstruction(
            Plan plan,
            int chunk,
            int insIdx,
            CompilerInstruction ins,
            int countersSlot,
            Label exit,
            Map<Integer, Label> stubs,
            InstructionAdapter asm) {
        int[] starts = plan.starts;
        var profilePlan = plan.profilePlan;
        int blockId = profilePlan != null ? profilePlan.cfg.instructionBlock[insIdx] : -1;
        switch (ins.opcode()) {
            case GOTO:
            case IFEQ:
            case IFNE:
                {
                    int target = labelChunk(starts, ins.operand(0));
                    boolean multiSucc =
                            profilePlan != null
                                    && blockId >= 0
                                    && profilePlan.cfg.blocks[blockId].successors.length > 1;
                    if (target == chunk && (!multiSucc || ins.opcode() == CompilerOpCode.GOTO)) {
                        break;
                    }
                    if (target == chunk) {
                        // In-chunk multi-successor conditional branch with profiling enabled.
                        Integer targetBlk = profilePlan.cfg.labelBlock.get(ins.operand(0));
                        int takenSlot =
                                targetBlk != null ? profilePlan.edgeSlot(blockId, targetBlk) : -1;
                        int fallSlot =
                                (insIdx == profilePlan.cfg.blocks[blockId].endIdx - 1
                                                && blockId + 1 < profilePlan.cfg.blocks.length)
                                        ? profilePlan.edgeSlot(blockId, blockId + 1)
                                        : -1;
                        Label taken = new Label();
                        if (ins.opcode() == CompilerOpCode.IFEQ) {
                            asm.ifeq(taken);
                        } else {
                            asm.ifne(taken);
                        }
                        ProfileInstrumenter.emitCounterIncrement(asm, countersSlot, fallSlot);
                        Label after = new Label();
                        asm.goTo(after);
                        asm.mark(taken);
                        ProfileInstrumenter.emitCounterIncrement(asm, countersSlot, takenSlot);
                        if (visitedTargets.contains(ins.operand(0))) {
                            emitInvokeStatic(asm, CHECK_INTERRUPTION);
                        }
                        asm.goTo(labels.get(ins.operand(0)));
                        asm.mark(after);
                        return;
                    }
                    Label notTaken = new Label();
                    if (ins.opcode() == CompilerOpCode.IFEQ) {
                        asm.ifne(notTaken);
                    } else if (ins.opcode() == CompilerOpCode.IFNE) {
                        asm.ifeq(notTaken);
                    }
                    if (profilePlan != null && blockId >= 0) {
                        Integer targetBlk = profilePlan.cfg.labelBlock.get(ins.operand(0));
                        if (targetBlk != null) {
                            ProfileInstrumenter.emitCounterIncrement(
                                    asm, countersSlot, profilePlan.edgeSlot(blockId, targetBlk));
                        }
                    }
                    emitTransition(plan, target, exit, asm);
                    if (ins.opcode() != CompilerOpCode.GOTO) {
                        asm.mark(notTaken);
                        if (profilePlan != null && blockId >= 0) {
                            int fallSlot =
                                    (insIdx == profilePlan.cfg.blocks[blockId].endIdx - 1
                                                    && blockId + 1 < profilePlan.cfg.blocks.length)
                                            ? profilePlan.edgeSlot(blockId, blockId + 1)
                                            : -1;
                            ProfileInstrumenter.emitCounterIncrement(asm, countersSlot, fallSlot);
                        }
                    }
                    return;
                }
            case SWITCH:
                {
                    boolean multiSucc =
                            profilePlan != null
                                    && blockId >= 0
                                    && profilePlan.cfg.blocks[blockId].successors.length > 1;
                    if (ins.operands().allMatch(target -> labelChunk(starts, target) == chunk)
                            && !multiSucc) {
                        break;
                    }
                    if (ins.operands().anyMatch(visitedTargets::contains)) {
                        emitInvokeStatic(asm, CHECK_INTERRUPTION);
                    }
                    Map<Long, Label> inChunkCounterStubs = multiSucc ? new HashMap<>() : Map.of();
                    int n = ins.operandCount() - 1;
                    Label[] table = new Label[n];
                    for (int i = 0; i < n; i++) {
                        table[i] =
                                trampolineSwitchLabelWithProfile(
                                        starts,
                                        chunk,
                                        ins.operand(i),
                                        profilePlan,
                                        blockId,
                                        stubs,
                                        inChunkCounterStubs);
                    }
                    Label defaultLabel =
                            trampolineSwitchLabelWithProfile(
                                    starts,
                                    chunk,
                                    ins.operand(n),
                                    profilePlan,
                                    blockId,
                                    stubs,
                                    inChunkCounterStubs);
                    asm.tableswitch(0, n - 1, defaultLabel, table);
                    for (var entry : inChunkCounterStubs.entrySet()) {
                        long targetLabel = entry.getKey();
                        Integer targetBlk = profilePlan.cfg.labelBlock.get(targetLabel);
                        asm.mark(entry.getValue());
                        if (targetBlk != null) {
                            ProfileInstrumenter.emitCounterIncrement(
                                    asm, countersSlot, profilePlan.edgeSlot(blockId, targetBlk));
                        }
                        int targetChunk = labelChunk(starts, targetLabel);
                        if (targetChunk == chunk) {
                            asm.goTo(labels.get(targetLabel));
                        } else {
                            emitTransition(plan, targetChunk, exit, asm);
                        }
                    }
                    return;
                }
            default:
                break;
        }
        emitInstruction(ctx, labels, visitedTargets, ins, asm);
    }

    private Label trampolineSwitchLabelWithProfile(
            int[] starts,
            int chunk,
            long target,
            ProfileInstrumenter.FunctionPlan profilePlan,
            int blockId,
            Map<Integer, Label> stubs,
            Map<Long, Label> inChunkCounterStubs) {
        if (profilePlan != null && blockId >= 0) {
            Integer targetBlk = profilePlan.cfg.labelBlock.get(target);
            if (targetBlk != null && profilePlan.edgeSlot(blockId, targetBlk) >= 0) {
                return inChunkCounterStubs.computeIfAbsent(target, t -> new Label());
            }
        }
        return trampolineSwitchLabel(starts, chunk, target, stubs);
    }

    private Label trampolineSwitchLabel(
            int[] starts, int chunk, long target, Map<Integer, Label> stubs) {
        int targetChunk = labelChunk(starts, target);
        if (targetChunk == chunk) {
            return labels.get(target);
        }
        return stubs.computeIfAbsent(targetChunk, k -> new Label());
    }

    private void emitTransition(Plan plan, int targetChunk, Label exit, InstructionAdapter asm) {
        ValType[] stack = targetChunk == PC_DONE ? EMPTY_STACK : plan.entryStacks[targetChunk];
        int temp = ctx.trySaveBaseSlot() + 16;
        for (int i = stack.length - 1; i >= 0; i--) {
            emitJvmToLong(asm, stack[i]);
            asm.store(temp + i * 2, LONG_TYPE);
        }
        for (int i = 0; i < stack.length; i++) {
            asm.load(0, LONG_ARRAY_TYPE);
            asm.iconst(spillBase + i);
            asm.load(temp + i * 2, LONG_TYPE);
            asm.astore(LONG_TYPE);
        }
        asm.iconst(targetChunk);
        asm.store(ctx.trySaveBaseSlot() + 8, INT_TYPE);
        asm.goTo(exit);
    }
}
