package run.endive.compiler.internal;

import static org.objectweb.asm.Type.LONG_TYPE;
import static org.objectweb.asm.Type.getDescriptor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.InstructionAdapter;
import run.endive.compiler.ProfileCollector;

/**
 * Allocates {@code long[]} block/edge profile counter layouts from {@link SplitterCfg} and emits
 * low-overhead JVM bytecode instrumentation.
 */
final class ProfileInstrumenter {

    static final String COUNTERS_FIELD = "PROFILE_COUNTERS";
    static final String COUNTERS_DESC = getDescriptor(long[].class);

    static final class FunctionPlan {
        final SplitterCfg cfg;
        final int entryCounterSlot;
        final int blockCounterBase;
        final Map<Long, Integer> edgeCounterSlot; // packed (fromBlock << 32) | (toBlock & 0xffffffffL)

        FunctionPlan(
                SplitterCfg cfg,
                int entryCounterSlot,
                int blockCounterBase,
                Map<Long, Integer> edgeCounterSlot) {
            this.cfg = cfg;
            this.entryCounterSlot = entryCounterSlot;
            this.blockCounterBase = blockCounterBase;
            this.edgeCounterSlot = edgeCounterSlot;
        }

        int blockSlot(int blockId) {
            return blockCounterBase + blockId;
        }

        int edgeSlot(int fromBlock, int toBlock) {
            Integer slot = edgeCounterSlot.get(edgeKey(fromBlock, toBlock));
            return slot != null ? slot : -1;
        }

        static long edgeKey(int from, int to) {
            return (((long) from) << 32) | (to & 0xFFFFFFFFL);
        }
    }

    final int collectorId;
    final Map<Integer, FunctionPlan> functionPlans;

    private ProfileInstrumenter(int collectorId, Map<Integer, FunctionPlan> functionPlans) {
        this.collectorId = collectorId;
        this.functionPlans = functionPlans;
    }

    static ProfileInstrumenter plan(
            ProfileCollector collector,
            String moduleDigest,
            Map<Integer, SplitterCfg> candidateCfgs) {
        int nextSlot = 0;
        Map<Integer, FunctionPlan> plans = new LinkedHashMap<>();
        Map<Integer, ProfileCollector.FunctionSpec> specs = new LinkedHashMap<>();

        for (var entry : candidateCfgs.entrySet()) {
            int funcId = entry.getKey();
            var cfg = entry.getValue();
            int entrySlot = nextSlot++;
            int blockBase = nextSlot;
            int numBlocks = cfg.blocks.length;
            nextSlot += numBlocks;

            int[] blockStarts = new int[numBlocks];
            for (int b = 0; b < numBlocks; b++) {
                blockStarts[b] = cfg.blocks[b].startIdx;
            }

            List<Integer> eFrom = new ArrayList<>();
            List<Integer> eTo = new ArrayList<>();
            List<Integer> eSlots = new ArrayList<>();
            Map<Long, Integer> edgeMap = new HashMap<>();

            for (int b = 0; b < numBlocks; b++) {
                var blk = cfg.blocks[b];
                if (!blk.reachable || blk.successors.length == 0) {
                    continue;
                }
                if (blk.successors.length == 1) {
                    int s = blk.successors[0];
                    eFrom.add(b);
                    eTo.add(s);
                    eSlots.add(-1); // exact copy of source block count
                } else {
                    for (int s : blk.successors) {
                        int slot = nextSlot++;
                        eFrom.add(b);
                        eTo.add(s);
                        eSlots.add(slot);
                        edgeMap.put(FunctionPlan.edgeKey(b, s), slot);
                    }
                }
            }

            plans.put(funcId, new FunctionPlan(cfg, entrySlot, blockBase, edgeMap));
            specs.put(
                    funcId,
                    new ProfileCollector.FunctionSpec(
                            cfg.instructions.size(),
                            entrySlot,
                            blockStarts,
                            blockBase,
                            eFrom.stream().mapToInt(Integer::intValue).toArray(),
                            eTo.stream().mapToInt(Integer::intValue).toArray(),
                            eSlots.stream().mapToInt(Integer::intValue).toArray()));
        }

        collector.initializeLayout(moduleDigest, nextSlot, specs);
        return new ProfileInstrumenter(collector.collectorId(), plans);
    }

    /** Adds {@code PROFILE_COUNTERS} field and {@code <clinit>} to the main compiled class. */
    static void emitMainClassFieldAndClinit(
            ClassVisitor classWriter, String internalMainClass, int collectorId) {
        classWriter.visitField(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                COUNTERS_FIELD,
                COUNTERS_DESC,
                null,
                null);
        var clinit =
                classWriter.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        var asm = new InstructionAdapter(clinit);
        clinit.visitCode();
        asm.iconst(collectorId);
        asm.invokestatic(
                Type.getInternalName(ProfileRegistry.class),
                "getCounters",
                "(I)[J",
                false);
        asm.putstatic(internalMainClass, COUNTERS_FIELD, COUNTERS_DESC);
        asm.areturn(org.objectweb.asm.Type.VOID_TYPE);
        clinit.visitMaxs(0, 0);
        clinit.visitEnd();
    }

    static void emitLoadCountersLocal(
            InstructionAdapter asm, String mainInternalClassName, int countersSlot) {
        asm.getstatic(mainInternalClassName, COUNTERS_FIELD, COUNTERS_DESC);
        asm.store(countersSlot, org.objectweb.asm.Type.getType(long[].class));
    }

    static void emitCounterIncrement(InstructionAdapter asm, int countersSlot, int counterIndex) {
        if (counterIndex < 0) {
            return;
        }
        asm.load(countersSlot, org.objectweb.asm.Type.getType(long[].class));
        asm.iconst(counterIndex);
        asm.dup2();
        asm.aload(LONG_TYPE);
        asm.lconst(1L);
        asm.add(LONG_TYPE);
        asm.astore(LONG_TYPE);
    }

    /** Measures bytecode sizes of an instrumented function and returns {@code sizes[i]} per insn. */
    static int[] measureInstrumentedSizes(
            Context ctx, String mainInternalClassName, FunctionPlan plan) {
        var instructions = plan.cfg.instructions;
        var method =
                new org.objectweb.asm.tree.MethodNode(
                        Opcodes.ASM9,
                        Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                        "measure_prof",
                        CompilerUtil.methodTypeFor(ctx.getType()).toMethodDescriptorString(),
                        null,
                        null);
        var counter = new SplitterCfg.CodeSizeCounter(method);
        var asm = new InstructionAdapter(counter);
        int[] sizes = new int[instructions.size()];
        Compiler.emitLocalsDefaultInit(ctx, ctx.getType(), ctx.getBody(), asm);
        int countersSlot = ctx.trySaveBaseSlot() + plan.cfg.maxTrySaveSlots + 40;
        emitLoadCountersLocal(asm, mainInternalClassName, countersSlot);
        emitCounterIncrement(asm, countersSlot, plan.entryCounterSlot);

        Map<Long, Label> labels = new HashMap<>();
        for (var ins : instructions) {
            for (long target : ins.labelTargets()) {
                labels.put(target, new Label());
            }
        }
        Set<Long> visitedTargets = new HashSet<>();
        for (int i = 0; i < instructions.size(); i++) {
            var ins = instructions.get(i);
            int b = plan.cfg.instructionBlock[i];
            if (b < 0) {
                Compiler.emitInstruction(ctx, labels, visitedTargets, ins, asm);
            } else {
                var blk = plan.cfg.blocks[b];
                if (i == blk.startIdx) {
                    if (ins.opcode() == CompilerOpCode.LABEL) {
                        Compiler.emitInstruction(ctx, labels, visitedTargets, ins, asm);
                        emitCounterIncrement(asm, countersSlot, plan.blockSlot(b));
                        sizes[i] = counter.size;
                        continue;
                    }
                    emitCounterIncrement(asm, countersSlot, plan.blockSlot(b));
                }
                emitInstrumentedControlOrInstruction(
                        ctx, plan, b, i, ins, countersSlot, labels, visitedTargets, asm);
            }
            sizes[i] = counter.size;
        }
        return sizes;
    }

    /** Emits a whole instrumented function (when not split). */
    static void emitInstrumentedFunction(
            Context ctx,
            String mainInternalClassName,
            FunctionPlan plan,
            InstructionAdapter asm) {
        var instructions = plan.cfg.instructions;
        var type = ctx.getType();
        var body = ctx.getBody();
        if (CompilerUtil.hasTooManyParameters(type)) {
            int index = 0;
            for (int i = 0; i < type.params().size(); i++) {
                var param = type.params().get(i);
                Compiler.emitUnboxArgument(asm, param, index, 0, 1);
                CompilerUtil.emitStoreValue(asm, ctx.localSlotIndex(i), param);
                index += CompilerUtil.abiEntries(param);
            }
        }
        Compiler.emitLocalsDefaultInit(ctx, type, body, asm);

        int countersSlot = ctx.trySaveBaseSlot() + plan.cfg.maxTrySaveSlots + 40;
        emitLoadCountersLocal(asm, mainInternalClassName, countersSlot);
        emitCounterIncrement(asm, countersSlot, plan.entryCounterSlot);

        Map<Long, Label> labels = new HashMap<>();
        for (var ins : instructions) {
            for (long target : ins.labelTargets()) {
                labels.put(target, new Label());
            }
        }
        Set<Long> visitedTargets = new HashSet<>();

        for (int i = 0; i < instructions.size(); i++) {
            var ins = instructions.get(i);
            int b = plan.cfg.instructionBlock[i];
            // Leading TRY_CATCH_BLOCK declarations go first.
            if (b < 0) {
                Compiler.emitInstruction(ctx, labels, visitedTargets, ins, asm);
                continue;
            }
            var blk = plan.cfg.blocks[b];
            if (i == blk.startIdx) {
                if (ins.opcode() == CompilerOpCode.LABEL) {
                    Compiler.emitInstruction(ctx, labels, visitedTargets, ins, asm);
                    emitCounterIncrement(asm, countersSlot, plan.blockSlot(b));
                    continue;
                }
                emitCounterIncrement(asm, countersSlot, plan.blockSlot(b));
            }
            emitInstrumentedControlOrInstruction(
                    ctx,
                    plan,
                    b,
                    i,
                    ins,
                    countersSlot,
                    labels,
                    visitedTargets,
                    asm);
        }
    }

    private static void emitInstrumentedControlOrInstruction(
            Context ctx,
            FunctionPlan plan,
            int blockId,
            int insIdx,
            CompilerInstruction ins,
            int countersSlot,
            Map<Long, Label> labels,
            Set<Long> visitedTargets,
            InstructionAdapter asm) {
        var blk = plan.cfg.blocks[blockId];
        if (blk.successors.length > 1) {
            switch (ins.opcode()) {
                case IFEQ:
                case IFNE:
                    {
                        Integer targetBlk = plan.cfg.labelBlock.get(ins.operand(0));
                        int takenSlot =
                                targetBlk != null ? plan.edgeSlot(blockId, targetBlk) : -1;
                        int fallSlot =
                                (insIdx == blk.endIdx - 1 && blockId + 1 < plan.cfg.blocks.length)
                                        ? plan.edgeSlot(blockId, blockId + 1)
                                        : -1;
                        Label taken = new Label();
                        if (ins.opcode() == CompilerOpCode.IFEQ) {
                            asm.ifeq(taken);
                        } else {
                            asm.ifne(taken);
                        }
                        emitCounterIncrement(asm, countersSlot, fallSlot);
                        Label after = new Label();
                        asm.goTo(after);
                        asm.mark(taken);
                        emitCounterIncrement(asm, countersSlot, takenSlot);
                        if (visitedTargets.contains(ins.operand(0))) {
                            CompilerUtil.emitInvokeStatic(asm, ShadedRefs.CHECK_INTERRUPTION);
                        }
                        asm.goTo(labels.get(ins.operand(0)));
                        asm.mark(after);
                        return;
                    }
                case SWITCH:
                    {
                        if (ins.operands().anyMatch(visitedTargets::contains)) {
                            CompilerUtil.emitInvokeStatic(asm, ShadedRefs.CHECK_INTERRUPTION);
                        }
                        Map<Long, Label> targetStubs = new LinkedHashMap<>();
                        int n = ins.operandCount() - 1;
                        Label[] table = new Label[n];
                        for (int k = 0; k < n; k++) {
                            table[k] =
                                    switchCounterStub(
                                            plan, blockId, ins.operand(k), targetStubs, labels);
                        }
                        Label dflt =
                                switchCounterStub(
                                        plan, blockId, ins.operand(n), targetStubs, labels);
                        asm.tableswitch(0, n - 1, dflt, table);
                        for (var entry : targetStubs.entrySet()) {
                            long targetLabel = entry.getKey();
                            Integer targetBlk = plan.cfg.labelBlock.get(targetLabel);
                            asm.mark(entry.getValue());
                            if (targetBlk != null) {
                                emitCounterIncrement(
                                        asm, countersSlot, plan.edgeSlot(blockId, targetBlk));
                            }
                            asm.goTo(labels.get(targetLabel));
                        }
                        return;
                    }
                default:
                    break;
            }
        }
        Compiler.emitInstruction(ctx, labels, visitedTargets, ins, asm);
    }

    private static Label switchCounterStub(
            FunctionPlan plan,
            int blockId,
            long targetLabel,
            Map<Long, Label> targetStubs,
            Map<Long, Label> labels) {
        Integer targetBlk = plan.cfg.labelBlock.get(targetLabel);
        if (targetBlk == null || plan.edgeSlot(blockId, targetBlk) < 0) {
            return labels.get(targetLabel);
        }
        return targetStubs.computeIfAbsent(targetLabel, k -> new Label());
    }
}
