package run.endive.compiler.internal;

import static java.lang.invoke.MethodType.methodType;
import static org.objectweb.asm.Type.INT_TYPE;
import static org.objectweb.asm.Type.LONG_TYPE;
import static org.objectweb.asm.Type.VOID_TYPE;
import static org.objectweb.asm.Type.getType;
import static org.objectweb.asm.commons.InstructionAdapter.OBJECT_TYPE;
import static run.endive.compiler.internal.Compiler.emitFunction;
import static run.endive.compiler.internal.Compiler.emitInstruction;
import static run.endive.compiler.internal.Compiler.emitLocalDefaultInit;
import static run.endive.compiler.internal.Compiler.emitLocalsDefaultInit;
import static run.endive.compiler.internal.CompilerUtil.abiEntries;
import static run.endive.compiler.internal.CompilerUtil.emitInvokeStatic;
import static run.endive.compiler.internal.CompilerUtil.emitJvmToLong;
import static run.endive.compiler.internal.CompilerUtil.emitLoadAbiValue;
import static run.endive.compiler.internal.CompilerUtil.emitStoreAbiValue;
import static run.endive.compiler.internal.CompilerUtil.emitStoreValue;
import static run.endive.compiler.internal.CompilerUtil.jvmReturnType;
import static run.endive.compiler.internal.CompilerUtil.localType;
import static run.endive.compiler.internal.Emitters.emitDefaultReturn;
import static run.endive.compiler.internal.ShadedRefs.CHECK_INTERRUPTION;

import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.InstructionAdapter;
import org.objectweb.asm.tree.MethodNode;
import run.endive.compiler.ExecutionProfile;
import run.endive.compiler.MethodSplittingOptions;
import run.endive.runtime.Instance;
import run.endive.runtime.Memory;
import run.endive.wasm.types.FunctionBody;
import run.endive.wasm.types.FunctionType;
import run.endive.wasm.types.ValType;

/**
 * Emits PGO-partitioned trampoline and resident-hot-chunk bytecode for {@link MethodSplitter},
 * including packed PCs, compacted {@code long[]} frames, {@code void}-return register PCs,
 * exit-specific store-backs, per-entry load specialization, and sparse {@code lookupswitch}.
 */
final class PgoSplitterEmitter {

    private static final Type LONG_ARRAY_TYPE = Type.getType(long[].class);
    private static final int PC_DONE = -1;

    private final SplitterCfg cfg;
    private final PgoPartitioner.Result result;
    private final MethodSplittingOptions options;
    private final ExecutionProfile.FunctionProfile profile;
    private final Context ctx; // chunk context (forceFrameLayout=true)
    private final Context entryCtx; // func_N context (forceFrameLayout=false)
    private final FunctionType type;
    private final FunctionBody body;
    private final Type returnType;
    private final String funcName;
    private final String chunkClass;
    private final boolean hasTailCalls;
    private final boolean voidRegisterPc;
    private final boolean resident;

    private final int[] frameIndex; // compacted: -1 if local never crosses chunk boundary
    private final int pcIndex; // -1 when voidRegisterPc
    private final int spillBase;
    private final int maxSpill;
    private final int entryBits;
    private final int entryMask;

    private final Map<Long, Label> labels = new HashMap<>();
    private final Label[] blockLabels;
    private final Set<Long> visitedTargets = new HashSet<>();
    // Lazily built block-membership sets per chunk; emitChunkBlock used to rebuild one for every
    // block it emitted (O(blocks^2) per chunk, repeated by every measureAllSizes call).
    private Set<Integer>[] chunkBlockSets;

    PgoSplitterEmitter(
            SplitterCfg cfg,
            PgoPartitioner.Result result,
            MethodSplittingOptions options,
            ExecutionProfile.FunctionProfile profile,
            Context ctx,
            Context entryCtx,
            boolean resident) {
        this.cfg = cfg;
        this.result = result;
        this.options = options;
        this.profile = profile;
        this.ctx = ctx;
        this.entryCtx = entryCtx;
        this.type = cfg.type;
        this.body = cfg.body;
        this.returnType = getType(jvmReturnType(type));
        this.funcName = entryCtx.methodNameForFunc(entryCtx.getId());
        this.chunkClass =
                entryCtx.classNameForFuncGroup(entryCtx.internalClassName(), entryCtx.getId());

        boolean tail = false;
        for (var ins : cfg.instructions) {
            if (ins.opcode() == CompilerOpCode.RETURN_CALL
                    || ins.opcode() == CompilerOpCode.RETURN_CALL_INDIRECT
                    || ins.opcode() == CompilerOpCode.RETURN_CALL_REF) {
                tail = true;
                break;
            }
        }
        this.hasTailCalls = tail;
        this.voidRegisterPc = (returnType == VOID_TYPE) && !hasTailCalls;
        this.resident = resident;

        this.frameIndex = new int[cfg.totalLocals];
        Arrays.fill(this.frameIndex, -1);
        int idx = 0;
        for (int i = 0; i < cfg.totalLocals; i++) {
            if (result.frameLocals[i]) {
                frameIndex[i] = idx;
                idx += abiEntries(localType(type, body, i));
            }
        }
        this.pcIndex = voidRegisterPc ? -1 : idx;
        this.spillBase = voidRegisterPc ? idx : idx + 1;

        int maxSp = 0;
        int maxEnt = 1;
        for (var chunk : result.chunks) {
            maxEnt = Math.max(maxEnt, chunk.entries.length);
            for (int e : chunk.entries) {
                var stack = cfg.blocks[e].entryStack;
                if (stack != null) {
                    int slots = 0;
                    for (var t : stack) {
                        slots += abiEntries(t);
                    }
                    maxSp = Math.max(maxSp, slots);
                }
            }
        }
        this.maxSpill = maxSp;
        this.entryBits = maxEnt <= 1 ? 0 : 32 - Integer.numberOfLeadingZeros(maxEnt - 1);
        this.entryMask = (1 << entryBits) - 1;

        this.blockLabels = new Label[cfg.blocks.length];
        resetLabels();
    }

    private void resetLabels() {
        labels.clear();
        for (var ins : cfg.instructions) {
            for (long target : ins.labelTargets()) {
                labels.putIfAbsent(target, new Label());
            }
        }
        for (int b = 0; b < cfg.blocks.length; b++) {
            long entryLbl = cfg.blocks[b].entryLabel;
            blockLabels[b] = entryLbl >= 0 ? labels.get(entryLbl) : new Label();
        }
        visitedTargets.clear();
    }

    int packPc(int chunkId, int localEntry) {
        if (chunkId < 0 || localEntry < 0) {
            throw new IllegalStateException(
                    "Invalid packed PC: chunk=" + chunkId + " entry=" + localEntry);
        }
        return (chunkId << entryBits) | localEntry;
    }

    MethodType chunkMethodType(int chunkId) {
        Class<?> ret = voidRegisterPc ? int.class : jvmReturnType(type);
        if (result.chunks[chunkId].entries.length > 1) {
            return methodType(ret, long[].class, Memory.class, Instance.class, int.class);
        }
        return methodType(ret, long[].class, Memory.class, Instance.class);
    }

    MethodType trampolineHelperType() {
        Class<?> ret = voidRegisterPc ? int.class : jvmReturnType(type);
        return methodType(ret, long[].class, int.class, Memory.class, Instance.class);
    }

    String chunkName(int chunk) {
        return "chunk" + chunk + "_" + funcName;
    }

    String trampolineHelperName() {
        return "trampoline_" + funcName;
    }

    /** Measures exact bytecode sizes of driver/resident and every chunk; returns max hot/cold. */
    int[] measureAllSizes() {
        int[] out = new int[result.chunks.length + 2]; // [0..M-1]=chunks, [M]=func_N, [M+1]=tramp
        if (resident) {
            out[result.chunks.length] = measureMethodSize(asm -> emitResidentRoot(asm));
            out[result.chunks.length + 1] = measureMethodSize(asm -> emitResidentHelper(asm));
            for (int k = 1; k < result.chunks.length; k++) {
                int c = k;
                out[c] = measureMethodSize(asm -> emitChunk(c, asm));
            }
        } else {
            out[result.chunks.length] = measureMethodSize(asm -> emitDriver(asm));
            for (int k = 0; k < result.chunks.length; k++) {
                int c = k;
                out[c] = measureMethodSize(asm -> emitChunk(c, asm));
            }
        }
        return out;
    }

    private int measureMethodSize(java.util.function.Consumer<InstructionAdapter> bodyEmitter) {
        var mn =
                new MethodNode(
                        Opcodes.ASM9,
                        Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                        "measure_pgo",
                        "()V",
                        null,
                        null);
        var counter = new SplitterCfg.CodeSizeCounter(mn);
        var asm = new InstructionAdapter(counter);
        bodyEmitter.accept(asm);
        return counter.size;
    }

    void emit(ClassVisitor classWriter, InstructionAdapter rootAsm) {
        if (resident) {
            emitResidentRoot(rootAsm);
            emitFunction(
                    classWriter,
                    trampolineHelperName(),
                    trampolineHelperType(),
                    true,
                    this::emitResidentHelper);
            for (int k = 1; k < result.chunks.length; k++) {
                int chunkId = k;
                emitFunction(
                        classWriter,
                        chunkName(chunkId),
                        chunkMethodType(chunkId),
                        true,
                        chunkAsm -> emitChunk(chunkId, chunkAsm));
            }
        } else {
            emitDriver(rootAsm);
            for (int k = 0; k < result.chunks.length; k++) {
                int chunkId = k;
                emitFunction(
                        classWriter,
                        chunkName(chunkId),
                        chunkMethodType(chunkId),
                        true,
                        chunkAsm -> emitChunk(chunkId, chunkAsm));
            }
        }
    }

    // ==================== Driver mode (resident == false) ====================

    private void emitDriver(InstructionAdapter asm) {
        int chunks = result.chunks.length;
        int frameSlot = entryCtx.trySaveBaseSlot() + cfg.maxTrySaveSlots + 48;
        int pcSlot = frameSlot + 1;

        asm.iconst(spillBase + maxSpill);
        asm.newarray(LONG_TYPE);
        asm.store(frameSlot, LONG_ARRAY_TYPE);
        for (int i = 0; i < type.params().size(); i++) {
            if (frameIndex[i] >= 0) {
                emitLocalToFrame(asm, frameSlot, i, entryCtx.localSlotIndex(i));
            }
        }
        int initialChunk = result.blockToChunk[0];
        int initialEntry = result.blockToEntryIdx[0];
        asm.iconst(packPc(initialChunk, initialEntry));
        asm.store(pcSlot, INT_TYPE);

        Label loop = new Label();
        Label invalidPc = new Label();
        Label afterCall = new Label();
        Label[] cases = new Label[chunks];
        for (int k = 0; k < chunks; k++) {
            cases[k] = new Label();
        }

        asm.mark(loop);
        emitInvokeStatic(asm, CHECK_INTERRUPTION);
        asm.load(pcSlot, INT_TYPE);
        if (entryBits > 0) {
            asm.iconst(entryBits);
            asm.ushr(INT_TYPE);
        }
        asm.tableswitch(0, chunks - 1, invalidPc, cases);

        for (int k = 0; k < chunks; k++) {
            asm.mark(cases[k]);
            asm.load(frameSlot, LONG_ARRAY_TYPE);
            asm.load(entryCtx.memorySlot(), OBJECT_TYPE);
            asm.load(entryCtx.instanceSlot(), OBJECT_TYPE);
            if (result.chunks[k].entries.length > 1) {
                asm.load(pcSlot, INT_TYPE);
                asm.iconst(entryMask);
                asm.and(INT_TYPE);
            }
            asm.invokestatic(
                    chunkClass, chunkName(k), chunkMethodType(k).toMethodDescriptorString(), false);
            asm.goTo(afterCall);
        }

        asm.mark(afterCall);
        if (voidRegisterPc) {
            asm.dup();
            asm.store(pcSlot, INT_TYPE);
            asm.ifge(loop);
            asm.areturn(VOID_TYPE);
        } else {
            asm.load(frameSlot, LONG_ARRAY_TYPE);
            asm.iconst(pcIndex);
            asm.aload(LONG_TYPE);
            asm.visitInsn(Opcodes.L2I);
            asm.dup();
            asm.store(pcSlot, INT_TYPE);
            asm.iconst(PC_DONE);
            Label notDone = new Label();
            asm.ificmpne(notDone);
            asm.areturn(returnType);
            asm.mark(notDone);
            popReturnType(asm);
            asm.goTo(loop);
        }

        asm.mark(invalidPc);
        emitDefaultReturn(entryCtx, asm);
    }

    // ==================== Resident Hot Chunk 0 mode (resident == true) ====================

    private void emitResidentRoot(InstructionAdapter asm) {
        resetLabels();
        var chunk0 = result.chunks[0];
        emitLocalsDefaultInit(entryCtx, type, body, asm);

        int frameSlot = entryCtx.trySaveBaseSlot() + cfg.maxTrySaveSlots + 48;
        int nextPcSlot = frameSlot + 1;
        asm.aconst(null);
        asm.store(frameSlot, LONG_ARRAY_TYPE);

        // Emit TRY_CATCH_BLOCK declarations belonging to Chunk 0.
        emitTryCatchForChunk(0, asm);

        // Collect external re-entries into Chunk 0 from chunks 1..M-1.
        List<Integer> reentryEntries = new ArrayList<>();
        for (int eIdx = 0; eIdx < chunk0.entries.length; eIdx++) {
            int entryBlk = chunk0.entries[eIdx];
            if (entryBlk == 0 && !hasExternalPredFromOtherChunks(0, 0)) {
                continue;
            }
            if (hasExternalPredFromOtherChunks(entryBlk, 0)) {
                reentryEntries.add(eIdx);
            }
        }

        Label callTrampoline = new Label();
        Label sharedStoreAndCall = new Label();
        Map<Integer, Label> coldTargetStubs = new TreeMap<>();

        // When Chunk 0 holds a hot loop that does not include block 0, bounce through the
        // trampoline helper to run entry block 0's chunk first and re-enter Chunk 0.
        if (!chunkBlockSet(0).contains(0)) {
            ensureFrameAllocated(frameSlot, asm);
            asm.iconst(packPc(result.blockToChunk[0], result.blockToEntryIdx[0]));
            asm.store(nextPcSlot, INT_TYPE);
            asm.goTo(callTrampoline);
        }

        // Emit Chunk 0 body blocks directly in entryCtx.
        visitedTargets.clear();
        for (int idx = 0; idx < chunk0.blocks.length; idx++) {
            int b = chunk0.blocks[idx];
            int nextInChunk = idx + 1 < chunk0.blocks.length ? chunk0.blocks[idx + 1] : -1;
            emitChunkBlock(0, b, nextInChunk, entryCtx, frameSlot, coldTargetStubs, true, asm);
        }

        // Emit per-target cold transition stubs.
        boolean usedShared = false;
        int spillTempBase = entryCtx.trySaveBaseSlot() + cfg.maxTrySaveSlots + 16;
        for (var entry : coldTargetStubs.entrySet()) {
            int targetBlk = entry.getKey();
            asm.mark(entry.getValue());
            BitSet exitStoreSet = chunk0.exitStores.get(targetBlk);
            boolean customStores =
                    options.exitSpecificStoreBacks()
                            && exitStoreSet != null
                            && !exitStoreSet.equals(chunk0.stores);
            ValType[] stack = cfg.blocks[targetBlk].entryStack;
            boolean hasSpill = stack != null && stack.length > 0;
            if (hasSpill) {
                spillStackToTemp(stack, spillTempBase, asm);
            }
            if (hasSpill || customStores) {
                ensureFrameAllocated(frameSlot, asm);
                if (hasSpill) {
                    copyTempSpillToFrame(stack, spillTempBase, frameSlot, asm);
                }
                if (customStores) {
                    storeLocalsToFrame(exitStoreSet, frameSlot, entryCtx, asm);
                    asm.iconst(
                            packPc(
                                    result.blockToChunk[targetBlk],
                                    result.blockToEntryIdx[targetBlk]));
                    asm.store(nextPcSlot, INT_TYPE);
                    asm.goTo(callTrampoline);
                    continue;
                }
            }
            asm.iconst(packPc(result.blockToChunk[targetBlk], result.blockToEntryIdx[targetBlk]));
            asm.store(nextPcSlot, INT_TYPE);
            usedShared = true;
            asm.goTo(sharedStoreAndCall);
        }

        if (usedShared) {
            asm.mark(sharedStoreAndCall);
            ensureFrameAllocated(frameSlot, asm);
            storeLocalsToFrame(chunk0.stores, frameSlot, entryCtx, asm);
        }

        asm.mark(callTrampoline);
        asm.load(frameSlot, LONG_ARRAY_TYPE);
        asm.load(nextPcSlot, INT_TYPE);
        asm.load(entryCtx.memorySlot(), OBJECT_TYPE);
        asm.load(entryCtx.instanceSlot(), OBJECT_TYPE);
        asm.invokestatic(
                chunkClass,
                trampolineHelperName(),
                trampolineHelperType().toMethodDescriptorString(),
                false);

        if (reentryEntries.isEmpty()) {
            if (voidRegisterPc) {
                asm.pop();
                asm.areturn(VOID_TYPE);
            } else {
                asm.areturn(returnType);
            }
            return;
        }

        if (voidRegisterPc) {
            asm.dup();
            asm.store(nextPcSlot, INT_TYPE);
            Label doReentry = new Label();
            asm.ifge(doReentry);
            asm.areturn(VOID_TYPE);
            asm.mark(doReentry);
        } else {
            asm.load(frameSlot, LONG_ARRAY_TYPE);
            asm.iconst(pcIndex);
            asm.aload(LONG_TYPE);
            asm.visitInsn(Opcodes.L2I);
            asm.dup();
            asm.store(nextPcSlot, INT_TYPE);
            asm.iconst(PC_DONE);
            Label doReentry = new Label();
            asm.ificmpne(doReentry);
            asm.areturn(returnType);
            asm.mark(doReentry);
            popReturnType(asm);
        }

        // Reload Chunk 0's live-ins from frame and dispatch to the re-entry block.
        loadLocalsFromFrame(chunk0.loads, frameSlot, entryCtx, asm);
        if (reentryEntries.size() == 1) {
            int eIdx = reentryEntries.get(0);
            int entryBlk = chunk0.entries[eIdx];
            restoreEntryStack(cfg.blocks[entryBlk].entryStack, frameSlot, asm);
            asm.goTo(blockLabels[entryBlk]);
        } else {
            Label invalidReentry = new Label();
            Label[] table = new Label[chunk0.entries.length];
            Arrays.fill(table, invalidReentry);
            for (int eIdx : reentryEntries) {
                table[eIdx] = new Label();
            }
            asm.load(nextPcSlot, INT_TYPE);
            if (entryMask > 0) {
                asm.iconst(entryMask);
                asm.and(INT_TYPE);
            }
            asm.tableswitch(0, chunk0.entries.length - 1, invalidReentry, table);
            for (int eIdx : reentryEntries) {
                int entryBlk = chunk0.entries[eIdx];
                asm.mark(table[eIdx]);
                restoreEntryStack(cfg.blocks[entryBlk].entryStack, frameSlot, asm);
                asm.goTo(blockLabels[entryBlk]);
            }
            asm.mark(invalidReentry);
            emitDefaultReturn(entryCtx, asm);
        }
    }

    private void emitResidentHelper(InstructionAdapter asm) {
        // Signature: (long[] frame, int startPc, Memory, Instance) -> (int or returnType)
        int helperChunks = result.chunks.length - 1; // chunks 1..M-1
        int frameSlot = 0;
        int pcSlot = 1;
        int memSlot = 2;
        int instSlot = 3;

        Label loop = new Label();
        Label doneOrChunk0 = new Label();
        Label afterCall = new Label();
        Label[] cases = new Label[helperChunks];
        for (int k = 0; k < helperChunks; k++) {
            cases[k] = new Label();
        }

        asm.mark(loop);
        emitInvokeStatic(asm, CHECK_INTERRUPTION);
        asm.load(pcSlot, INT_TYPE);
        if (entryBits > 0) {
            asm.iconst(entryBits);
            asm.ushr(INT_TYPE);
        }
        asm.tableswitch(1, result.chunks.length - 1, doneOrChunk0, cases);

        for (int k = 1; k < result.chunks.length; k++) {
            asm.mark(cases[k - 1]);
            asm.load(frameSlot, LONG_ARRAY_TYPE);
            asm.load(memSlot, OBJECT_TYPE);
            asm.load(instSlot, OBJECT_TYPE);
            if (result.chunks[k].entries.length > 1) {
                asm.load(pcSlot, INT_TYPE);
                asm.iconst(entryMask);
                asm.and(INT_TYPE);
            }
            asm.invokestatic(
                    chunkClass, chunkName(k), chunkMethodType(k).toMethodDescriptorString(), false);
            asm.goTo(afterCall);
        }

        asm.mark(afterCall);
        if (voidRegisterPc) {
            asm.store(pcSlot, INT_TYPE);
            Label returnToRoot = new Label();
            asm.load(pcSlot, INT_TYPE);
            asm.iflt(returnToRoot);
            asm.load(pcSlot, INT_TYPE);
            if (entryBits > 0) {
                asm.iconst(entryBits);
                asm.ushr(INT_TYPE);
            }
            asm.ifgt(loop);
            asm.mark(returnToRoot);
            asm.load(pcSlot, INT_TYPE);
            asm.areturn(INT_TYPE);
        } else {
            asm.load(frameSlot, LONG_ARRAY_TYPE);
            asm.iconst(pcIndex);
            asm.aload(LONG_TYPE);
            asm.visitInsn(Opcodes.L2I);
            asm.dup();
            asm.store(pcSlot, INT_TYPE);
            asm.iconst(PC_DONE);
            Label notDone = new Label();
            asm.ificmpne(notDone);
            asm.areturn(returnType);
            asm.mark(notDone);
            asm.load(pcSlot, INT_TYPE);
            if (entryBits > 0) {
                asm.iconst(entryBits);
                asm.ushr(INT_TYPE);
            }
            Label returnToRoot = new Label();
            asm.ifeq(returnToRoot);
            popReturnType(asm);
            asm.goTo(loop);
            asm.mark(returnToRoot);
            asm.areturn(returnType);
        }

        asm.mark(doneOrChunk0);
        if (voidRegisterPc) {
            asm.load(pcSlot, INT_TYPE);
            asm.areturn(INT_TYPE);
        } else {
            emitDefaultReturn(entryCtx, asm);
        }
    }

    // ==================== Standalone Chunk Emitter ====================

    private void emitChunk(int chunkId, InstructionAdapter asm) {
        resetLabels();
        var chunk = result.chunks[chunkId];
        int frameSlot = 0;
        int nextPcSlot = ctx.trySaveBaseSlot() + cfg.maxTrySaveSlots + 48;
        int localEntrySlot = nextPcSlot + 1;

        if (chunk.entries.length > 1) {
            // Parameter 3 (slot 3) is int localEntry; copy immediately before local slots >= 3 are
            // overwritten by frame loads.
            asm.load(3, INT_TYPE);
            asm.store(localEntrySlot, INT_TYPE);
        }

        // Emit TRY_CATCH_BLOCK declarations belonging to this chunk before any labels.
        if (emitTryCatchForChunk(chunkId, asm)) {
            BitSet touched = new BitSet(cfg.totalLocals);
            for (int b : chunk.blocks) {
                touched.or(cfg.blocks[b].mayTouch);
            }
            for (int i = 0; i < cfg.totalLocals; i++) {
                if (frameIndex[i] < 0 && touched.get(i)) {
                    emitLocalDefaultInit(ctx, i, localType(type, body, i), asm);
                }
            }
        }

        // Emit loads (optionally specialized by entryChain) + entry dispatch.
        emitChunkPrologueAndEntryDispatch(chunk, frameSlot, localEntrySlot, asm);

        Label sharedExit = new Label();
        Map<Integer, Label> externalStubs = new TreeMap<>();
        visitedTargets.clear();
        for (int idx = 0; idx < chunk.blocks.length; idx++) {
            int b = chunk.blocks[idx];
            int nextInChunk = idx + 1 < chunk.blocks.length ? chunk.blocks[idx + 1] : -1;
            emitChunkBlock(chunkId, b, nextInChunk, ctx, frameSlot, externalStubs, false, asm);
        }

        // Emit external exit stubs (with optional exit-specific store-backs).
        boolean usedShared = false;
        int spillTempBase = ctx.trySaveBaseSlot() + cfg.maxTrySaveSlots + 16;
        for (var entry : externalStubs.entrySet()) {
            int targetBlk = entry.getKey();
            asm.mark(entry.getValue());
            ValType[] stack = cfg.blocks[targetBlk].entryStack;
            if (stack != null && stack.length > 0) {
                spillStackToTemp(stack, spillTempBase, asm);
                copyTempSpillToFrame(stack, spillTempBase, frameSlot, asm);
            }
            int targetChunk = result.blockToChunk[targetBlk];
            int targetEntry = result.blockToEntryIdx[targetBlk];
            int packedPc = packPc(targetChunk, targetEntry);

            BitSet exitStoreSet = chunk.exitStores.get(targetBlk);
            if (options.exitSpecificStoreBacks()
                    && exitStoreSet != null
                    && !exitStoreSet.equals(chunk.stores)) {
                storeLocalsToFrame(exitStoreSet, frameSlot, ctx, asm);
                emitChunkExitReturn(packedPc, frameSlot, asm);
            } else {
                asm.iconst(packedPc);
                asm.store(nextPcSlot, INT_TYPE);
                usedShared = true;
                asm.goTo(sharedExit);
            }
        }

        // Shared union exit epilogue.
        if (usedShared) {
            asm.mark(sharedExit);
            storeLocalsToFrame(chunk.stores, frameSlot, ctx, asm);
            if (voidRegisterPc) {
                asm.load(nextPcSlot, INT_TYPE);
                asm.areturn(INT_TYPE);
            } else {
                asm.load(frameSlot, LONG_ARRAY_TYPE);
                asm.iconst(pcIndex);
                asm.load(nextPcSlot, INT_TYPE);
                asm.visitInsn(Opcodes.I2L);
                asm.astore(LONG_TYPE);
                emitDefaultReturn(ctx, asm);
            }
        }
    }

    private void emitChunkPrologueAndEntryDispatch(
            PgoPartitioner.ChunkPlan chunk,
            int frameSlot,
            int localEntrySlot,
            InstructionAdapter asm) {
        if (chunk.entries.length <= 1) {
            loadLocalsFromFrame(chunk.loads, frameSlot, ctx, asm);
            if (chunk.entries.length == 1) {
                int entryBlk = chunk.entries[0];
                restoreEntryStack(cfg.blocks[entryBlk].entryStack, frameSlot, asm);
                if (entryBlk != chunk.blocks[0]) {
                    asm.goTo(blockLabels[entryBlk]);
                }
            }
            return;
        }

        // Multi-entry chunk: optional nested entryChain load skipping, else union loads.
        Label[] entryTargets = new Label[chunk.entries.length];
        for (int e = 0; e < chunk.entries.length; e++) {
            int entryBlk = chunk.entries[e];
            ValType[] stack = cfg.blocks[entryBlk].entryStack;
            boolean needsStackRestore = stack != null && stack.length > 0;
            if (!needsStackRestore) {
                entryTargets[e] = blockLabels[entryBlk];
            } else {
                entryTargets[e] = new Label();
            }
        }

        if (!chunk.entryChain.isEmpty()) {
            emitChainedEntryLoads(chunk, frameSlot, localEntrySlot, entryTargets, asm);
        } else {
            loadLocalsFromFrame(chunk.loads, frameSlot, ctx, asm);
            emitEntrySwitch(chunk, localEntrySlot, entryTargets, asm);
        }

        // Emit stack-restore stubs for entries that had non-empty operand stacks.
        for (int e = 0; e < chunk.entries.length; e++) {
            int entryBlk = chunk.entries[e];
            ValType[] stack = cfg.blocks[entryBlk].entryStack;
            if (stack != null && stack.length > 0) {
                asm.mark(entryTargets[e]);
                restoreEntryStack(stack, frameSlot, asm);
                asm.goTo(blockLabels[entryBlk]);
            }
        }
    }

    private void emitChainedEntryLoads(
            PgoPartitioner.ChunkPlan chunk,
            int frameSlot,
            int localEntrySlot,
            Label[] entryTargets,
            InstructionAdapter asm) {
        // entryChain is ordered largest-needed-set first; emit smallest subset first -> largest
        // subset last so every load instruction runs at most once.
        Map<Integer, Integer> blockToLocalEntry = new HashMap<>();
        for (int e = 0; e < chunk.entries.length; e++) {
            blockToLocalEntry.put(chunk.entries[e], e);
        }
        BitSet loaded = new BitSet(cfg.totalLocals);
        for (int i = chunk.entryChain.size() - 1; i >= 0; i--) {
            var spec = chunk.entryChain.get(i);
            BitSet delta = (BitSet) spec.neededLoads.clone();
            delta.andNot(loaded);
            loadLocalsFromFrame(delta, frameSlot, ctx, asm);
            loaded.or(delta);
            Integer eIdx = blockToLocalEntry.get(spec.entryBlock);
            if (eIdx != null) {
                asm.load(localEntrySlot, INT_TYPE);
                asm.iconst(eIdx);
                asm.ificmpeq(entryTargets[eIdx]);
            }
        }
        BitSet rest = (BitSet) chunk.loads.clone();
        rest.andNot(loaded);
        loadLocalsFromFrame(rest, frameSlot, ctx, asm);
        emitEntrySwitch(chunk, localEntrySlot, entryTargets, asm);
    }

    private void emitEntrySwitch(
            PgoPartitioner.ChunkPlan chunk,
            int localEntrySlot,
            Label[] entryTargets,
            InstructionAdapter asm) {
        if (chunk.entries.length == 2) {
            asm.load(localEntrySlot, INT_TYPE);
            asm.ifne(entryTargets[1]);
            asm.goTo(entryTargets[0]);
        } else {
            asm.load(localEntrySlot, INT_TYPE);
            asm.tableswitch(0, chunk.entries.length - 1, entryTargets[0], entryTargets);
        }
    }

    // ==================== Block Emission ====================

    private void emitChunkBlock(
            int chunkId,
            int blockId,
            int nextInChunk,
            Context activeCtx,
            int frameSlot,
            Map<Integer, Label> externalStubs,
            boolean isResidentChunk0,
            InstructionAdapter asm) {
        var blk = cfg.blocks[blockId];
        Set<Integer> insideBlocks = chunkBlockSet(chunkId);
        if (blk.entryLabel < 0) {
            asm.mark(blockLabels[blockId]);
        }

        for (int i = blk.startIdx; i < blk.endIdx; i++) {
            var ins = cfg.instructions.get(i);
            switch (ins.opcode()) {
                case LABEL:
                    {
                        long targetLbl = ins.operand(0);
                        Label lbl = labels.get(targetLbl);
                        if (lbl != null) {
                            asm.mark(lbl);
                            visitedTargets.add(targetLbl);
                        }
                        break;
                    }
                case GOTO:
                    {
                        long targetLbl = ins.operand(0);
                        Integer targetBlk = cfg.labelBlock.get(targetLbl);
                        if (targetBlk != null && insideBlocks.contains(targetBlk)) {
                            if (visitedTargets.contains(targetLbl)
                                    || cfg.blocks[targetBlk].loopHeader) {
                                emitInvokeStatic(asm, CHECK_INTERRUPTION);
                            }
                            if (targetBlk != nextInChunk
                                    || i != blk.endIdx - 1
                                    || targetLbl != cfg.blocks[targetBlk].entryLabel) {
                                asm.goTo(labels.get(targetLbl));
                            }
                        } else if (targetBlk != null) {
                            Label stub = externalStubs.computeIfAbsent(targetBlk, k -> new Label());
                            asm.goTo(stub);
                        }
                        break;
                    }
                case IFEQ:
                case IFNE:
                    {
                        long targetLbl = ins.operand(0);
                        Integer targetBlk = cfg.labelBlock.get(targetLbl);
                        boolean inChunk = targetBlk != null && insideBlocks.contains(targetBlk);
                        if (inChunk) {
                            if (visitedTargets.contains(targetLbl)
                                    || cfg.blocks[targetBlk].loopHeader) {
                                Label skip = new Label();
                                if (ins.opcode() == CompilerOpCode.IFEQ) {
                                    asm.ifne(skip);
                                } else {
                                    asm.ifeq(skip);
                                }
                                emitInvokeStatic(asm, CHECK_INTERRUPTION);
                                asm.goTo(labels.get(targetLbl));
                                asm.mark(skip);
                            } else {
                                if (ins.opcode() == CompilerOpCode.IFEQ) {
                                    asm.ifeq(labels.get(targetLbl));
                                } else {
                                    asm.ifne(labels.get(targetLbl));
                                }
                            }
                        } else if (targetBlk != null) {
                            Label notTaken = new Label();
                            if (ins.opcode() == CompilerOpCode.IFEQ) {
                                asm.ifne(notTaken);
                            } else {
                                asm.ifeq(notTaken);
                            }
                            Label stub = externalStubs.computeIfAbsent(targetBlk, k -> new Label());
                            asm.goTo(stub);
                            asm.mark(notTaken);
                        }
                        break;
                    }
                case SWITCH:
                    {
                        boolean hasLoopBack =
                                ins.operands()
                                        .anyMatch(
                                                t -> {
                                                    Integer tb = cfg.labelBlock.get(t);
                                                    return tb != null
                                                            && insideBlocks.contains(tb)
                                                            && (visitedTargets.contains(t)
                                                                    || cfg.blocks[tb].loopHeader);
                                                });
                        if (hasLoopBack) {
                            emitInvokeStatic(asm, CHECK_INTERRUPTION);
                        }
                        java.util.function.LongFunction<Label> resolver =
                                t -> {
                                    Integer tb = cfg.labelBlock.get(t);
                                    if (tb != null && insideBlocks.contains(tb)) {
                                        return labels.get(t);
                                    }
                                    return tb != null
                                            ? externalStubs.computeIfAbsent(tb, k -> new Label())
                                            : labels.get(t);
                                };
                        if (options.sparseSwitchLowering()
                                && SparseSwitchEmitter.shouldLower(ins)) {
                            Map<Long, Long> targetCounts = null;
                            if (profile != null) {
                                targetCounts = new LinkedHashMap<>();
                                for (int t = 0; t < ins.operandCount(); t++) {
                                    long lblId = ins.operand(t);
                                    Integer tb = cfg.labelBlock.get(lblId);
                                    if (tb != null) {
                                        targetCounts.put(lblId, profile.edgeCount(blockId, tb));
                                    }
                                }
                            }
                            SparseSwitchEmitter.emit(ins, targetCounts, resolver, asm);
                        } else {
                            int n = ins.operandCount() - 1;
                            Label[] table = new Label[n];
                            for (int k = 0; k < n; k++) {
                                table[k] = resolver.apply(ins.operand(k));
                            }
                            Label dflt = resolver.apply(ins.operand(n));
                            asm.tableswitch(0, n - 1, dflt, table);
                        }
                        break;
                    }
                case RETURN:
                    if (isResidentChunk0) {
                        emitInstruction(activeCtx, labels, visitedTargets, ins, asm);
                    } else if (voidRegisterPc) {
                        asm.iconst(PC_DONE);
                        asm.areturn(INT_TYPE);
                    } else {
                        asm.load(frameSlot, LONG_ARRAY_TYPE);
                        asm.iconst(pcIndex);
                        asm.lconst(PC_DONE);
                        asm.astore(LONG_TYPE);
                        emitInstruction(activeCtx, labels, visitedTargets, ins, asm);
                    }
                    break;
                case RETURN_CALL:
                case RETURN_CALL_INDIRECT:
                case RETURN_CALL_REF:
                    if (!isResidentChunk0) {
                        // voidRegisterPc is always false when tail calls exist.
                        asm.load(frameSlot, LONG_ARRAY_TYPE);
                        asm.iconst(pcIndex);
                        asm.lconst(PC_DONE);
                        asm.astore(LONG_TYPE);
                    }
                    emitInstruction(activeCtx, labels, visitedTargets, ins, asm);
                    break;
                default:
                    emitInstruction(activeCtx, labels, visitedTargets, ins, asm);
                    break;
            }
        }

        // If block falls through to blockId + 1:
        var lastOp = cfg.instructions.get(blk.endIdx - 1).opcode();
        if (lastOp != CompilerOpCode.GOTO
                && lastOp != CompilerOpCode.SWITCH
                && lastOp != CompilerOpCode.RETURN
                && lastOp != CompilerOpCode.TRAP
                && lastOp != CompilerOpCode.THROW
                && lastOp != CompilerOpCode.THROW_REF
                && lastOp != CompilerOpCode.RETURN_CALL
                && lastOp != CompilerOpCode.RETURN_CALL_INDIRECT
                && lastOp != CompilerOpCode.RETURN_CALL_REF
                && blockId + 1 < cfg.blocks.length) {
            int fallBlk = blockId + 1;
            if (insideBlocks.contains(fallBlk)) {
                if (fallBlk != nextInChunk) {
                    asm.goTo(blockLabels[fallBlk]);
                }
            } else {
                Label stub = externalStubs.computeIfAbsent(fallBlk, k -> new Label());
                asm.goTo(stub);
            }
        }
    }

    // ==================== Low-level Frame & Return Helpers ====================

    @SuppressWarnings("unchecked")
    private Set<Integer> chunkBlockSet(int chunkId) {
        if (chunkBlockSets == null) {
            chunkBlockSets = new Set[result.chunks.length];
        }
        Set<Integer> set = chunkBlockSets[chunkId];
        if (set == null) {
            set = new HashSet<>();
            for (int b : result.chunks[chunkId].blocks) {
                set.add(b);
            }
            chunkBlockSets[chunkId] = set;
        }
        return set;
    }

    private boolean emitTryCatchForChunk(int chunkId, InstructionAdapter asm) {
        if (cfg.leadingTryCatchCount == 0) {
            return false;
        }
        Set<Integer> insideBlocks = chunkBlockSet(chunkId);
        boolean emitted = false;
        for (int i = 0; i < cfg.leadingTryCatchCount; i++) {
            var ins = cfg.instructions.get(i);
            Integer startBlk = cfg.labelBlock.get(ins.operand(0));
            if (startBlk != null && insideBlocks.contains(startBlk)) {
                emitInstruction(ctx, labels, visitedTargets, ins, asm);
                emitted = true;
            }
        }
        return emitted;
    }

    private boolean hasExternalPredFromOtherChunks(int blockId, int ownChunkId) {
        for (int c = 0; c < result.chunks.length; c++) {
            if (c == ownChunkId) {
                continue;
            }
            Set<Integer> otherBlocks = chunkBlockSet(c);
            if (otherBlocks.contains(blockId)) {
                continue;
            }
            for (int b : result.chunks[c].blocks) {
                for (int s : cfg.blocks[b].successors) {
                    if (s == blockId) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private void ensureFrameAllocated(int frameSlot, InstructionAdapter asm) {
        Label hasFrame = new Label();
        asm.load(frameSlot, LONG_ARRAY_TYPE);
        asm.ifnonnull(hasFrame);
        asm.iconst(spillBase + maxSpill);
        asm.newarray(LONG_TYPE);
        asm.store(frameSlot, LONG_ARRAY_TYPE);
        for (int i = 0; i < type.params().size(); i++) {
            if (frameIndex[i] >= 0) {
                emitLocalToFrame(asm, frameSlot, i, entryCtx.localSlotIndex(i));
            }
        }
        asm.mark(hasFrame);
    }

    private void loadLocalsFromFrame(
            BitSet locals, int frameSlot, Context targetCtx, InstructionAdapter asm) {
        for (int i = locals.nextSetBit(0); i >= 0; i = locals.nextSetBit(i + 1)) {
            int fIdx = frameIndex[i];
            if (fIdx < 0) {
                continue;
            }
            var lt = localType(type, body, i);
            emitLoadAbiValue(asm, lt, () -> asm.load(frameSlot, LONG_ARRAY_TYPE), fIdx);
            emitStoreValue(asm, targetCtx.localSlotIndex(i), lt);
        }
    }

    private void storeLocalsToFrame(
            BitSet locals, int frameSlot, Context srcCtx, InstructionAdapter asm) {
        for (int i = locals.nextSetBit(0); i >= 0; i = locals.nextSetBit(i + 1)) {
            if (frameIndex[i] >= 0) {
                emitLocalToFrame(asm, frameSlot, i, srcCtx.localSlotIndex(i));
            }
        }
    }

    private void emitLocalToFrame(InstructionAdapter asm, int frameSlot, int i, int localSlot) {
        asm.load(frameSlot, LONG_ARRAY_TYPE);
        emitStoreAbiValue(asm, localType(type, body, i), localSlot, frameIndex[i]);
        asm.pop();
    }

    private void restoreEntryStack(ValType[] stack, int frameSlot, InstructionAdapter asm) {
        if (stack == null || stack.length == 0) {
            return;
        }
        int spillOffset = 0;
        for (ValType vt : stack) {
            emitLoadAbiValue(
                    asm, vt, () -> asm.load(frameSlot, LONG_ARRAY_TYPE), spillBase + spillOffset);
            spillOffset += abiEntries(vt);
        }
    }

    private void spillStackToTemp(ValType[] stack, int spillTempBase, InstructionAdapter asm) {
        int totalSlots = 0;
        for (ValType vt : stack) {
            totalSlots += abiEntries(vt);
        }
        int pos = totalSlots;
        for (int i = stack.length - 1; i >= 0; i--) {
            ValType vt = stack[i];
            int entries = abiEntries(vt);
            pos -= entries;
            if (vt.isV128()) {
                asm.store(spillTempBase + (pos + 1) * 2, LONG_TYPE);
                asm.store(spillTempBase + pos * 2, LONG_TYPE);
            } else {
                emitJvmToLong(asm, vt);
                asm.store(spillTempBase + pos * 2, LONG_TYPE);
            }
        }
    }

    private void copyTempSpillToFrame(
            ValType[] stack, int spillTempBase, int frameSlot, InstructionAdapter asm) {
        int pos = 0;
        for (ValType vt : stack) {
            int entries = abiEntries(vt);
            for (int w = 0; w < entries; w++) {
                asm.load(frameSlot, LONG_ARRAY_TYPE);
                asm.iconst(spillBase + pos);
                asm.load(spillTempBase + pos * 2, LONG_TYPE);
                asm.astore(LONG_TYPE);
                pos++;
            }
        }
    }

    private void emitChunkExitReturn(int packedPc, int frameSlot, InstructionAdapter asm) {
        if (voidRegisterPc) {
            asm.iconst(packedPc);
            asm.areturn(INT_TYPE);
        } else {
            asm.load(frameSlot, LONG_ARRAY_TYPE);
            asm.iconst(pcIndex);
            asm.iconst(packedPc);
            asm.visitInsn(Opcodes.I2L);
            asm.astore(LONG_TYPE);
            emitDefaultReturn(ctx, asm);
        }
    }

    private void popReturnType(InstructionAdapter asm) {
        if (returnType.getSize() == 2) {
            asm.pop2();
        } else if (returnType.getSize() == 1) {
            asm.pop();
        }
    }
}
