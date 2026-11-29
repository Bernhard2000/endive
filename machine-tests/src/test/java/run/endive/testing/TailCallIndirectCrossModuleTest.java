package run.endive.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import run.endive.compiler.MachineFactoryCompiler;
import run.endive.corpus.CorpusResources;
import run.endive.runtime.HostFunction;
import run.endive.runtime.ImportTable;
import run.endive.runtime.ImportTag;
import run.endive.runtime.ImportValues;
import run.endive.runtime.Instance;
import run.endive.runtime.InterpreterMachine;
import run.endive.runtime.Machine;
import run.endive.runtime.Store;
import run.endive.runtime.TableInstance;
import run.endive.runtime.TagInstance;
import run.endive.runtime.WasmException;
import run.endive.runtime.WasmInterruptedException;
import run.endive.wasm.Parser;
import run.endive.wasm.WasmEngineException;
import run.endive.wasm.WasmModule;
import run.endive.wasm.types.FunctionType;
import run.endive.wasm.types.Table;
import run.endive.wasm.types.TableLimits;
import run.endive.wasm.types.TagType;
import run.endive.wasm.types.ValType;
import run.endive.wasm.types.Value;

/** Cross-instance {@code return_call_indirect} across interpreter and compiler instances. */
public class TailCallIndirectCrossModuleTest {

    private static final WasmModule EXPORT_MODULE =
            Parser.parse(
                    CorpusResources.getResource(
                            "compiled/tail_call_indirect_cross_module-export.wat.wasm"));
    private static final WasmModule IMPORT_MODULE =
            Parser.parse(
                    CorpusResources.getResource(
                            "compiled/tail_call_indirect_cross_module-import.wat.wasm"));
    private static final WasmModule PINGPONG_A =
            Parser.parse(
                    CorpusResources.getResource(
                            "compiled/tail_call_indirect_cross_module_pingpong-a.wat.wasm"));
    private static final WasmModule PINGPONG_B =
            Parser.parse(
                    CorpusResources.getResource(
                            "compiled/tail_call_indirect_cross_module_pingpong-b.wat.wasm"));

    private static final class CallStackInterpreter extends InterpreterMachine {
        CallStackInterpreter(Instance instance) {
            super(instance);
        }

        int callStackSize() {
            return callStack.size();
        }
    }

    private static Stream<Arguments> enginePairs() {
        Function<Instance, Machine> interpreter = CallStackInterpreter::new;
        Function<Instance, Machine> compiler = MachineFactoryCompiler::compile;
        return Stream.of(
                Arguments.of("interpreter->interpreter", interpreter, interpreter),
                Arguments.of("compiler->compiler", compiler, compiler),
                Arguments.of("interpreter->compiler", interpreter, compiler),
                Arguments.of("compiler->interpreter", compiler, interpreter));
    }

    private static Instance simpleInstance(
            Function<Instance, Machine> callerMachine, Function<Instance, Machine> calleeMachine) {
        var store = new Store();
        store.instantiate(
                "test",
                imports ->
                        Instance.builder(EXPORT_MODULE)
                                .withImportValues(imports)
                                .withMachineFactory(calleeMachine)
                                .build());
        return store.instantiate(
                "import",
                imports ->
                        Instance.builder(IMPORT_MODULE)
                                .withImportValues(imports)
                                .withMachineFactory(callerMachine)
                                .build());
    }

    private static final class PeerPair {
        final Instance a;
        final Instance b;

        PeerPair(Instance a, Instance b) {
            this.a = a;
            this.b = b;
        }

        void assertClean() {
            assertFalse(a.isTailCallPending(), "pending tail call left on instance A");
            assertFalse(b.isTailCallPending(), "pending tail call left on instance B");
            if (a.getMachine() instanceof CallStackInterpreter) {
                assertEquals(
                        0,
                        ((CallStackInterpreter) a.getMachine()).callStackSize(),
                        "frames left on interpreter A");
            }
            if (b.getMachine() instanceof CallStackInterpreter) {
                assertEquals(
                        0,
                        ((CallStackInterpreter) b.getMachine()).callStackSize(),
                        "frames left on interpreter B");
            }
        }
    }

    private static PeerPair pingPongPair(
            Function<Instance, Machine> machineA,
            Function<Instance, Machine> machineB,
            Runnable onStarted) {
        var table =
                new TableInstance(
                        new Table(ValType.FuncRef, new TableLimits(8, 8)), Value.REF_NULL_VALUE);
        var tag =
                new TagInstance(
                        new TagType((byte) 0, 0), FunctionType.of(List.of(ValType.I32), List.of()));
        var started =
                new HostFunction(
                        "env",
                        "started",
                        FunctionType.empty(),
                        (inst, args) -> {
                            onStarted.run();
                            return null;
                        });
        var importsA =
                ImportValues.builder()
                        .addTable(new ImportTable("env", "table", table))
                        .addTag(new ImportTag("env", "err", tag))
                        .addFunction(started)
                        .build();
        var importsB =
                ImportValues.builder()
                        .addTable(new ImportTable("env", "table", table))
                        .addTag(new ImportTag("env", "err", tag))
                        .build();
        var a =
                Instance.builder(PINGPONG_A)
                        .withImportValues(importsA)
                        .withMachineFactory(machineA)
                        .build();
        var b =
                Instance.builder(PINGPONG_B)
                        .withImportValues(importsB)
                        .withMachineFactory(machineB)
                        .build();
        return new PeerPair(a, b);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("enginePairs")
    public void callIndirect(
            String label,
            Function<Instance, Machine> callerMachine,
            Function<Instance, Machine> calleeMachine) {
        assertEquals(7L, simpleInstance(callerMachine, calleeMachine).export("call").apply()[0]);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("enginePairs")
    public void returnCallIndirect(
            String label,
            Function<Instance, Machine> callerMachine,
            Function<Instance, Machine> calleeMachine) {
        var instance = simpleInstance(callerMachine, calleeMachine);
        assertEquals(7L, instance.export("tail").apply()[0]);
        assertFalse(instance.isTailCallPending());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("enginePairs")
    public void deepPingPongDoesNotOverflowStack(
            String label,
            Function<Instance, Machine> machineA,
            Function<Instance, Machine> machineB) {
        var pair = pingPongPair(machineA, machineB, () -> {});
        // 100,000 cross-instance tail calls (50,000 * 1 + 50,000 * 2 = 150,000)
        assertEquals(150_000L, pair.a.export("ping").apply(100_000L, 0L)[0]);
        pair.assertClean();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("enginePairs")
    public void nestedCallSurvivesReentrantCrossInstanceTailCalls(
            String label,
            Function<Instance, Machine> machineA,
            Function<Instance, Machine> machineB) {
        var pair = pingPongPair(machineA, machineB, () -> {});
        assertEquals(100L + 1500L, pair.a.export("nested").apply(1000L)[0]);
        assertEquals(100L + 1500L, pair.a.export("nested_with_garbage").apply(1000L)[0]);
        pair.assertClean();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("enginePairs")
    public void refParamsAndReturnsAcrossInstances(
            String label,
            Function<Instance, Machine> machineA,
            Function<Instance, Machine> machineB) {
        var pair = pingPongPair(machineA, machineB, () -> {});
        var sentinel = new Object();
        var result =
                pair.a
                        .export("ping_ref")
                        .applyWithRefs(new long[] {10_000L, 0L}, new Object[] {null, sentinel});
        assertSame(sentinel, result.refResult(0));

        // Ref param with non-ref (i32) return
        assertEquals(
                0L,
                pair.a
                        .export("tail_ref_to_i32")
                        .applyWithRefs(new long[] {0L}, new Object[] {sentinel})
                        .longResult(0));
        assertEquals(
                1L,
                pair.a
                        .export("tail_ref_to_i32")
                        .applyWithRefs(new long[] {0L}, new Object[] {null})
                        .longResult(0));
        pair.assertClean();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("enginePairs")
    public void typeMismatchTrapsCleanly(
            String label,
            Function<Instance, Machine> machineA,
            Function<Instance, Machine> machineB) {
        var pair = pingPongPair(machineA, machineB, () -> {});
        var e =
                assertThrows(
                        WasmEngineException.class,
                        () -> pair.a.export("tail_type_mismatch").apply());
        assertTrue(
                e.getMessage().contains("indirect call type mismatch"),
                "unexpected message: " + e.getMessage());
        pair.assertClean();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("enginePairs")
    public void exceptionNotCaughtByTailCallingFrameButCaughtByCaller(
            String label,
            Function<Instance, Machine> machineA,
            Function<Instance, Machine> machineB) {
        var pair = pingPongPair(machineA, machineB, () -> {});

        // tail_throw's own try_table must NOT catch the exception thrown by B
        var thrown = assertThrows(WasmException.class, () -> pair.a.export("tail_throw").apply());
        assertEquals(42L, thrown.args()[0]);
        pair.assertClean();

        // caller_catches_tail_throw's try_table around `call $tail_throw` MUST catch it
        assertEquals(42L, pair.a.export("caller_catches_tail_throw").apply()[0]);
        pair.assertClean();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("enginePairs")
    public void interruptStopsCrossInstanceTailCallCycle(
            String label,
            Function<Instance, Machine> machineA,
            Function<Instance, Machine> machineB)
            throws InterruptedException {
        var started = new CountDownLatch(1);
        var pair = pingPongPair(machineA, machineB, started::countDown);
        var outcome = new AtomicReference<Throwable>();
        var worker =
                new Thread(
                        () -> {
                            try {
                                pair.a.export("cycle").apply();
                            } catch (Throwable t) {
                                outcome.set(t);
                            }
                        });
        worker.setDaemon(true);
        worker.start();
        assertTrue(started.await(10, TimeUnit.SECONDS), "cross-instance cycle never started");

        worker.interrupt();
        worker.join(TimeUnit.SECONDS.toMillis(10));

        assertFalse(worker.isAlive(), "cross-instance cycle still running after interrupt");
        assertInstanceOf(WasmInterruptedException.class, outcome.get());
        pair.assertClean();
    }
}
