package run.endive.compiler.internal;

import static run.endive.compiler.internal.Compiler.emitInstruction;
import static run.endive.compiler.internal.Compiler.emitLocalsDefaultInit;
import static run.endive.compiler.internal.CompilerUtil.methodTypeFor;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.InstructionAdapter;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicInterpreter;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Frame;
import run.endive.wasm.types.FunctionBody;
import run.endive.wasm.types.FunctionType;
import run.endive.wasm.types.ValType;

/**
 * Deterministic basic-block control-flow graph, JVM bytecode size profile, C2 inline-demand
 * accounting, and backward local liveness analysis over {@link CompilerInstruction}s.
 */
final class SplitterCfg {

    static final int MAX_SPILL = 8;
    // Charged per memory/global access in every non-cold block of a hot chunk. Measured C2 inline
    // costs (JDK 25, ByteBufferMemory) are 223-248 B for 16/32/64-bit accesses, 85-93 B for byte
    // accesses and 107-109 B for globals, but charging byte accesses less and charging only
    // executed blocks made i8080 9% slower (1,259 -> 1,375 ms): the flat charges also pad for
    // inline demand the model does not count (call/interruption helpers), so they stay flat.
    static final int MEMORY_INLINE_CHARGE = 230;
    static final int GLOBAL_INLINE_CHARGE = 100;
    static final ValType[] EMPTY_STACK = new ValType[0];

    static final class Block {
        final int id;
        final int startIdx;
        final int endIdx; // exclusive
        final long entryLabel; // -1 if block does not start at a LABEL
        final ValType[] entryStack; // null if unspillable
        final boolean entryEligible;
        final int bytes;
        final int memorySites;
        final int globalSites;
        final int inlineCharge;
        final boolean hasSwitch;
        final int switchDistinctTargets;
        final int switchTableEntries;
        final BitSet use;
        final BitSet def;
        final BitSet mayTouch;
        final BitSet liveIn;
        final BitSet liveOut;
        int[] successors = new int[0];
        int[] predecessors = new int[0];
        boolean reachable;
        boolean loopHeader;

        Block(
                int id,
                int startIdx,
                int endIdx,
                long entryLabel,
                ValType[] entryStack,
                boolean entryEligible,
                int bytes,
                int memorySites,
                int globalSites,
                int inlineCharge,
                boolean hasSwitch,
                int switchDistinctTargets,
                int switchTableEntries,
                int totalLocals) {
            this.id = id;
            this.startIdx = startIdx;
            this.endIdx = endIdx;
            this.entryLabel = entryLabel;
            this.entryStack = entryStack;
            this.entryEligible = entryEligible;
            this.bytes = bytes;
            this.memorySites = memorySites;
            this.globalSites = globalSites;
            this.inlineCharge = inlineCharge;
            this.hasSwitch = hasSwitch;
            this.switchDistinctTargets = switchDistinctTargets;
            this.switchTableEntries = switchTableEntries;
            this.use = new BitSet(totalLocals);
            this.def = new BitSet(totalLocals);
            this.mayTouch = new BitSet(totalLocals);
            this.liveIn = new BitSet(totalLocals);
            this.liveOut = new BitSet(totalLocals);
        }
    }

    final int funcId;
    final FunctionType type;
    final FunctionBody body;
    final List<CompilerInstruction> instructions;
    final int totalLocals;
    final int leadingTryCatchCount;
    final int maxTrySaveSlots;
    final int totalBytes;
    final int[] instructionEndSizes;
    final Map<Long, Integer> labelPositions;
    final Map<Long, Frame<BasicValue>> labelFrames;
    final Block[] blocks;
    final int[] instructionBlock; // maps instruction index -> block id (-1 for leading try_catch)
    final Map<Long, Integer> labelBlock;

    private SplitterCfg(
            int funcId,
            FunctionType type,
            FunctionBody body,
            List<CompilerInstruction> instructions,
            int totalLocals,
            int leadingTryCatchCount,
            int maxTrySaveSlots,
            int totalBytes,
            int[] instructionEndSizes,
            Map<Long, Integer> labelPositions,
            Map<Long, Frame<BasicValue>> labelFrames,
            Block[] blocks,
            int[] instructionBlock,
            Map<Long, Integer> labelBlock) {
        this.funcId = funcId;
        this.type = type;
        this.body = body;
        this.instructions = instructions;
        this.totalLocals = totalLocals;
        this.leadingTryCatchCount = leadingTryCatchCount;
        this.maxTrySaveSlots = maxTrySaveSlots;
        this.totalBytes = totalBytes;
        this.instructionEndSizes = instructionEndSizes;
        this.labelPositions = labelPositions;
        this.labelFrames = labelFrames;
        this.blocks = blocks;
        this.instructionBlock = instructionBlock;
        this.labelBlock = labelBlock;
    }

    /** Builds a {@link SplitterCfg} for {@code ctx} and {@code instructions}, or null on failure. */
    static SplitterCfg build(Context ctx, List<CompilerInstruction> instructions) {
        return build(ctx, instructions, false);
    }

    /**
     * Builds a {@link SplitterCfg} measuring sparse switches via {@link SparseSwitchEmitter} when
     * {@code sparseSwitchLowering} is true.
     */
    static SplitterCfg build(
            Context ctx, List<CompilerInstruction> instructions, boolean sparseSwitchLowering) {
        if (instructions.isEmpty()) {
            return null;
        }
        Map<Long, Label> labels = new HashMap<>();
        Map<Long, Integer> labelPositions = new HashMap<>();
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

        int n = instructions.size();
        int leadingTryCatch = 0;
        while (leadingTryCatch < n
                && instructions.get(leadingTryCatch).opcode() == CompilerOpCode.TRY_CATCH_BLOCK) {
            leadingTryCatch++;
        }
        if (leadingTryCatch >= n) {
            return null;
        }

        // Compute atomic try-catch spans [lo, hi] where no block boundary may sit in (lo, hi].
        boolean[] insideTryAtomic = new boolean[n];
        int maxTrySaveSlots = 0;
        for (int i = 0; i < n; i++) {
            var ins = instructions.get(i);
            if (ins.opcode() == CompilerOpCode.TRY_CATCH_BLOCK) {
                Integer start = labelPositions.get(ins.operand(0));
                Integer end = labelPositions.get(ins.operand(1));
                Integer handler = labelPositions.get(ins.operand(2));
                if (start == null || end == null || handler == null) {
                    return null;
                }
                int lo = Math.min(start, Math.min(end, handler));
                int hi = Math.max(start, Math.max(end, handler));
                for (int k = Math.max(leadingTryCatch + 1, lo + 1); k <= hi && k < n; k++) {
                    insideTryAtomic[k] = true;
                }
            } else if (ins.opcode() == CompilerOpCode.TRY_SAVE_STACK) {
                int base = (int) ins.operand(0);
                int belowCount = (int) ins.operand(1);
                int slots = 0;
                for (int j = 0; j < belowCount && j + 2 < ins.operandCount(); j++) {
                    slots += CompilerUtil.slotCount(ins.operand(j + 2));
                }
                maxTrySaveSlots = Math.max(maxTrySaveSlots, base + slots);
            }
        }

        // Determine basic-block start indices before measuring so non-label starts get ASM frames.
        boolean[] isStart = new boolean[n];
        isStart[leadingTryCatch] = true;
        for (var pos : labelPositions.values()) {
            if (pos >= leadingTryCatch && !insideTryAtomic[pos]) {
                isStart[pos] = true;
            }
        }
        for (int i = leadingTryCatch; i < n - 1; i++) {
            if (isTerminator(instructions.get(i).opcode()) && !insideTryAtomic[i + 1]) {
                isStart[i + 1] = true;
            }
        }
        Map<Integer, Label> startLabels = new HashMap<>();
        for (int i = leadingTryCatch + 1; i < n; i++) {
            if (isStart[i]) {
                var first = instructions.get(i);
                if (first.opcode() != CompilerOpCode.LABEL
                        || !labelPositions.containsKey(first.operand(0))) {
                    startLabels.put(i, new Label());
                }
            }
        }

        // Measure instruction sizes via a throwaway MethodNode using the exact normal emitter.
        var functionType = ctx.getType();
        var body = ctx.getBody();
        var method =
                new MethodNode(
                        Opcodes.ASM9,
                        Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                        "measure",
                        methodTypeFor(functionType).toMethodDescriptorString(),
                        null,
                        null);
        var counter = new CodeSizeCounter(method);
        var asm = new InstructionAdapter(counter);
        int[] sizes = new int[n];
        Set<Long> visitedTargets = new HashSet<>();
        emitLocalsDefaultInit(ctx, functionType, body, asm);
        for (int i = 0; i < n; i++) {
            Label startLbl = startLabels.get(i);
            if (startLbl != null) {
                asm.mark(startLbl);
            }
            var ins = instructions.get(i);
            if (sparseSwitchLowering && SparseSwitchEmitter.shouldLower(ins)) {
                if (ins.operands().anyMatch(visitedTargets::contains)) {
                    CompilerUtil.emitInvokeStatic(asm, ShadedRefs.CHECK_INTERRUPTION);
                }
                SparseSwitchEmitter.emit(ins, null, labels::get, asm);
            } else {
                emitInstruction(ctx, labels, visitedTargets, ins, asm);
            }
            sizes[i] = counter.size;
        }
        int totalSize = sizes[n - 1];

        // Analyze operand stack frames at every label and non-label block start.
        method.visitEnd();
        Frame<BasicValue>[] frames;
        try {
            var analyzer = new Analyzer<>(new BasicInterpreter());
            analyzer.setComputeLimits(400 << 20, Long.MAX_VALUE);
            frames = analyzer.analyzeAndComputeMaxs(ctx.internalClassName(), method);
        } catch (AnalyzerException | RuntimeException e) {
            return null;
        }
        Map<Long, Frame<BasicValue>> labelFrames = new HashMap<>();
        for (var entry : labels.entrySet()) {
            if (entry.getValue().info instanceof LabelNode) {
                int pos = method.instructions.indexOf((LabelNode) entry.getValue().info);
                if (pos >= 0 && pos < frames.length && frames[pos] != null) {
                    labelFrames.put(entry.getKey(), frames[pos]);
                }
            }
        }
        Map<Integer, Frame<BasicValue>> startFrames = new HashMap<>();
        for (var entry : startLabels.entrySet()) {
            if (entry.getValue().info instanceof LabelNode) {
                int pos = method.instructions.indexOf((LabelNode) entry.getValue().info);
                if (pos >= 0 && pos < frames.length && frames[pos] != null) {
                    startFrames.put(entry.getKey(), frames[pos]);
                }
            }
        }

        return buildFromAnalysis(
                ctx,
                instructions,
                sizes,
                totalSize,
                labelPositions,
                labelFrames,
                startFrames,
                leadingTryCatch,
                maxTrySaveSlots,
                isStart);
    }

    static SplitterCfg buildFromAnalysis(
            Context ctx,
            List<CompilerInstruction> instructions,
            int[] sizes,
            int totalSize,
            Map<Long, Integer> labelPositions,
            Map<Long, Frame<BasicValue>> labelFrames,
            Map<Integer, Frame<BasicValue>> startFrames,
            int leadingTryCatch,
            int maxTrySaveSlots,
            boolean[] isStart) {
        int n = instructions.size();

        // Build block index mapping.
        int[] insBlock = new int[n];
        Arrays.fill(insBlock, -1);
        List<Integer> starts = new ArrayList<>();
        for (int i = leadingTryCatch; i < n; i++) {
            if (isStart[i]) {
                starts.add(i);
            }
            insBlock[i] = starts.size() - 1;
        }

        int totalLocals = ctx.getType().params().size() + ctx.getBody().localTypes().size();
        int numBlocks = starts.size();
        Block[] blocks = new Block[numBlocks];
        Map<Long, Integer> labelBlock = new HashMap<>();
        for (var entry : labelPositions.entrySet()) {
            int pos = entry.getValue();
            if (pos >= leadingTryCatch && insBlock[pos] >= 0) {
                labelBlock.put(entry.getKey(), insBlock[pos]);
            }
        }

        for (int b = 0; b < numBlocks; b++) {
            int startIdx = starts.get(b);
            int endIdx = (b + 1 < numBlocks) ? starts.get(b + 1) : n;
            var first = instructions.get(startIdx);
            long entryLabel =
                    (first.opcode() == CompilerOpCode.LABEL
                                    && labelPositions.containsKey(first.operand(0)))
                            ? first.operand(0)
                            : -1L;
            ValType[] entryStack;
            boolean eligible;
            if (b == 0) {
                entryStack = EMPTY_STACK;
                eligible = true;
            } else if (entryLabel >= 0) {
                entryStack = spillableStack(labelFrames.get(entryLabel));
                eligible = entryStack != null;
            } else {
                entryStack = spillableStack(startFrames.get(startIdx));
                eligible = entryStack != null;
            }

            int startSize = startIdx == 0 ? 0 : sizes[startIdx - 1];
            int bytes = sizes[endIdx - 1] - startSize;
            int memSites = 0;
            int globSites = 0;
            int charge = 0;
            boolean hasSwitch = false;
            int swDistinct = 0;
            int swEntries = 0;

            for (int i = startIdx; i < endIdx; i++) {
                var ins = instructions.get(i);
                switch (ins.opcode()) {
                    case I32_LOAD:
                    case I32_LOAD8_S:
                    case I32_LOAD8_U:
                    case I32_LOAD16_S:
                    case I32_LOAD16_U:
                    case I64_LOAD:
                    case I64_LOAD8_S:
                    case I64_LOAD8_U:
                    case I64_LOAD16_S:
                    case I64_LOAD16_U:
                    case I64_LOAD32_S:
                    case I64_LOAD32_U:
                    case F32_LOAD:
                    case F64_LOAD:
                    case I32_STORE:
                    case I32_STORE8:
                    case I32_STORE16:
                    case I64_STORE:
                    case I64_STORE8:
                    case I64_STORE16:
                    case I64_STORE32:
                    case F32_STORE:
                    case F64_STORE:
                    case MEMORY_COPY:
                    case MEMORY_FILL:
                    case MEMORY_INIT:
                    case MEMORY_GROW:
                    case ATOMIC_INT_LOAD:
                    case ATOMIC_INT_LOAD_BYTE:
                    case ATOMIC_INT_LOAD_SHORT:
                    case ATOMIC_LONG_LOAD:
                    case ATOMIC_LONG_LOAD_BYTE:
                    case ATOMIC_LONG_LOAD_SHORT:
                    case ATOMIC_LONG_LOAD_INT:
                    case ATOMIC_INT_STORE:
                    case ATOMIC_INT_STORE_BYTE:
                    case ATOMIC_INT_STORE_SHORT:
                    case ATOMIC_LONG_STORE:
                    case ATOMIC_LONG_STORE_BYTE:
                    case ATOMIC_LONG_STORE_SHORT:
                    case ATOMIC_LONG_STORE_INT:
                    case ATOMIC_INT_RMW_ADD:
                    case ATOMIC_INT_RMW_SUB:
                    case ATOMIC_INT_RMW_AND:
                    case ATOMIC_INT_RMW_OR:
                    case ATOMIC_INT_RMW_XOR:
                    case ATOMIC_INT_RMW_XCHG:
                    case ATOMIC_INT_RMW_CMPXCHG:
                    case ATOMIC_INT_RMW8_ADD_U:
                    case ATOMIC_INT_RMW8_SUB_U:
                    case ATOMIC_INT_RMW8_AND_U:
                    case ATOMIC_INT_RMW8_OR_U:
                    case ATOMIC_INT_RMW8_XOR_U:
                    case ATOMIC_INT_RMW8_XCHG_U:
                    case ATOMIC_INT_RMW8_CMPXCHG_U:
                    case ATOMIC_INT_RMW16_ADD_U:
                    case ATOMIC_INT_RMW16_SUB_U:
                    case ATOMIC_INT_RMW16_AND_U:
                    case ATOMIC_INT_RMW16_OR_U:
                    case ATOMIC_INT_RMW16_XOR_U:
                    case ATOMIC_INT_RMW16_XCHG_U:
                    case ATOMIC_INT_RMW16_CMPXCHG_U:
                    case ATOMIC_LONG_RMW_ADD:
                    case ATOMIC_LONG_RMW_SUB:
                    case ATOMIC_LONG_RMW_AND:
                    case ATOMIC_LONG_RMW_OR:
                    case ATOMIC_LONG_RMW_XOR:
                    case ATOMIC_LONG_RMW_XCHG:
                    case ATOMIC_LONG_RMW_CMPXCHG:
                    case ATOMIC_LONG_RMW8_ADD_U:
                    case ATOMIC_LONG_RMW8_SUB_U:
                    case ATOMIC_LONG_RMW8_AND_U:
                    case ATOMIC_LONG_RMW8_OR_U:
                    case ATOMIC_LONG_RMW8_XOR_U:
                    case ATOMIC_LONG_RMW8_XCHG_U:
                    case ATOMIC_LONG_RMW8_CMPXCHG_U:
                    case ATOMIC_LONG_RMW16_ADD_U:
                    case ATOMIC_LONG_RMW16_SUB_U:
                    case ATOMIC_LONG_RMW16_AND_U:
                    case ATOMIC_LONG_RMW16_OR_U:
                    case ATOMIC_LONG_RMW16_XOR_U:
                    case ATOMIC_LONG_RMW16_XCHG_U:
                    case ATOMIC_LONG_RMW16_CMPXCHG_U:
                    case ATOMIC_LONG_RMW32_ADD_U:
                    case ATOMIC_LONG_RMW32_SUB_U:
                    case ATOMIC_LONG_RMW32_AND_U:
                    case ATOMIC_LONG_RMW32_OR_U:
                    case ATOMIC_LONG_RMW32_XOR_U:
                    case ATOMIC_LONG_RMW32_XCHG_U:
                    case ATOMIC_LONG_RMW32_CMPXCHG_U:
                    case MEM_ATOMIC_WAIT32:
                    case MEM_ATOMIC_WAIT64:
                    case MEM_ATOMIC_NOTIFY:
                        memSites++;
                        charge += MEMORY_INLINE_CHARGE;
                        break;
                    case V128_OP:
                        {
                            var simd = SimdOp.of(ins);
                            if (simd.kind == SimdOp.Kind.LOAD
                                    || simd.kind == SimdOp.Kind.LOAD_LANE
                                    || simd.kind == SimdOp.Kind.STORE
                                    || simd.kind == SimdOp.Kind.STORE_LANE) {
                                memSites++;
                                charge += MEMORY_INLINE_CHARGE;
                            } else if (V128Emitter.callsHelper(simd)) {
                                charge += GLOBAL_INLINE_CHARGE;
                            }
                            break;
                        }
                    case GLOBAL_GET:
                    case GLOBAL_SET:
                        globSites++;
                        charge += GLOBAL_INLINE_CHARGE;
                        break;
                    case SWITCH:
                        hasSwitch = true;
                        swEntries = ins.operandCount();
                        swDistinct = (int) ins.operands().distinct().count();
                        break;
                    default:
                        break;
                }
            }

            Block blk =
                    new Block(
                            b,
                            startIdx,
                            endIdx,
                            entryLabel,
                            entryStack,
                            eligible,
                            bytes,
                            memSites,
                            globSites,
                            charge,
                            hasSwitch,
                            swDistinct,
                            swEntries,
                            totalLocals);
            // Local use/def scan within the block.
            for (int i = startIdx; i < endIdx; i++) {
                var ins = instructions.get(i);
                switch (ins.opcode()) {
                    case LOCAL_GET:
                        {
                            int local = (int) ins.operand(0);
                            blk.mayTouch.set(local);
                            if (!blk.def.get(local)) {
                                blk.use.set(local);
                            }
                            break;
                        }
                    case LOCAL_SET:
                    case LOCAL_TEE:
                        {
                            int local = (int) ins.operand(0);
                            blk.mayTouch.set(local);
                            blk.def.set(local);
                            break;
                        }
                    default:
                        break;
                }
            }
            blocks[b] = blk;
        }

        // Compute successor and predecessor edges.
        @SuppressWarnings("unchecked")
        List<Integer>[] predLists = new List[numBlocks];
        for (int b = 0; b < numBlocks; b++) {
            predLists[b] = new ArrayList<>();
        }
        for (int b = 0; b < numBlocks; b++) {
            Block blk = blocks[b];
            List<Integer> succs = new ArrayList<>();
            boolean fallsThrough = true;
            for (int i = blk.startIdx; i < blk.endIdx; i++) {
                var ins = instructions.get(i);
                switch (ins.opcode()) {
                    case GOTO:
                        addUnique(succs, labelBlock.get(ins.operand(0)));
                        if (i == blk.endIdx - 1) {
                            fallsThrough = false;
                        }
                        break;
                    case IFEQ:
                    case IFNE:
                        addUnique(succs, labelBlock.get(ins.operand(0)));
                        break;
                    case SWITCH:
                        for (int t = 0; t < ins.operandCount(); t++) {
                            addUnique(succs, labelBlock.get(ins.operand(t)));
                        }
                        if (i == blk.endIdx - 1) {
                            fallsThrough = false;
                        }
                        break;
                    case RETURN:
                    case TRAP:
                    case THROW:
                    case THROW_REF:
                    case RETURN_CALL:
                    case RETURN_CALL_INDIRECT:
                    case RETURN_CALL_REF:
                        if (i == blk.endIdx - 1) {
                            fallsThrough = false;
                        }
                        break;
                    default:
                        break;
                }
            }
            if (fallsThrough && b + 1 < numBlocks) {
                addUnique(succs, b + 1);
            }
            blk.successors = new int[succs.size()];
            for (int i = 0; i < succs.size(); i++) {
                int s = succs.get(i);
                blk.successors[i] = s;
                predLists[s].add(b);
            }
        }
        for (int b = 0; b < numBlocks; b++) {
            List<Integer> ps = predLists[b];
            blocks[b].predecessors = new int[ps.size()];
            for (int i = 0; i < ps.size(); i++) {
                blocks[b].predecessors[i] = ps.get(i);
            }
        }

        // Reachability & loop-header detection.
        var queue = new ArrayDeque<Integer>();
        blocks[0].reachable = true;
        queue.add(0);
        while (!queue.isEmpty()) {
            int cur = queue.poll();
            for (int s : blocks[cur].successors) {
                if (s <= cur) {
                    blocks[s].loopHeader = true;
                }
                if (!blocks[s].reachable) {
                    blocks[s].reachable = true;
                    queue.add(s);
                }
            }
        }

        // Backward local liveness fixed-point over reachable blocks.
        boolean changed = true;
        BitSet temp = new BitSet(totalLocals);
        while (changed) {
            changed = false;
            for (int b = numBlocks - 1; b >= 0; b--) {
                Block blk = blocks[b];
                if (!blk.reachable) {
                    continue;
                }
                temp.clear();
                for (int s : blk.successors) {
                    if (blocks[s].reachable) {
                        temp.or(blocks[s].liveIn);
                    }
                }
                if (!temp.equals(blk.liveOut)) {
                    blk.liveOut.clear();
                    blk.liveOut.or(temp);
                }
                temp.andNot(blk.def);
                temp.or(blk.use);
                if (!temp.equals(blk.liveIn)) {
                    blk.liveIn.clear();
                    blk.liveIn.or(temp);
                    changed = true;
                }
            }
        }

        return new SplitterCfg(
                ctx.getId(),
                ctx.getType(),
                ctx.getBody(),
                instructions,
                totalLocals,
                leadingTryCatch,
                maxTrySaveSlots,
                totalSize,
                sizes,
                labelPositions,
                labelFrames,
                blocks,
                insBlock,
                labelBlock);
    }

    private static void addUnique(List<Integer> list, Integer val) {
        if (val != null && !list.contains(val)) {
            list.add(val);
        }
    }

    private static boolean isTerminator(CompilerOpCode op) {
        switch (op) {
            case GOTO:
            case IFEQ:
            case IFNE:
            case SWITCH:
            case RETURN:
            case TRAP:
            case THROW:
            case THROW_REF:
            case RETURN_CALL:
            case RETURN_CALL_INDIRECT:
            case RETURN_CALL_REF:
                return true;
            default:
                return false;
        }
    }

    static ValType[] spillableStack(Frame<BasicValue> frame) {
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

    /** Estimated JVM bytecode size counter matching upstream MethodSplitter.CodeSizeCounter. */
    static final class CodeSizeCounter extends MethodVisitor {
        int size;

        CodeSizeCounter(MethodVisitor delegate) {
            super(Opcodes.ASM9, delegate);
        }

        @Override
        public void visitInsn(int opcode) {
            size += 1;
            super.visitInsn(opcode);
        }

        @Override
        public void visitIntInsn(int opcode, int operand) {
            size += (opcode == Opcodes.SIPUSH) ? 3 : 2;
            super.visitIntInsn(opcode, operand);
        }

        @Override
        public void visitVarInsn(int opcode, int var) {
            size += (var > 255) ? 4 : 2;
            super.visitVarInsn(opcode, var);
        }

        @Override
        public void visitTypeInsn(int opcode, String type) {
            size += 3;
            super.visitTypeInsn(opcode, type);
        }

        @Override
        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            size += 3;
            super.visitFieldInsn(opcode, owner, name, descriptor);
        }

        @Override
        public void visitMethodInsn(
                int opcode, String owner, String name, String descriptor, boolean isInterface) {
            size += isInterface ? 5 : 3;
            super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
        }

        @Override
        public void visitInvokeDynamicInsn(
                String name, String descriptor, Handle bootstrapMethod, Object... args) {
            size += 5;
            super.visitInvokeDynamicInsn(name, descriptor, bootstrapMethod, args);
        }

        @Override
        public void visitJumpInsn(int opcode, Label label) {
            size += 3;
            super.visitJumpInsn(opcode, label);
        }

        @Override
        public void visitLdcInsn(Object value) {
            size += (value instanceof Long || value instanceof Double) ? 3 : 2;
            super.visitLdcInsn(value);
        }

        @Override
        public void visitIincInsn(int var, int increment) {
            size += (var > 255 || increment > 127 || increment < -128) ? 6 : 3;
            super.visitIincInsn(var, increment);
        }

        @Override
        public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) {
            size += 16 + labels.length * 4;
            super.visitTableSwitchInsn(min, max, dflt, labels);
        }

        @Override
        public void visitLookupSwitchInsn(Label dflt, int[] keys, Label[] labels) {
            size += 12 + labels.length * 8;
            super.visitLookupSwitchInsn(dflt, keys, labels);
        }

        @Override
        public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
            size += 4;
            super.visitMultiANewArrayInsn(descriptor, numDimensions);
        }
    }
}
