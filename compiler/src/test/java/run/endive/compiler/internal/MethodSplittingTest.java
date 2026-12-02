package run.endive.compiler.internal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.MethodTooLargeException;
import run.endive.compiler.InterpreterFallback;
import run.endive.runtime.Instance;
import run.endive.runtime.InterpreterMachine;
import run.endive.runtime.WasmInterruptedException;
import run.endive.wasm.Parser;
import run.endive.wasm.WasmEngineException;

public class MethodSplittingTest {
    // Wide locals, real typed parameter copying, local live-outs and a backward loop crossing cuts.
    private static byte[] loopModule(int blocks) {
        return loopModule(blocks, false);
    }

    private static byte[] loopModule(int blocks, boolean recurse) {
        var module = new ByteArrayOutputStream();
        module.writeBytes(new byte[] {0, 97, 115, 109, 1, 0, 0, 0});
        section(module, 1, new byte[] {1, 0x60, 3, 0x7f, 0x7e, 0x7c, 1, 0x7e});
        section(module, 3, new byte[] {1, 0});
        section(module, 7, new byte[] {1, 3, 'r', 'u', 'n', 0, 0});
        var body = new ByteArrayOutputStream();
        body.writeBytes(new byte[] {2, 1, 0x7e}); // accumulator at local 3
        leb(body, 270);
        body.write(0x7f);
        // Save recursion depth in local 4; negative input traps from inside the split body.
        body.writeBytes(new byte[] {0x20, 0, 0x21, 4, 0x20, 1, 0x21, 3, 0x03, 0x40});
        for (int i = 0; i < blocks; i++) {
            if (i == blocks / 2) {
                body.writeBytes(new byte[] {0x20, 0, 0x41, 0, 0x48, 0x04, 0x40, 0, 0x0b});
            }
            body.writeBytes(
                    new byte[] {
                        0x02, 0x40, 0x20, 3, 0x42, 1, 0x7c, 0x21, 3, 0x20, 0, 0x41, 0, 0x48, 0x0d,
                        0, 0x0b
                    });
        }
        body.writeBytes(new byte[] {0x20, 0, 0x41, 1, 0x6b, 0x22, 0, 0x41, 0, 0x4a, 0x0d, 0, 0x0b});
        if (recurse) {
            body.writeBytes(
                    new byte[] {
                        0x20, 4, 0x41, 1, 0x4a, 0x04, 0x7e, 0x20, 4, 0x41, 1, 0x6b, 0x20, 3, 0x20,
                        2, 0x10, 0, 0x05, 0x20, 3, 0x0b, 0x0b
                    });
        } else {
            body.writeBytes(new byte[] {0x20, 3, 0x0b});
        }
        var code = new ByteArrayOutputStream();
        code.write(1);
        leb(code, body.size());
        code.writeBytes(body.toByteArray());
        section(module, 10, code.toByteArray());
        return module.toByteArray();
    }

    private static void section(ByteArrayOutputStream out, int id, byte[] bytes) {
        out.write(id);
        leb(out, bytes.length);
        out.writeBytes(bytes);
    }

    private static void leb(ByteArrayOutputStream out, int value) {
        do {
            int b = value & 127;
            value >>>= 7;
            out.write(value == 0 ? b : b | 128);
        } while (value != 0);
    }

    @Test
    public void realWasmAgreesWithInterpreterAndAllSplitMethodsFit() {
        var module = Parser.parse(loopModule(12000));
        var result =
                Compiler.builder(module)
                        .withMethodSplitting(true)
                        .withInterpreterFallback(InterpreterFallback.FAIL)
                        .withMethodPrefixer((id, m) -> "typed.wide")
                        .build()
                        .compile();
        assertTrue(result.interpretedFunctions().isEmpty());
        int chunks = 0;
        int groups = 0;
        for (var bytes : result.classBytes().values()) {
            for (var entry : MethodCodeSizes.read(bytes).entrySet()) {
                String name = entry.getKey();
                if (name.startsWith("chunk")
                        || name.startsWith("dispatch")
                        || name.equals("typed_wide_0")) {
                    assertTrue(entry.getValue() <= MethodSplitter.MAX_CHUNK_SIZE, entry.toString());
                    chunks += name.startsWith("chunk") ? 1 : 0;
                    groups += name.startsWith("dispatch") ? 1 : 0;
                }
            }
        }
        assertTrue(chunks > 1, "must exercise actual trampoline splitting");
        if (Compiler.HUGE_METHOD_LIMIT <= 1500) {
            assertTrue(groups > 0, "lowered-limit integration must exercise grouping");
        }
        var compiled =
                Instance.builder(module)
                        .withMachineFactory(
                                ((ClassLoadingCollector) result.collector()).machineFactory())
                        .build();
        var interpreted =
                Instance.builder(module).withMachineFactory(InterpreterMachine::new).build();
        for (int repetitions : new int[] {1, 2}) {
            long[] args = {repetitions, 0x123456789L, Double.doubleToRawLongBits(3.25)};
            assertArrayEquals(
                    interpreted.export("run").apply(args), compiled.export("run").apply(args));
            assertArrayEquals(
                    new long[] {0x123456789L + 12000L * repetitions},
                    compiled.export("run").apply(args));
        }
    }

    @Test
    public void helperAndRootFailuresUseTheirOriginalOwnerAndFallbackPolicy() {
        for (boolean helper : new boolean[] {false, true}) {
            for (InterpreterFallback policy : InterpreterFallback.values()) {
                var module = Parser.parse(loopModule(4000));
                var attempts = new AtomicInteger();
                var compiler =
                        Compiler.builder(module)
                                .withMethodSplitting(true)
                                .withMethodPrefixer((id, m) -> "arbitrary.prefix")
                                .withInterpreterFallback(policy)
                                .withClassCollectorFactory(
                                        () -> throwingCollector(helper, attempts))
                                .build();
                // Force grouping in this small ownership fixture; exact fit/retry is tested above.
                if (helper) {
                    forceGroups(compiler);
                }
                var errors = new ByteArrayOutputStream();
                PrintStream previous = System.err;
                CompilerResult result = null;
                try (var capture = new PrintStream(errors, true, StandardCharsets.UTF_8)) {
                    System.setErr(capture);
                    if (policy == InterpreterFallback.FAIL) {
                        var e = assertThrows(WasmEngineException.class, compiler::compile);
                        assertTrue(e.getMessage().contains("WASM function index: 0"));
                    } else {
                        result = compiler.compile();
                        assertEquals(Set.of(0), result.interpretedFunctions());
                    }
                } finally {
                    System.setErr(previous);
                }
                assertTrue(attempts.get() > 0);
                assertTrue(attempts.get() <= 10, "regrouping must terminate");
                assertEquals(
                        policy == InterpreterFallback.WARN,
                        errors.toString(StandardCharsets.UTF_8).contains("Warning:"));
                if (result != null) {
                    assertFalse(
                            result.classBytes().values().stream()
                                    .flatMap(b -> MethodCodeSizes.read(b).keySet().stream())
                                    .anyMatch(
                                            n -> n.startsWith("chunk") || n.startsWith("dispatch")),
                            "failed-attempt helpers must not survive fallback");
                }
            }
        }
    }

    @Test
    public void groupedWasmRecursionTrapsAndThreadInterruption() throws Exception {
        var module = Parser.parse(loopModule(800, true));
        var compiler =
                Compiler.builder(module)
                        .withMethodSplitting(true)
                        .withInterpreterFallback(InterpreterFallback.FAIL)
                        .build();
        forceGroups(compiler);
        var result = compiler.compile();
        assertTrue(result.interpretedFunctions().isEmpty());
        var compiled =
                Instance.builder(module)
                        .withMachineFactory(
                                ((ClassLoadingCollector) result.collector()).machineFactory())
                        .build()
                        .export("run");
        var interpreted =
                Instance.builder(module)
                        .withMachineFactory(InterpreterMachine::new)
                        .build()
                        .export("run");
        assertArrayEquals(interpreted.apply(3, 37, 0), compiled.apply(3, 37, 0));
        assertArrayEquals(new long[] {37 + 800 * 6}, compiled.apply(3, 37, 0));
        var expected = assertThrows(WasmEngineException.class, () -> interpreted.apply(-1, 0, 0));
        var actual = assertThrows(WasmEngineException.class, () -> compiled.apply(-1, 0, 0));
        assertEquals(expected.getMessage(), actual.getMessage());
        var failure = new AtomicReference<Throwable>();
        Thread worker =
                new Thread(
                        () -> {
                            try {
                                compiled.apply(Integer.MAX_VALUE, 0, 0);
                            } catch (Throwable t) {
                                failure.set(t);
                            }
                        });
        worker.setDaemon(true);
        worker.start();
        boolean entered = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try {
            while (!entered && worker.isAlive() && System.nanoTime() < deadline) {
                entered =
                        Arrays.stream(worker.getStackTrace())
                                .anyMatch(
                                        e ->
                                                e.getMethodName().startsWith("chunk")
                                                        || e.getMethodName()
                                                                .startsWith("dispatch"));
                if (!entered) {
                    Thread.sleep(5);
                }
            }
        } finally {
            worker.interrupt();
            worker.join(10000);
        }
        assertTrue(entered, "must interrupt during real grouped Wasm execution");
        assertFalse(worker.isAlive());
        assertTrue(
                failure.get() instanceof WasmInterruptedException, String.valueOf(failure.get()));
    }

    private static byte[] manyParamLoopModule(int params, int blocks) {
        var module = new ByteArrayOutputStream();
        module.writeBytes(new byte[] {0, 97, 115, 109, 1, 0, 0, 0});
        var type = new ByteArrayOutputStream();
        type.writeBytes(new byte[] {1, 0x60});
        leb(type, params);
        for (int i = 0; i < params; i++) {
            type.write(0x7f);
        }
        type.writeBytes(new byte[] {1, 0x7f});
        section(module, 1, type.toByteArray());
        section(module, 3, new byte[] {1, 0});
        section(module, 7, new byte[] {1, 3, 'r', 'u', 'n', 0, 0});
        var body = new ByteArrayOutputStream();
        body.writeBytes(new byte[] {0, 3, 0x40});
        for (int i = 0; i < blocks; i++) {
            body.writeBytes(new byte[] {2, 0x40, 0x20, 0, 0x0d, 0, 0x0b});
        }
        body.writeBytes(new byte[] {0x20, 0, 0x41, 1, 0x6b, 0x22, 0, 0x0d, 0, 0x0b, 0x20, 0, 0x0b});
        var code = new ByteArrayOutputStream();
        code.write(1);
        leb(code, body.size());
        code.writeBytes(body.toByteArray());
        section(module, 10, code.toByteArray());
        return module.toByteArray();
    }

    @Test
    public void oversizedRealParameterPrologueRefusesOrFallsBack() {
        if (Compiler.HUGE_METHOD_LIMIT > 1500) {
            return; // The separate lowered-budget Maven run exercises this case.
        }
        var wasm = Parser.parse(manyParamLoopModule(240, 2000));
        var failure =
                assertThrows(
                        WasmEngineException.class,
                        () ->
                                Compiler.builder(wasm)
                                        .withMethodSplitting(true)
                                        .withInterpreterFallback(InterpreterFallback.FAIL)
                                        .build()
                                        .compile());
        assertTrue(failure.getMessage().contains("split method budget"), failure.getMessage());
        for (InterpreterFallback policy :
                new InterpreterFallback[] {InterpreterFallback.WARN, InterpreterFallback.SILENT}) {
            var result =
                    Compiler.builder(wasm)
                            .withMethodSplitting(true)
                            .withInterpreterFallback(policy)
                            .build()
                            .compile();
            assertEquals(Set.of(0), result.interpretedFunctions());
            var instance =
                    Instance.builder(wasm)
                            .withMachineFactory(
                                    ((ClassLoadingCollector) result.collector()).machineFactory())
                            .build();
            long[] args = new long[240];
            args[0] = 1;
            assertArrayEquals(new long[] {0}, instance.export("run").apply(args));
        }
    }

    @Test
    public void retryDriverGroupsAndHalvesForSmallChunkCounts() {
        var compiler =
                Compiler.builder(Parser.parse(loopModule(4000)))
                        .withMethodSplitting(true)
                        .withInterpreterFallback(InterpreterFallback.FAIL)
                        .build();
        var plan = splitPlan(compiler, 0);
        assertTrue(plan.isTrampoline());
        assertTrue(plan.chunkCount() > 2);
        int expected =
                Math.min(
                        TrampolineDriverEmitter.capacity(MethodSplitter.MAX_CHUNK_SIZE),
                        Integer.highestOneBit(plan.chunkCount() - 1));
        assertTrue(plan.retryDriver(MethodSplitter.MAX_CHUNK_SIZE));
        assertEquals(expected, plan.driverCapacity);
        assertTrue(plan.driverCapacity < plan.chunkCount());
        while (plan.driverCapacity > 2) {
            int previous = plan.driverCapacity;
            assertTrue(plan.retryDriver(MethodSplitter.MAX_CHUNK_SIZE));
            assertEquals(previous / 2, plan.driverCapacity);
        }
        assertFalse(plan.retryDriver(MethodSplitter.MAX_CHUNK_SIZE));
    }

    @Test
    public void rootOverrunWithFewChunksGroupsAndFits() {
        if (Compiler.HUGE_METHOD_LIMIT > 1500) {
            return; // The separate lowered-budget Maven run exercises this case.
        }
        // 130 params (~1100 B prologue) + ~40 chunks (< capacity 64) overruns flat, then groups.
        var wasm = Parser.parse(manyParamLoopModule(130, 5000));
        var result =
                Compiler.builder(wasm)
                        .withMethodSplitting(true)
                        .withInterpreterFallback(InterpreterFallback.FAIL)
                        .build()
                        .compile();
        assertTrue(result.interpretedFunctions().isEmpty());
        int groups = 0;
        for (var bytes : result.classBytes().values()) {
            for (var entry : MethodCodeSizes.read(bytes).entrySet()) {
                String name = entry.getKey();
                if (name.startsWith("dispatch") || name.equals("func_0")) {
                    assertTrue(entry.getValue() <= MethodSplitter.MAX_CHUNK_SIZE, entry.toString());
                    groups += name.startsWith("dispatch") ? 1 : 0;
                }
            }
        }
        assertTrue(groups > 0, "root overrun must trigger grouped dispatch");
        var instance =
                Instance.builder(wasm)
                        .withMachineFactory(
                                ((ClassLoadingCollector) result.collector()).machineFactory())
                        .build();
        long[] args = new long[130];
        args[0] = 2;
        assertArrayEquals(new long[] {0}, instance.export("run").apply(args));
    }

    // One br_table switch whose cases fall through into each other. Every case target lies in a
    // later chunk, so the switch chunk carries one transition stub per case and outgrows its
    // estimate.
    private static byte[] switchModule(int cases, int locals, int pad) {
        var module = new ByteArrayOutputStream();
        module.writeBytes(new byte[] {0, 97, 115, 109, 1, 0, 0, 0});
        section(module, 1, new byte[] {1, 0x60, 1, 0x7f, 1, 0x7e});
        section(module, 3, new byte[] {1, 0});
        section(module, 7, new byte[] {1, 3, 'r', 'u', 'n', 0, 0});
        var body = new ByteArrayOutputStream();
        body.write(1);
        leb(body, locals);
        body.write(0x7e);
        for (int i = 0; i <= cases; i++) {
            body.writeBytes(new byte[] {0x02, 0x40});
        }
        body.writeBytes(new byte[] {0x20, 0, 0x0e});
        leb(body, cases);
        for (int i = 0; i <= cases; i++) {
            leb(body, i);
        }
        for (int c = 0; c <= cases; c++) {
            body.write(0x0b);
            for (int p = 0; p < pad; p++) {
                int local = 1 + (c * pad + p) % locals;
                body.write(0x20);
                leb(body, local);
                body.writeBytes(new byte[] {0x42, 1, 0x7c, 0x21});
                leb(body, local);
            }
        }
        body.writeBytes(new byte[] {0x20, 1, 0x0b});
        var code = new ByteArrayOutputStream();
        code.write(1);
        leb(code, body.size());
        code.writeBytes(body.toByteArray());
        section(module, 10, code.toByteArray());
        return module.toByteArray();
    }

    @Test
    public void oversizedChunkIsAcceptedWhileTheDriverFits() {
        if (Compiler.HUGE_METHOD_LIMIT < 8000) {
            return; // Under a lowered budget the 601-target br_table fits no chunk: no split.
        }
        int cases = 600;
        var module = Parser.parse(switchModule(cases, 24, 4));
        var result =
                Compiler.builder(module)
                        .withMethodSplitting(true)
                        .withInterpreterFallback(InterpreterFallback.FAIL)
                        .build()
                        .compile();
        assertTrue(result.interpretedFunctions().isEmpty());
        int limit = MethodSplitter.MAX_CHUNK_SIZE;
        int oversizedChunks = 0;
        for (var bytes : result.classBytes().values()) {
            for (var entry : MethodCodeSizes.read(bytes).entrySet()) {
                String name = entry.getKey();
                if (name.startsWith("chunk")) {
                    oversizedChunks += entry.getValue() > limit ? 1 : 0;
                } else if (name.startsWith("dispatch") || name.equals("func_0")) {
                    assertTrue(entry.getValue() <= limit, entry.toString());
                }
            }
        }
        assertTrue(oversizedChunks > 0, "must exercise a chunk over the limit");
        var compiled =
                Instance.builder(module)
                        .withMachineFactory(
                                ((ClassLoadingCollector) result.collector()).machineFactory())
                        .build()
                        .export("run");
        var interpreted =
                Instance.builder(module)
                        .withMachineFactory(InterpreterMachine::new)
                        .build()
                        .export("run");
        for (long selector : new long[] {0, 1, cases / 2, cases - 1, cases, cases + 1000}) {
            assertArrayEquals(interpreted.apply(selector), compiled.apply(selector));
        }
    }

    private static ClassLoadingCollector throwingCollector(boolean helper, AtomicInteger attempts) {
        return new ClassLoadingCollector() {
            @Override
            public void put(String name, byte[] bytes) {
                if (name.contains("FuncGroup")) {
                    Map<String, Integer> methods = MethodCodeSizes.read(bytes);
                    boolean split = methods.keySet().stream().anyMatch(n -> n.startsWith("chunk"));
                    if (split) {
                        String target =
                                helper
                                        ? methods.keySet().stream()
                                                .filter(n -> n.startsWith("dispatch"))
                                                .findFirst()
                                                .orElse(null)
                                        : "arbitrary_prefix_0";
                        if (target != null) {
                            attempts.incrementAndGet();
                            throw new MethodTooLargeException(name, target, "", 70000);
                        }
                    }
                }
                super.put(name, bytes);
            }
        };
    }

    private static MethodSplitter.Plan splitPlan(Compiler compiler, int funcId) {
        try {
            var field = Compiler.class.getDeclaredField("splitPlans");
            field.setAccessible(true);
            @SuppressWarnings("unchecked")
            var plans = (Map<Integer, MethodSplitter.Plan>) field.get(compiler);
            return plans.get(funcId);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static void forceGroups(Compiler compiler) {
        var plan = splitPlan(compiler, 0);
        assertTrue(plan.isTrampoline());
        assertTrue(plan.chunkCount() > 2);
        plan.driverCapacity = Math.min(8, Integer.highestOneBit(plan.chunkCount() - 1));
    }
}
