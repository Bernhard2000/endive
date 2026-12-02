package run.endive.compiler.internal;

import static java.lang.invoke.MethodType.methodType;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.objectweb.asm.Type.LONG_TYPE;
import static org.objectweb.asm.commons.InstructionAdapter.OBJECT_TYPE;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.InstructionAdapter;
import run.endive.runtime.Instance;
import run.endive.runtime.Memory;
import run.endive.runtime.WasmInterruptedException;

public class TrampolineDriverEmitterTest {
    private static final Class<?>[] RESULTS = {
        void.class, int.class, long.class, float.class, double.class, long[].class
    };
    private static final ThreadLocal<State> STATE = new ThreadLocal<>();

    private static final class State {
        final int[] next;
        final List<Integer> visited = new ArrayList<>();
        CountDownLatch entered;
        RuntimeException failure;

        State(int count) {
            next = new int[count];
            Arrays.fill(next, -1);
        }
    }

    // Called by real emitted chunk stubs, not by a model of the driver.
    public static long step(long[] frame, int pc, int chunk) {
        State state = STATE.get();
        if (state.entered != null) {
            state.entered.countDown();
        } else {
            state.visited.add(chunk);
        }
        if (state.failure != null) {
            throw state.failure;
        }
        frame[pc] = state.next[chunk];
        return 42;
    }

    private static final class Driver {
        final Method root;
        final int pc;
        final byte[] bytes;

        Driver(Class<?> result, int count, int capacity, int frame, int pc) throws Exception {
            this.pc = pc;
            String owner = "run/endive/compiler/internal/DriverProbe";
            var writer = CompilerUtil.newClassWriter();
            writer.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
            var type = methodType(result, long[].class, Memory.class, Instance.class);
            var names = new HashSet<String>();
            Compiler.emitFunction(
                    writer,
                    "func_0",
                    type,
                    true,
                    asm -> {
                        asm.load(0, Type.getType(long[].class));
                        asm.store(frame, Type.getType(long[].class));
                        asm.aconst(null);
                        asm.store(frame + 1, OBJECT_TYPE);
                        asm.aconst(null);
                        asm.store(frame + 2, OBJECT_TYPE);
                        new TrampolineDriverEmitter(
                                        owner,
                                        "func_0",
                                        count,
                                        pc,
                                        capacity,
                                        result,
                                        a -> defaultReturn(a, result),
                                        names::add)
                                .emit(writer, asm, frame, frame + 1, frame + 2);
                    });
            for (int k = 0; k < count; k++) {
                int chunk = k;
                Compiler.emitFunction(
                        writer,
                        "chunk" + k + "_func_0",
                        type,
                        true,
                        asm -> {
                            asm.load(0, Type.getType(long[].class));
                            asm.iconst(pc);
                            asm.iconst(chunk);
                            asm.invokestatic(
                                    Type.getInternalName(TrampolineDriverEmitterTest.class),
                                    "step",
                                    "([JII)J",
                                    false);
                            if (result == long[].class) {
                                asm.pop2();
                                asm.iconst(1);
                                asm.newarray(LONG_TYPE);
                                asm.dup();
                                asm.iconst(0);
                                asm.lconst(42);
                                asm.astore(LONG_TYPE);
                            } else if (result == void.class) {
                                asm.pop2();
                            } else if (result != long.class) {
                                asm.cast(LONG_TYPE, Type.getType(result));
                            }
                            asm.areturn(Type.getType(result));
                        });
            }
            writer.visitEnd();
            bytes = writer.toByteArray();
            // JVM verification is mandatory: bad stack merges in any result category fail here.
            root =
                    new WasmClassLoader()
                            .loadFromBytes(bytes)
                            .getMethod("func_0", long[].class, Memory.class, Instance.class);
            if (count > capacity && capacity > 0) {
                assertFalse(names.isEmpty(), "grouped path must actually emit helpers");
            }
        }

        Object run(State state, int start) throws Exception {
            STATE.set(state);
            try {
                long[] frame = new long[pc + 1];
                frame[pc] = start;
                return root.invoke(null, frame, null, null);
            } finally {
                STATE.remove();
            }
        }
    }

    private static void defaultReturn(InstructionAdapter asm, Class<?> result) {
        if (result == long[].class) {
            asm.aconst(null);
        } else if (result == int.class) {
            asm.iconst(0);
        } else if (result == long.class) {
            asm.lconst(0);
        } else if (result == float.class) {
            asm.fconst(0);
        } else if (result == double.class) {
            asm.dconst(0);
        }
        asm.areturn(Type.getType(result));
    }

    private static void assertResult(Class<?> result, Object value) {
        if (result == void.class) {
            assertNull(value);
        } else if (result == long[].class) {
            assertArrayEquals(new long[] {42}, (long[]) value);
        } else {
            assertEquals(42.0, ((Number) value).doubleValue());
        }
    }

    @Test
    public void boundariesSignaturesAndExactSizes() throws Exception {
        int capacity = TrampolineDriverEmitter.capacity(1500);
        int[] counts = {
            1,
            capacity - 1,
            capacity,
            capacity + 1,
            2 * capacity - 1,
            2 * capacity,
            2 * capacity + 1,
            300,
            660,
            808,
            4096
        };
        int[] frames = {10, 255, 256, 520};
        int[] pcs = {0, 127, 128, 32768};
        for (Class<?> result : RESULTS) {
            for (int i = 0; i < counts.length; i++) {
                int count = counts[i];
                var driver = new Driver(result, count, capacity, frames[i % 4], pcs[i % 4]);
                for (var entry : MethodCodeSizes.read(driver.bytes).entrySet()) {
                    assertTrue(entry.getValue() <= 1500, entry.toString());
                }
                State state = new State(count);
                // Completion in each group, including partial last groups.
                for (int start = 0; start < count; start += capacity) {
                    assertResult(result, driver.run(state, start));
                }
                for (int invalid : new int[] {-2, -1, count, count + capacity, Integer.MAX_VALUE}) {
                    int visits = state.visited.size();
                    Object value = driver.run(state, invalid);
                    if (result != void.class && result != long[].class) {
                        assertEquals(0.0, ((Number) value).doubleValue());
                    } else {
                        assertNull(value);
                    }
                    assertEquals(visits, state.visited.size());
                }
                if (count > capacity) {
                    state = new State(count);
                    int last = count - 1;
                    state.next[0] = last;
                    state.next[last] = 1;
                    state.next[1] = capacity - 1;
                    state.visited.clear();
                    assertResult(result, driver.run(state, 0));
                    assertEquals(List.of(0, last, 1, capacity - 1), state.visited);
                }
            }
        }
    }

    @Test
    public void minimumAndRaisedBudgetBoundEveryLevel() throws Exception {
        for (int budget : new int[] {256, 8000, 48000}) {
            int capacity = TrampolineDriverEmitter.capacity(budget);
            for (Class<?> result : RESULTS) {
                var driver = new Driver(result, 4096, capacity, 520, 32768);
                for (var entry : MethodCodeSizes.read(driver.bytes).entrySet()) {
                    assertTrue(entry.getValue() <= budget, budget + ": " + entry);
                }
                assertResult(result, driver.run(new State(4096), 4095));
            }
        }
    }

    @Test
    public void flatDriverAndExceptionsPreserveContract() throws Exception {
        for (Class<?> result : RESULTS) {
            var driver = new Driver(result, 300, 0, 256, 128);
            State state = new State(300);
            state.next[0] = 299;
            state.next[299] = 1;
            assertResult(result, driver.run(state, 0));
            assertEquals(List.of(0, 299, 1), state.visited);
            state.failure = new IllegalStateException("chunk trap");
            var thrown = assertThrows(InvocationTargetException.class, () -> driver.run(state, 0));
            assertSame(state.failure, thrown.getCause());
            assertTrue(MethodCodeSizes.read(driver.bytes).get("func_0") < 3200);
        }
    }

    @Test
    public void realThreadInterruptStopsLocalAndCrossGroupCycles() throws Exception {
        for (boolean crossGroup : new boolean[] {false, true}) {
            var driver = new Driver(long.class, 129, 8, 256, 128);
            State state = new State(129);
            int target = crossGroup ? 128 : 1;
            state.next[0] = target;
            state.next[target] = 0;
            state.entered = new CountDownLatch(1);
            var failure = new AtomicReference<Throwable>();
            Thread worker =
                    new Thread(
                            () -> {
                                try {
                                    driver.run(state, 0);
                                } catch (InvocationTargetException e) {
                                    failure.set(e.getCause());
                                } catch (Throwable e) {
                                    failure.set(e);
                                }
                            });
            worker.setDaemon(true);
            worker.start();
            try {
                assertTrue(state.entered.await(10, TimeUnit.SECONDS));
            } finally {
                worker.interrupt();
                worker.join(10000);
            }
            assertFalse(worker.isAlive());
            assertInstanceOf(WasmInterruptedException.class, failure.get());
        }
    }

    @Test
    public void invalidCapacityIsRejected() {
        for (int bad : new int[] {-2, -1, 1, 3, 6}) {
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            new TrampolineDriverEmitter(
                                    "Owner", "func_0", 16, 0, bad, void.class, a -> {}, n -> {}));
        }
    }
}
