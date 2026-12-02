package run.endive.compiler.internal;

import static java.lang.invoke.MethodType.methodType;
import static org.objectweb.asm.Type.LONG_TYPE;
import static org.objectweb.asm.commons.InstructionAdapter.OBJECT_TYPE;
import static run.endive.compiler.internal.Compiler.emitFunction;
import static run.endive.compiler.internal.CompilerUtil.emitInvokeStatic;
import static run.endive.compiler.internal.ShadedRefs.CHECK_INTERRUPTION;

import java.lang.invoke.MethodType;
import java.util.function.Consumer;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.InstructionAdapter;
import run.endive.runtime.Instance;
import run.endive.runtime.Memory;

/** Dispatch only: the splitter owns the partition, frame allocation and chunk bodies. */
final class TrampolineDriverEmitter {
    private static final Type FRAME_TYPE = Type.getType(long[].class);
    private final String owner;
    private final String function;
    private final int chunks;
    private final int pcIndex;
    private final int capacity;
    private final MethodType signature;
    private final Type result;
    private final Consumer<InstructionAdapter> defaultReturn;
    private final Consumer<String> registerDriver;

    TrampolineDriverEmitter(
            String owner,
            String function,
            int chunks,
            int pcIndex,
            int capacity,
            Class<?> result,
            Consumer<InstructionAdapter> defaultReturn,
            Consumer<String> registerDriver) {
        if (capacity != 0 && (capacity < 2 || Integer.bitCount(capacity) != 1)) {
            throw new IllegalArgumentException(
                    "capacity must be 0 or a power of two >= 2: " + capacity);
        }
        this.owner = owner;
        this.function = function;
        this.chunks = chunks;
        this.pcIndex = pcIndex;
        this.capacity = capacity;
        this.signature = methodType(result, long[].class, Memory.class, Instance.class);
        this.result = Type.getType(result);
        this.defaultReturn = defaultReturn;
        this.registerDriver = registerDriver;
    }

    // 16 bytes per child plus 128 bytes of fixed overhead is conservative for compact helper
    // slots. Planning only: final Code attributes, including the real root prologue, decide fit.
    static int capacity(int budget) {
        return Math.max(2, Math.min(512, Integer.highestOneBit(Math.max(2, (budget - 128) / 16))));
    }

    void emit(ClassVisitor writer, InstructionAdapter asm, int frame, int memory, int instance) {
        int span = 1;
        if (capacity > 0) {
            while ((chunks + span - 1) / span > capacity) {
                span *= capacity;
            }
        }
        emitLoop(asm, 0, chunks, span, frame, memory, instance, true);
        if (span > 1) {
            emitGroups(writer, 0, chunks, span);
        }
    }

    private String groupName(int start, int span) {
        return "dispatch" + span + "_" + start + "_" + function;
    }

    private void emitGroups(ClassVisitor writer, int start, int end, int span) {
        for (int from = start; from < end; from += span) {
            int lo = from;
            int hi = Math.min(end, lo + span);
            String name = groupName(lo, span);
            registerDriver.accept(name);
            emitFunction(
                    writer,
                    name,
                    signature,
                    true,
                    asm -> emitLoop(asm, lo, hi, span / capacity, 0, 1, 2, false));
            if (span > capacity) {
                emitGroups(writer, lo, hi, span / capacity);
            }
        }
    }

    private void readPc(InstructionAdapter asm, int frame) {
        asm.load(frame, FRAME_TYPE);
        asm.iconst(pcIndex);
        asm.aload(LONG_TYPE);
        asm.visitInsn(Opcodes.L2I);
    }

    private void discard(InstructionAdapter asm) {
        if (result.getSize() == 2) {
            asm.pop2();
        } else if (result.getSize() == 1) {
            asm.pop();
        }
    }

    private void emitLoop(
            InstructionAdapter asm,
            int lo,
            int hi,
            int span,
            int frame,
            int memory,
            int instance,
            boolean root) {
        Label loop = new Label();
        Label invalid = new Label();
        Label invalidArguments = new Label();
        Label complete = new Label();
        Label done = new Label();
        int count = (hi - lo + span - 1) / span;
        Label[] cases = new Label[count];
        for (int k = 0; k < count; k++) {
            cases[k] = new Label();
        }
        asm.mark(loop);
        // Poll before every chunk, including group-local cycles that never return to a parent.
        if (span == 1) {
            emitInvokeStatic(asm, CHECK_INTERRUPTION);
        }
        if (root && span > 1) {
            // Unsigned division alone would alias negative or out-of-range PCs into a group.
            readPc(asm, frame);
            asm.iflt(invalid);
            readPc(asm, frame);
            asm.iconst(chunks);
            asm.ificmpge(invalid);
        }
        // All cases consume the same three arguments; default must discard them as well.
        asm.load(frame, FRAME_TYPE);
        asm.load(memory, OBJECT_TYPE);
        asm.load(instance, OBJECT_TYPE);
        readPc(asm, frame);
        if (span > 1) {
            asm.iconst(Integer.numberOfTrailingZeros(span));
            asm.ushr(Type.INT_TYPE);
        }
        asm.tableswitch(lo / span, lo / span + count - 1, invalidArguments, cases);
        for (int k = 0; k < count; k++) {
            asm.mark(cases[k]);
            int target = lo + k * span;
            String name = span == 1 ? "chunk" + target + "_" + function : groupName(target, span);
            asm.invokestatic(owner, name, signature.toMethodDescriptorString(), false);
            asm.goTo(complete);
        }
        asm.mark(complete);
        if (root) {
            readPc(asm, frame);
            asm.iconst(-1);
            asm.ificmpeq(done);
        } else {
            // Keep the original typed result live when leaving the range, including DONE.
            readPc(asm, frame);
            asm.iconst(lo);
            asm.ificmplt(done);
            readPc(asm, frame);
            asm.iconst(hi);
            asm.ificmpge(done);
        }
        discard(asm);
        asm.goTo(loop);
        asm.mark(done);
        asm.areturn(result);
        asm.mark(invalidArguments);
        asm.pop();
        asm.pop();
        asm.pop();
        asm.mark(invalid);
        defaultReturn.accept(asm);
    }
}
