package run.endive.testing;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import run.endive.compiler.ExecutionProfile;
import run.endive.compiler.InterpreterFallback;
import run.endive.compiler.MachineFactoryCompiler;
import run.endive.compiler.MethodSplittingOptions;
import run.endive.compiler.ProfileCollector;
import run.endive.compiler.internal.Compiler;
import run.endive.corpus.WatGenerator;
import run.endive.runtime.Instance;
import run.endive.tools.wasm.Wat2Wasm;
import run.endive.wasm.Parser;
import run.endive.wasm.WasmModule;

/**
 * Tests PGO-guided splitting, resident hot chunks, packed PCs, compacted frames, void register
 * PCs, exit-specific store-backs, per-entry load chaining, sparse switches, hub threading, and
 * JSON profile round-trips against the interpreter.
 */
public class PgoMethodSplitterTest {

    private static final long A = 0x0102030405060708L;
    private static final long B = -0x0111111111111111L;

    @Test
    public void profileGuidedDirectSplitPrefersColdBoundary() {
        StringBuilder sb = new StringBuilder();
        sb.append(
                "(module (func (export \"run\") (param $coldFlag i32) (param $x i32) (result"
                        + " i32)\n");
        sb.append("  (local $acc i32)\n");
        sb.append("  (local.set $acc (local.get $x))\n");
        // Several empty-stack blocks guarded by $coldFlag so PGO finds cold cut points cleanly.
        for (int b = 0; b < 6; b++) {
            sb.append("  (if (local.get $coldFlag) (then\n");
            for (int k = 0; k < 25; k++) {
                sb.append("    (local.set $acc (i32.add (local.get $acc) (i32.const 1)))\n");
            }
            sb.append("  ))\n");
        }
        // Hot epilogue
        sb.append("  (i32.add (local.get $acc) (i32.const 7))))\n");

        WasmModule module = Parser.parse(Wat2Wasm.parse(sb.toString()));
        var collector = new ProfileCollector(ProfileCollector.Scope.ALL_FUNCTIONS);
        var profFactory =
                MachineFactoryCompiler.builder(module)
                        .withInterpreterFallback(InterpreterFallback.FAIL)
                        .withProfileCollector(collector)
                        .compile();
        var profInst = Instance.builder(module).withMachineFactory(profFactory).build();
        for (int i = 0; i < 10; i++) {
            assertEquals(17L, profInst.export("run").apply(0, 10)[0]);
        }
        ExecutionProfile profile = collector.snapshot();

        var opts =
                MethodSplittingOptions.builder()
                        .withEnabled(true)
                        .withHugeMethodLimit(900)
                        .withExecutionProfile(profile)
                        .build();
        var splitFactory =
                MachineFactoryCompiler.builder(module)
                        .withInterpreterFallback(InterpreterFallback.FAIL)
                        .withMethodSplitting(opts)
                        .compile();
        var splitInst = Instance.builder(module).withMachineFactory(splitFactory).build();
        var interp = Instance.builder(module).build();

        assertArrayEquals(interp.export("run").apply(0, 42), splitInst.export("run").apply(0, 42));
        assertArrayEquals(interp.export("run").apply(1, 42), splitInst.export("run").apply(1, 42));

        var methods = inspectBytecodeSizes(module, opts);
        assertTrue(
                methods.keySet().stream().anyMatch(m -> m.startsWith("chunk")),
                () -> "Expected direct split chunks: " + methods.keySet());
    }

    @Test
    public void multiEntryPackedPcVoidI64V128SpilledStackAndRecursion() {
        // Function with 25 v128 locals (exceeds direct param limit -> forces trampoline mode),
        // spilled operand stacks across blocks, cold branches packed together, and recursion.
        StringBuilder sb = new StringBuilder();
        sb.append("(module\n");
        sb.append("  (tag $e (param i32))\n");
        // Function 0: void trampoline with global accumulation + recursion depth parameter.
        sb.append("  (global $g (mut i32) (i32.const 0))\n");
        sb.append("  (func (export \"run_void\") (param $n i32) (param $mode i32)\n");
        for (int v = 0; v < 24; v++) {
            sb.append("    (local $v").append(v).append(" v128)\n");
        }
        sb.append("    (local $i i32)\n");
        sb.append("    (local.set $v0 (i64x2.splat (i64.const 3)))\n");
        sb.append("    (if (i32.gt_s (local.get $n) (i32.const 0)) (then\n");
        sb.append("      (call 0 (i32.sub (local.get $n) (i32.const 1)) (local.get $mode))\n");
        sb.append("    ))\n");
        sb.append("    (loop $L\n");
        sb.append("      (global.set $g (i32.add (global.get $g) (i32.const 1)))\n");
        sb.append("      (if (i32.eq (local.get $mode) (i32.const 1)) (then\n");
        for (int k = 0; k < 45; k++) {
            sb.append("        (global.set $g (i32.add (global.get $g) (i32.const 2)))\n");
        }
        sb.append("      ))\n");
        sb.append("      (if (i32.eq (local.get $mode) (i32.const 2)) (then\n");
        for (int k = 0; k < 45; k++) {
            sb.append("        (global.set $g (i32.add (global.get $g) (i32.const 3)))\n");
        }
        sb.append("      ))\n");
        sb.append("      (local.set $i (i32.add (local.get $i) (i32.const 1)))\n");
        sb.append("      (br_if $L (i32.lt_s (local.get $i) (i32.const 3)))\n");
        sb.append("    )\n");
        sb.append("  )\n");
        sb.append("  (func (export \"get_g\") (result i32) (global.get $g))\n");
        // Function 2: i64 returning trampoline with try_table exception + spilled operand stack.
        sb.append("  (func (export \"run_i64_try\") (param $doThrow i32) (result i64)\n");
        for (int v = 0; v < 24; v++) {
            sb.append("    (local $v").append(v).append(" v128)\n");
        }
        sb.append("    (local $res i64)\n");
        sb.append("    (local.set $res (i64.const 100))\n");
        sb.append("    (i64.const 50)\n"); // stays on operand stack across large cold block below!
        sb.append("    (if (local.get $doThrow) (then\n");
        for (int k = 0; k < 40; k++) {
            sb.append("      (local.set $res (i64.add (local.get $res) (i64.const 1)))\n");
        }
        sb.append("    ) (else\n");
        sb.append("      (block $h (result i32)\n");
        sb.append("        (try_table (catch $e $h)\n");
        for (int k = 0; k < 40; k++) {
            sb.append("          (local.set $res (i64.add (local.get $res) (i64.const 2)))\n");
        }
        sb.append("          (throw $e (i32.const 9))\n");
        sb.append("        )\n");
        sb.append("        (i32.const 0)\n");
        sb.append("      )\n");
        sb.append("      (i64.extend_i32_s)\n");
        sb.append("      (local.set $res (i64.add (local.get $res)))\n");
        sb.append("    ))\n");
        sb.append("    (i64.add (local.get $res))\n");
        sb.append("  )\n");
        sb.append(")\n");

        WasmModule module = Parser.parse(Wat2Wasm.parse(sb.toString()));
        var collector = new ProfileCollector(ProfileCollector.Scope.ALL_FUNCTIONS);
        var profFactory =
                MachineFactoryCompiler.builder(module)
                        .withInterpreterFallback(InterpreterFallback.FAIL)
                        .withProfileCollector(collector)
                        .compile();
        var profInst = Instance.builder(module).withMachineFactory(profFactory).build();
        profInst.export("run_void").apply(2, 0);
        profInst.export("run_i64_try").apply(0);

        var opts =
                MethodSplittingOptions.builder()
                        .withEnabled(true)
                        .withHugeMethodLimit(1100)
                        .withColdChunkLimit(48000)
                        .withResidentHotChunk(false)
                        .withExecutionProfile(collector.snapshot())
                        .build();
        var splitFactory =
                MachineFactoryCompiler.builder(module)
                        .withInterpreterFallback(InterpreterFallback.FAIL)
                        .withMethodSplitting(opts)
                        .compile();

        for (int mode = 0; mode <= 2; mode++) {
            var expectedInst = Instance.builder(module).build();
            var actualInst = Instance.builder(module).withMachineFactory(splitFactory).build();
            expectedInst.export("run_void").apply(3, mode);
            actualInst.export("run_void").apply(3, mode);
            assertArrayEquals(
                    expectedInst.export("get_g").apply(),
                    actualInst.export("get_g").apply(),
                    "void trampoline mode=" + mode);
        }
        for (int t = 0; t <= 1; t++) {
            var expectedInst = Instance.builder(module).build();
            var actualInst = Instance.builder(module).withMachineFactory(splitFactory).build();
            assertArrayEquals(
                    expectedInst.export("run_i64_try").apply(t),
                    actualInst.export("run_i64_try").apply(t),
                    "try_table trampoline t=" + t);
        }
    }

    @Test
    public void residentHotChunkLazyFramePreservesUnmodifiedParamsAndReentry() {
        // $p1 is never modified in Chunk 0, read in Chunk 1; $p2 is updated and checked after
        // re-entering Chunk 0 or returning directly from Chunk 1.
        StringBuilder sb = new StringBuilder();
        sb.append("(module (func (export \"run\")\n");
        sb.append("  (param $mode i32) (param $p1 i64) (param $p2 i64) (result i64)\n");
        for (int v = 0; v < 24; v++) {
            sb.append("  (local $v").append(v).append(" v128)\n");
        }
        sb.append("  (local $i i32) (local $acc i64)\n");
        sb.append("  (loop $hot\n");
        sb.append("    (local.set $acc (i64.add (local.get $acc) (i64.const 5)))\n");
        sb.append("    (local.set $i (i32.add (local.get $i) (i32.const 1)))\n");
        sb.append("    (br_if $hot (i32.lt_s (local.get $i) (i32.const 4)))\n");
        sb.append("  )\n");
        sb.append("  (block $afterCold\n");
        sb.append("    (if (i32.ne (local.get $mode) (i32.const 0)) (then\n");
        for (int k = 0; k < 450; k++) {
            sb.append("      (local.set $acc (i64.add (local.get $acc) (i64.const 1)))\n");
        }
        // Read unmodified parameter $p1 and modified $p2 in cold chunk!
        sb.append("      (local.set $acc (i64.add (local.get $acc) (local.get $p1)))\n");
        sb.append("      (if (i32.eq (local.get $mode) (i32.const 1)) (then\n");
        sb.append("        (return (i64.add (local.get $acc) (local.get $p2)))\n");
        sb.append("      ))\n");
        // mode == 2 falls/branches back into Chunk 0 ($afterCold) -> reentry!
        sb.append("    ))\n");
        sb.append("  )\n");
        sb.append("  (i64.add (local.get $acc) (i64.mul (local.get $p2) (i64.const 3)))\n");
        sb.append("))\n");

        WasmModule module = Parser.parse(Wat2Wasm.parse(sb.toString()));
        var collector = new ProfileCollector(ProfileCollector.Scope.ALL_FUNCTIONS);
        var profInst =
                Instance.builder(module)
                        .withMachineFactory(
                                MachineFactoryCompiler.builder(module)
                                        .withInterpreterFallback(InterpreterFallback.FAIL)
                                        .withProfileCollector(collector)
                                        .compile())
                        .build();
        for (int i = 0; i < 20; i++) {
            assertEquals(1220L, profInst.export("run").apply(0, 777L, 400L)[0]);
        }

        var opts =
                MethodSplittingOptions.builder()
                        .withEnabled(true)
                        .withHugeMethodLimit(2000)
                        .withResidentHotChunk(true)
                        .withExecutionProfile(collector.snapshot())
                        .build();
        var splitInst =
                Instance.builder(module)
                        .withMachineFactory(
                                MachineFactoryCompiler.builder(module)
                                        .withInterpreterFallback(InterpreterFallback.FAIL)
                                        .withMethodSplitting(opts)
                                        .compile())
                        .build();
        var interp = Instance.builder(module).build();

        // Hot-only path, Chunk 0 -> Chunk 1 -> return, Chunk 0 -> Chunk 1 -> Chunk 0 -> return.
        for (int mode = 0; mode <= 2; mode++) {
            assertArrayEquals(
                    interp.export("run").apply(mode, 123456L, 89L),
                    splitInst.export("run").apply(mode, 123456L, 89L),
                    "resident mode=" + mode);
        }

        var methods = inspectBytecodeSizes(module, opts);
        assertTrue(
                methods.keySet().stream().anyMatch(m -> m.startsWith("trampoline_")),
                () -> "Expected resident trampoline helper: " + methods.keySet());
    }

    @Test
    public void exitSpecificStoreBacksAndPerEntryChainedLoads() {
        // Multiple paths enter the cold multi-entry chunk with disjoint local requirements and exit
        // while another live local ($keep) must remain unmodified across chunks.
        StringBuilder sb = new StringBuilder();
        sb.append("(module (func (export \"run\") (param $p i32) (result i32)\n");
        for (int v = 0; v < 24; v++) {
            sb.append("  (local $v").append(v).append(" v128)\n");
        }
        sb.append("  (local $a i32) (local $b i32) (local $keep i32)\n");
        sb.append("  (local.set $a (i32.const 10))\n");
        sb.append("  (local.set $b (i32.const 20))\n");
        sb.append("  (local.set $keep (i32.add (local.get $p) (i32.const 500)))\n");
        sb.append("  (if (i32.eq (local.get $p) (i32.const 1)) (then\n");
        for (int k = 0; k < 50; k++) {
            sb.append("    (local.set $a (i32.add (local.get $a) (i32.const 1)))\n");
        }
        sb.append("  ) (else (if (i32.eq (local.get $p) (i32.const 2)) (then\n");
        for (int k = 0; k < 50; k++) {
            sb.append("    (local.set $b (i32.add (local.get $b) (i32.const 2)))\n");
        }
        sb.append("  ))))\n");
        sb.append("  (i32.add (i32.add (local.get $a) (local.get $b)) (local.get $keep))\n");
        sb.append("))\n");

        WasmModule module = Parser.parse(Wat2Wasm.parse(sb.toString()));
        var collector = new ProfileCollector(ProfileCollector.Scope.ALL_FUNCTIONS);
        var profInst =
                Instance.builder(module)
                        .withMachineFactory(
                                MachineFactoryCompiler.builder(module)
                                        .withInterpreterFallback(InterpreterFallback.FAIL)
                                        .withProfileCollector(collector)
                                        .compile())
                        .build();
        for (int i = 0; i < 10; i++) {
            profInst.export("run").apply(0);
        }
        ExecutionProfile profile = collector.snapshot();
        var interp = Instance.builder(module).build();

        for (boolean specialized : new boolean[] {false, true}) {
            var opts =
                    MethodSplittingOptions.builder()
                            .withEnabled(true)
                            .withHugeMethodLimit(1000)
                            .withExitSpecificStoreBacks(specialized)
                            .withPerEntryLoads(specialized)
                            .withExecutionProfile(profile)
                            .build();
            var splitInst =
                    Instance.builder(module)
                            .withMachineFactory(
                                    MachineFactoryCompiler.builder(module)
                                            .withInterpreterFallback(InterpreterFallback.FAIL)
                                            .withMethodSplitting(opts)
                                            .compile())
                            .build();
            for (int p : new int[] {0, 1, 2, 3}) {
                assertArrayEquals(
                        interp.export("run").apply(p),
                        splitInst.export("run").apply(p),
                        "specialized=" + specialized + " p=" + p);
            }
        }
    }

    @Test
    public void sparseSwitchLoweringWithLookupswitchAndProfilePeeling() {
        // 48-arm br_table where only cases 3, 19, 37 have custom blocks and all others fall through
        // to default.
        StringBuilder sb = new StringBuilder();
        sb.append("(module (func (export \"run\") (param $sel i32) (result i32)\n");
        for (int v = 0; v < 24; v++) {
            sb.append("  (local $v").append(v).append(" v128)\n");
        }
        sb.append("  (local $r i32)\n");
        sb.append("  (block $dflt\n");
        sb.append("    (block $c37\n");
        sb.append("      (block $c19\n");
        sb.append("        (block $c3\n");
        sb.append("          (br_table");
        for (int k = 0; k < 48; k++) {
            if (k == 3) {
                sb.append(" $c3");
            } else if (k == 19) {
                sb.append(" $c19");
            } else if (k == 37) {
                sb.append(" $c37");
            } else {
                sb.append(" $dflt");
            }
        }
        sb.append(" (local.get $sel)))\n");
        sb.append("        (return (i32.const 300)))\n");
        sb.append("      (return (i32.const 1900)))\n");
        sb.append("    (return (i32.const 3700)))\n");
        for (int k = 0; k < 80; k++) {
            sb.append("  (local.set $r (i32.add (local.get $r) (i32.const 1)))\n");
        }
        sb.append("  (local.get $r)))\n");

        WasmModule module = Parser.parse(Wat2Wasm.parse(sb.toString()));
        var collector = new ProfileCollector(ProfileCollector.Scope.ALL_FUNCTIONS);
        var profInst =
                Instance.builder(module)
                        .withMachineFactory(
                                MachineFactoryCompiler.builder(module)
                                        .withInterpreterFallback(InterpreterFallback.FAIL)
                                        .withProfileCollector(collector)
                                        .compile())
                        .build();
        for (int i = 0; i < 40; i++) {
            assertEquals(1900L, profInst.export("run").apply(19)[0]);
        }

        var opts =
                MethodSplittingOptions.builder()
                        .withEnabled(true)
                        .withHugeMethodLimit(1000)
                        .withSparseSwitchLowering(true)
                        .withExecutionProfile(collector.snapshot())
                        .build();
        var splitInst =
                Instance.builder(module)
                        .withMachineFactory(
                                MachineFactoryCompiler.builder(module)
                                        .withInterpreterFallback(InterpreterFallback.FAIL)
                                        .withMethodSplitting(opts)
                                        .compile())
                        .build();
        var interp = Instance.builder(module).build();
        for (int sel : new int[] {-1, 0, 3, 10, 19, 37, 47, 48, 999}) {
            assertArrayEquals(
                    interp.export("run").apply(sel),
                    splitInst.export("run").apply(sel),
                    "sparse switch sel=" + sel);
        }

        AtomicInteger lookups = new AtomicInteger();
        var res =
                Compiler.builder(module)
                        .withInterpreterFallback(InterpreterFallback.FAIL)
                        .withMethodSplitting(opts)
                        .build()
                        .compile();
        for (byte[] bytes : res.classBytes().values()) {
            new ClassReader(bytes)
                    .accept(
                            new ClassVisitor(Opcodes.ASM9) {
                                @Override
                                public MethodVisitor visitMethod(
                                        int a, String n, String d, String s, String[] e) {
                                    return new MethodVisitor(Opcodes.ASM9) {
                                        @Override
                                        public void visitLookupSwitchInsn(
                                                Label dflt, int[] keys, Label[] labels) {
                                            lookups.incrementAndGet();
                                        }
                                    };
                                }
                            },
                            0);
        }
        assertTrue(lookups.get() >= 1, "Expected JVM lookupswitch for sparse br_table");
    }

    @Test
    public void dispatchHubThreadingAndColdDmlSplitting() {
        // Dispatch loop with 4 arms + heavy cold arm so both coldDmlSplitting (< 8KB but >
        // inlineLimit) and dispatchHubThreading execute and match interpreter.
        StringBuilder sb = new StringBuilder();
        sb.append("(module (func (export \"run\") (param $pc i32) (param $n i32) (result i32)\n");
        for (int v = 0; v < 24; v++) {
            sb.append("  (local $v").append(v).append(" v128)\n");
        }
        sb.append("  (local $acc i32)\n");
        sb.append("  (loop $dispatch\n");
        sb.append("    (block $done\n");
        sb.append("      (block $a2\n");
        sb.append("        (block $a1\n");
        sb.append("          (block $a0\n");
        sb.append("            (br_table $a0 $a1 $a2 $done (local.get $pc)))\n");
        sb.append("          (local.set $acc (i32.add (local.get $acc) (i32.const 3)))\n");
        sb.append("          (local.set $pc (select (i32.const 1) (i32.const 3)")
                .append(" (i32.gt_s (local.get $n) (i32.const 0))))\n");
        sb.append("          (local.set $n (i32.sub (local.get $n) (i32.const 1)))\n");
        sb.append("          (br $dispatch))\n");
        sb.append("        (local.set $acc (i32.add (local.get $acc) (i32.const 5)))\n");
        sb.append("        (local.set $pc (i32.const 0))\n");
        sb.append("        (br $dispatch))\n");
        // Cold heavy arm > 1500 bytes
        for (int k = 0; k < 300; k++) {
            sb.append("      (local.set $acc (i32.add (local.get $acc) (i32.const 1)))\n");
        }
        sb.append("      (local.set $pc (i32.const 3))\n");
        sb.append("      (br $dispatch))\n");
        sb.append("  )\n");
        sb.append("  (local.get $acc)))\n");

        WasmModule module = Parser.parse(Wat2Wasm.parse(sb.toString()));
        var collector = new ProfileCollector(ProfileCollector.Scope.ALL_FUNCTIONS);
        var profInst =
                Instance.builder(module)
                        .withMachineFactory(
                                MachineFactoryCompiler.builder(module)
                                        .withInterpreterFallback(InterpreterFallback.FAIL)
                                        .withProfileCollector(collector)
                                        .compile())
                        .build();
        assertEquals(123L, profInst.export("run").apply(0, 15)[0]);
        ExecutionProfile profile = collector.snapshot();
        var interp = Instance.builder(module).build();

        // Test coldDmlSplitting below hugeMethodLimit (e.g., 8000 limit, 1100 inlineLimit).
        var dmlOpts =
                MethodSplittingOptions.builder()
                        .withEnabled(true)
                        .withHugeMethodLimit(8000)
                        .withInlineLimit(1100)
                        .withColdDmlSplitting(true)
                        .withDispatchHubThreading(true)
                        .withExecutionProfile(profile)
                        .build();
        var dmlInst =
                Instance.builder(module)
                        .withMachineFactory(
                                MachineFactoryCompiler.builder(module)
                                        .withInterpreterFallback(InterpreterFallback.FAIL)
                                        .withMethodSplitting(dmlOpts)
                                        .compile())
                        .build();
        for (int[] args : new int[][] {{0, 15}, {2, 0}, {1, 6}}) {
            assertArrayEquals(
                    interp.export("run").apply(args[0], args[1]),
                    dmlInst.export("run").apply(args[0], args[1]));
        }

        // Also force hub-threading over smaller chunk budget.
        var hubOpts =
                MethodSplittingOptions.builder()
                        .withEnabled(true)
                        .withHugeMethodLimit(1100)
                        .withDispatchHubThreading(true)
                        .withExecutionProfile(profile)
                        .build();
        var hubInst =
                Instance.builder(module)
                        .withMachineFactory(
                                MachineFactoryCompiler.builder(module)
                                        .withInterpreterFallback(InterpreterFallback.FAIL)
                                        .withMethodSplitting(hubOpts)
                                        .compile())
                        .build();
        for (int[] args : new int[][] {{0, 15}, {2, 0}, {1, 6}}) {
            assertArrayEquals(
                    interp.export("run").apply(args[0], args[1]),
                    hubInst.export("run").apply(args[0], args[1]));
        }
    }

    @Test
    public void endToEndProfileSaveLoadAndBytecodeSizeCaps(@TempDir Path tempDir)
            throws IOException {
        WasmModule module = Parser.parse(Wat2Wasm.parse(WatGenerator.simdSplit(true)));
        var collector = new ProfileCollector(ProfileCollector.Scope.CANDIDATES);
        var profInst =
                Instance.builder(module)
                        .withMachineFactory(
                                MachineFactoryCompiler.builder(module)
                                        .withInterpreterFallback(InterpreterFallback.FAIL)
                                        .withProfileCollector(collector)
                                        .compile())
                        .build();
        long[] expected = Instance.builder(module).build().export("run").apply(0, A, B);
        assertArrayEquals(expected, profInst.export("run").apply(0, A, B));

        Path profilePath = tempDir.resolve("profile.json");
        collector.snapshot().save(profilePath);
        ExecutionProfile loaded = ExecutionProfile.load(profilePath);
        assertNotNull(loaded.function(0));

        var opts =
                MethodSplittingOptions.defaults().toBuilder().withExecutionProfile(loaded).build();
        var pgoInst =
                Instance.builder(module)
                        .withMachineFactory(
                                MachineFactoryCompiler.builder(module)
                                        .withInterpreterFallback(InterpreterFallback.FAIL)
                                        .withMethodSplitting(opts)
                                        .compile())
                        .build();
        assertArrayEquals(expected, pgoInst.export("run").apply(0, A, B));

        Map<String, Integer> sizes = inspectBytecodeSizes(module, opts);
        assertFalse(sizes.isEmpty());
        for (var entry : sizes.entrySet()) {
            if (entry.getKey().startsWith("func_") || entry.getKey().startsWith("chunk_")) {
                assertTrue(
                        entry.getValue() <= 48000,
                        () -> entry.getKey() + " exceeded cold cap: " + entry.getValue());
            }
        }
    }

    @Test
    public void voidResidentHelperLoopReentryAndHubTargetWithSinglePred() {
        // Tests two corner cases together:
        // 1. void-returning function with resident Chunk 0 (voidRegisterPc in trampoline_func_0)
        //    re-entering between Chunk 0 and helper chunks.
        // 2. dispatchHubThreading replicating a hub into a chunk when a hub target ($onlyHub)
        //    has only the hub as predecessor.
        StringBuilder sb = new StringBuilder();
        sb.append("(module\n");
        sb.append("  (global $acc (mut i32) (i32.const 0))\n");
        sb.append("  (func (export \"run\") (param $pc i32) (param $iters i32)\n");
        for (int v = 0; v < 24; v++) {
            sb.append("    (local $v").append(v).append(" v128)\n");
        }
        sb.append("    (loop $L\n");
        sb.append("      (block $done\n");
        sb.append("        (block $onlyHub\n");
        sb.append("          (block $arm1\n");
        sb.append("            (block $arm0\n");
        sb.append("              (br_table $arm0 $arm1 $onlyHub $done (local.get $pc)))\n");
        for (int k = 0; k < 80; k++) {
            sb.append("            (global.set $acc (i32.add (global.get $acc) (i32.const 1)))\n");
        }
        sb.append(
                "            (local.set $pc (select (i32.const 0) (i32.const 3)"
                        + " (i32.gt_s (local.get $iters) (i32.const 0))))\n");
        sb.append("            (local.set $iters (i32.sub (local.get $iters) (i32.const 1)))\n");
        sb.append("            (br $L))\n");
        // Warm arm1 (~1600 B) forces separate non-cold Chunk 1 which replicates hub & exits to
        // Chunk 0
        for (int k = 0; k < 100; k++) {
            sb.append("          (global.set $acc (i32.add (global.get $acc) (i32.const 2)))\n");
        }
        sb.append("          (local.set $pc (i32.const 3))\n");
        sb.append("          (br $L))\n");
        // $onlyHub target (~4000 B) only reached from hub (cold Chunk 2)
        for (int k = 0; k < 250; k++) {
            sb.append("        (global.set $acc (i32.add (global.get $acc) (i32.const 3)))\n");
        }
        sb.append("        (local.set $pc (i32.const 3))\n");
        sb.append("        (br $L))\n");
        sb.append("    )\n");
        sb.append("  )\n");
        sb.append("  (func (export \"acc\") (result i32) (global.get $acc))\n");
        sb.append(")\n");

        WasmModule module = Parser.parse(Wat2Wasm.parse(sb.toString()));
        var collector = new ProfileCollector(ProfileCollector.Scope.ALL_FUNCTIONS);
        var profInst =
                Instance.builder(module)
                        .withMachineFactory(
                                MachineFactoryCompiler.builder(module)
                                        .withInterpreterFallback(InterpreterFallback.FAIL)
                                        .withProfileCollector(collector)
                                        .compile())
                        .build();
        profInst.export("run").apply(0, 25);
        profInst.export("run").apply(1, 0);

        var opts =
                MethodSplittingOptions.builder()
                        .withEnabled(true)
                        .withHugeMethodLimit(2600)
                        .withResidentHotChunk(true)
                        .withDispatchHubThreading(true)
                        // The hot arm makes 160 global accesses (~17 KB of C2 inline demand), so
                        // the default inline budget would split it further; this test is about
                        // the resident/hub corner case, not inline budgeting.
                        .withInlineLimit(0)
                        .withExecutionProfile(collector.snapshot())
                        .build();
        var splitFactory =
                MachineFactoryCompiler.builder(module)
                        .withInterpreterFallback(InterpreterFallback.FAIL)
                        .withMethodSplitting(opts)
                        .compile();

        for (int[] args : new int[][] {{0, 10}, {1, 0}, {2, 0}, {0, 1}}) {
            var expectedInst = Instance.builder(module).build();
            var actualInst = Instance.builder(module).withMachineFactory(splitFactory).build();
            expectedInst.export("run").apply(args[0], args[1]);
            actualInst.export("run").apply(args[0], args[1]);
            assertArrayEquals(
                    expectedInst.export("acc").apply(),
                    actualInst.export("acc").apply(),
                    "void resident + hub args=" + java.util.Arrays.toString(args));
        }

        var methods = inspectBytecodeSizes(module, opts);
        assertTrue(
                methods.keySet().stream().anyMatch(m -> m.startsWith("trampoline_")),
                () -> "Expected resident trampoline helper for void fn: " + methods.keySet());
    }

    @Test
    public void defaultsFollowHotSpotLimits() {
        var d = MethodSplittingOptions.defaults();
        assertEquals(8000, d.coldChunkLimit());
        assertEquals(7000, d.inlineLimit());
        assertTrue(d.dispatchHubThreading());
        assertTrue(d.coldExitSharing());
        assertFalse(
                d.cacheKeySuffix()
                        .equals(d.toBuilder().withColdExitSharing(false).build().cacheKeySuffix()));
    }

    @Test
    public void coldExitSharingMatchesInterpreterAndKeepsHotPathTogether() {
        int arms = 40;
        WasmModule module = dispatchLoopModule(arms);
        var collector = new ProfileCollector(ProfileCollector.Scope.ALL_FUNCTIONS);
        var profInst =
                Instance.builder(module)
                        .withMachineFactory(
                                MachineFactoryCompiler.builder(module)
                                        .withInterpreterFallback(InterpreterFallback.FAIL)
                                        .withProfileCollector(collector)
                                        .compile())
                        .build();
        profInst.export("run").apply(0, 200);
        ExecutionProfile profile = collector.snapshot();

        var interp = Instance.builder(module).build();
        Map<Boolean, Map<String, Integer>> layouts = new LinkedHashMap<>();
        for (boolean sharing : new boolean[] {false, true}) {
            var opts =
                    MethodSplittingOptions.builder()
                            .withEnabled(true)
                            .withHugeMethodLimit(1500)
                            .withColdExitSharing(sharing)
                            .withExecutionProfile(profile)
                            .build();
            var inst =
                    Instance.builder(module)
                            .withMachineFactory(
                                    MachineFactoryCompiler.builder(module)
                                            .withInterpreterFallback(InterpreterFallback.FAIL)
                                            .withMethodSplitting(opts)
                                            .compile())
                            .build();
            for (int pc = 0; pc <= arms; pc++) {
                for (int n : new int[] {0, 5}) {
                    assertArrayEquals(
                            interp.export("run").apply(pc, n),
                            inst.export("run").apply(pc, n),
                            "sharing=" + sharing + " pc=" + pc + " n=" + n);
                }
            }
            var methods = inspectBytecodeSizes(module, opts);
            Map<String, Integer> funcMethods = new LinkedHashMap<>();
            methods.forEach(
                    (name, size) -> {
                        if (name.endsWith("func_0")) {
                            funcMethods.put(name, size);
                        }
                    });
            layouts.put(sharing, funcMethods);
        }
        // Without sharing, the 38 exit-specific store stubs inflate the hot chunk's price so the
        // loop exit is pushed into an extra hot chunk (the i8080 hub-isolation effect in small).
        // With sharing the whole hot path fits one chunk, which then becomes resident in func_0.
        assertTrue(
                layouts.get(false).containsKey("chunk0_func_0"),
                () -> "expected a non-resident hot chunk without sharing: " + layouts);
        assertTrue(
                layouts.get(true).containsKey("trampoline_func_0")
                        && !layouts.get(true).containsKey("chunk0_func_0")
                        && layouts.get(true).size() < layouts.get(false).size(),
                () -> "expected a resident, less fragmented layout with sharing: " + layouts);
    }

    /**
     * Dispatch loop over {@code arms} arms writing 8 different locals; a profile of {@code
     * run(0, 200)} only exercises the looping arms 0 and 1, so the other hub exits are cold.
     */
    private static WasmModule dispatchLoopModule(int arms) {
        StringBuilder sb = new StringBuilder();
        sb.append("(module (func (export \"run\") (param $pc i32) (param $n i32) (result i32)\n");
        for (int v = 0; v < 8; v++) {
            sb.append("  (local $l").append(v).append(" i32)\n");
        }
        appendUnusedSlotLocals(sb);
        sb.append("  (loop $L\n");
        sb.append("    (block $done\n");
        for (int k = arms - 1; k >= 0; k--) {
            sb.append("    (block $t").append(k).append("\n");
        }
        sb.append("      (br_table");
        for (int k = 0; k < arms; k++) {
            sb.append(" $t").append(k);
        }
        sb.append(" $done (local.get $pc)))\n");
        for (int k = 0; k < arms; k++) {
            String l = "$l" + (k % 8);
            for (int r = 0; r < 6; r++) {
                sb.append("      (local.set ")
                        .append(l)
                        .append(" (i32.add (local.get ")
                        .append(l)
                        .append(") (i32.const ")
                        .append(k * 7 + r + 1)
                        .append(")))\n");
            }
            if (k < 2) {
                sb.append("      (local.set $pc (select (i32.and (local.get $n) (i32.const 1))")
                        .append(" (i32.const ")
                        .append(arms)
                        .append(")")
                        .append(" (i32.gt_s (local.get $n) (i32.const 0))))\n");
                sb.append("      (local.set $n (i32.sub (local.get $n) (i32.const 1)))\n");
                sb.append("      (br $L))\n");
            } else {
                // Cold arms only need $l0 and their own local, so each exit from the hot chunk
                // has its own (smaller) store set unless it shares the union tail.
                sb.append("      (return (i32.add (local.get $l0) (local.get ")
                        .append(l)
                        .append("))))\n");
            }
        }
        sb.append("  )\n");
        sb.append("  (i32.add (i32.add (i32.add (local.get $l0) (local.get $l1))");
        sb.append(" (i32.add (local.get $l2) (local.get $l3)))");
        sb.append(" (i32.add (i32.add (local.get $l4) (local.get $l5))");
        sb.append(" (i32.add (local.get $l6) (local.get $l7))))))\n");

        return Parser.parse(Wat2Wasm.parse(sb.toString()));
    }

    @Test
    public void decisionReportRecordsPlannerFallbackAndHotFootprint(@TempDir Path tempDir)
            throws IOException {
        WasmModule module = dispatchLoopModule(40);
        var collector = new ProfileCollector(ProfileCollector.Scope.ALL_FUNCTIONS);
        Instance.builder(module)
                .withMachineFactory(
                        MachineFactoryCompiler.builder(module)
                                .withInterpreterFallback(InterpreterFallback.FAIL)
                                .withProfileCollector(collector)
                                .compile())
                .build()
                .export("run")
                .apply(0, 200);
        ExecutionProfile profile = collector.snapshot();
        Path report = tempDir.resolve("nested/split-report.jsonl");
        String previous = System.getProperty(Compiler.METHOD_SPLIT_REPORT_PROPERTY);
        System.setProperty(Compiler.METHOD_SPLIT_REPORT_PROPERTY, report.toString());
        var errBytes = new java.io.ByteArrayOutputStream();
        var prevErr = System.err;
        System.setErr(
                new java.io.PrintStream(errBytes, true, java.nio.charset.StandardCharsets.UTF_8));
        try {
            for (ExecutionProfile p : new ExecutionProfile[] {profile, null}) {
                var opts =
                        MethodSplittingOptions.builder()
                                .withEnabled(true)
                                .withHugeMethodLimit(1500)
                                .withExecutionProfile(p)
                                .build();
                MachineFactoryCompiler.builder(module)
                        .withInterpreterFallback(InterpreterFallback.FAIL)
                        .withMethodSplitting(opts)
                        .compile();
            }
            // Trigger a real PGO -> structural-trampoline fallback: >8 KB total with ~1.1 KB
            // basic blocks and a 700 B PGO chunk limit, so every PGO rung overruns its cap while
            // the structural trampoline still splits cleanly under the 8 KB JVM limit.
            WasmModule fallbackMod = largeBlocksModule(12, 110, true, null);
            MachineFactoryCompiler.builder(fallbackMod)
                    .withInterpreterFallback(InterpreterFallback.WARN)
                    .withMethodSplitting(
                            MethodSplittingOptions.builder()
                                    .withEnabled(true)
                                    .withHugeMethodLimit(700)
                                    .build())
                    .compile();
            // Trigger a direct split with a custom function name containing JSON-escaped chars.
            WasmModule directMod = largeBlocksModule(12, 30, false, "f\"a\\b");
            MachineFactoryCompiler.builder(directMod)
                    .withInterpreterFallback(InterpreterFallback.WARN)
                    .withMethodSplitting(
                            MethodSplittingOptions.builder()
                                    .withEnabled(true)
                                    .withHugeMethodLimit(1200)
                                    .build())
                    .compile();
        } finally {
            System.setErr(prevErr);
            if (previous == null) {
                System.clearProperty(Compiler.METHOD_SPLIT_REPORT_PROPERTY);
            } else {
                System.setProperty(Compiler.METHOD_SPLIT_REPORT_PROPERTY, previous);
            }
        }
        var lines = java.nio.file.Files.readAllLines(report);
        assertEquals(4, lines.size(), () -> "one decision per compile: " + lines);
        String profiled = lines.get(0);
        String blind = lines.get(1);
        String fallbackLine = lines.get(2);
        String directLine = lines.get(3);
        // The frame-based PGO trampoline planned both; neither fell back to the structural
        // splitter (a silent fallback hid the cold-rung bug, pgo-splitting plan 8.16).
        for (String line : new String[] {profiled, blind}) {
            assertTrue(line.contains("\"planner\":\"trampoline\""), line);
            assertTrue(line.contains("\"fallback\":null"), line);
            assertFalse(line.contains("\"rung\":-1"), line);
            assertTrue(line.contains("\"chunk_bytes\":["), line);
        }
        assertTrue(profiled.contains("\"profiled\":true"), profiled);
        assertTrue(blind.contains("\"profiled\":false"), blind);
        assertTrue(blind.contains("\"hot_footprint\":-1"), blind);
        int footprint = jsonInt(profiled, "hot_footprint");
        int bytes = jsonInt(profiled, "bytes");
        // Two of 40 arms run: the hot code is a small part of the function.
        assertTrue(footprint > 0 && footprint < bytes / 2, profiled);

        // Structural fallback records planner, rung=-1, per-rung est/emitted>cap reasons, and
        // stderr Info: diagnostics.
        assertTrue(fallbackLine.contains("\"planner\":\"structural-trampoline\""), fallbackLine);
        assertTrue(fallbackLine.contains("\"rung\":-1"), fallbackLine);
        assertTrue(fallbackLine.contains("\"fallback\":\"rung 636:"), fallbackLine);
        assertTrue(fallbackLine.contains("est "), fallbackLine);
        assertTrue(fallbackLine.contains("emitted "), fallbackLine);
        assertTrue(fallbackLine.contains(">700"), fallbackLine);
        assertTrue(fallbackLine.contains("\"chunk_bytes\":["), fallbackLine);
        String stderr = errBytes.toString(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(
                stderr.contains("structural-trampoline")
                        && stderr.contains("The PGO trampoline did not fit: rung 636:"),
                stderr);

        // Direct split records planner="direct", rung=-1, fallback=null, chunk_bytes, and escaped
        // function name.
        assertTrue(directLine.contains("\"planner\":\"direct\""), directLine);
        assertTrue(directLine.contains("\"name\":\"f\\\"a\\\\b\""), directLine);
        assertTrue(directLine.contains("\"rung\":-1"), directLine);
        assertTrue(directLine.contains("\"fallback\":null"), directLine);
        assertTrue(directLine.contains("\"chunk_bytes\":["), directLine);
    }

    private static WasmModule largeBlocksModule(
            int blocks, int addsPerBlock, boolean forceTrampoline, String func0Name) {
        StringBuilder sb = new StringBuilder();
        sb.append("(module (func (export \"run\") (param $x i32) (result i32)\n");
        sb.append("  (local $acc i32)\n");
        if (forceTrampoline) {
            appendUnusedSlotLocals(sb);
        }
        sb.append("  (local.set $acc (local.get $x))\n");
        for (int b = 0; b < blocks; b++) {
            sb.append("  (if (i32.gt_s (local.get $acc) (i32.const ")
                    .append(-100000 - b)
                    .append(")) (then\n");
            for (int k = 0; k < addsPerBlock; k++) {
                sb.append("    (local.set $acc (i32.add (local.get $acc) (i32.const ")
                        .append(b * addsPerBlock + k + 1)
                        .append(")))\n");
            }
            sb.append("  ))\n");
        }
        sb.append("  (local.get $acc)))\n");
        byte[] wasm = Wat2Wasm.parse(sb.toString());
        if (func0Name != null) {
            byte[] nameBytes = func0Name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            // Wasm custom section "name" (id 0), subsection 1 (function names): 1 entry, func 0.
            int subLen = 1 + 1 + 1 + nameBytes.length;
            int secLen = 1 + 4 + 1 + 1 + subLen;
            var out = new java.io.ByteArrayOutputStream(wasm.length + 2 + secLen);
            out.write(wasm, 0, wasm.length);
            out.write(0x00);
            out.write(secLen);
            out.write(4);
            out.write('n');
            out.write('a');
            out.write('m');
            out.write('e');
            out.write(0x01);
            out.write(subLen);
            out.write(0x01);
            out.write(0x00);
            out.write(nameBytes.length);
            out.write(nameBytes, 0, nameBytes.length);
            wasm = out.toByteArray();
        }
        return Parser.parse(wasm);
    }

    private static int jsonInt(String line, String key) {
        var m = java.util.regex.Pattern.compile("\"" + key + "\":(-?\\d+)").matcher(line);
        assertTrue(m.find(), () -> key + " in " + line);
        return Integer.parseInt(m.group(1));
    }

    @Test
    public void everyChunkStaysBelow32KbEvenWithLargeColdLimit() {
        // ~40 KB of observed-cold if-bodies between hot condition checks: with a 60 KB cold
        // limit they used to be packed into one multi-entry cold chunk over 32 KB.
        StringBuilder sb = new StringBuilder();
        sb.append("(module (func (export \"run\") (param $flag i32) (param $x i32) (result i32)\n");
        sb.append("  (local $acc i32)\n");
        appendUnusedSlotLocals(sb);
        sb.append("  (local.set $acc (local.get $x))\n");
        for (int b = 0; b < 300; b++) {
            sb.append("  (if (i32.eq (local.get $flag) (i32.const ")
                    .append(b % 7 + 1)
                    .append(")) (then\n");
            for (int k = 0; k < 20; k++) {
                sb.append("    (local.set $acc (i32.add (local.get $acc) (i32.const ")
                        .append(b * 20 + k)
                        .append(")))\n");
            }
            sb.append("  ))\n");
        }
        sb.append("  (local.get $acc)))\n");

        WasmModule module = Parser.parse(Wat2Wasm.parse(sb.toString()));
        var collector = new ProfileCollector(ProfileCollector.Scope.ALL_FUNCTIONS);
        var profInst =
                Instance.builder(module)
                        .withMachineFactory(
                                MachineFactoryCompiler.builder(module)
                                        .withInterpreterFallback(InterpreterFallback.FAIL)
                                        .withProfileCollector(collector)
                                        .compile())
                        .build();
        profInst.export("run").apply(0, 1);

        var opts =
                MethodSplittingOptions.builder()
                        .withEnabled(true)
                        .withColdChunkLimit(60000)
                        .withExecutionProfile(collector.snapshot())
                        .build();
        var methods = inspectBytecodeSizes(module, opts);
        int total =
                methods.entrySet().stream()
                        .filter(e -> e.getKey().endsWith("func_0"))
                        .mapToInt(Map.Entry::getValue)
                        .sum();
        assertTrue(total > 36000, () -> "test function too small: " + methods);
        for (var e : methods.entrySet()) {
            assertTrue(e.getValue() <= 32000, () -> "method over 32 KB: " + e);
        }

        var interp = Instance.builder(module).build();
        var inst =
                Instance.builder(module)
                        .withMachineFactory(
                                MachineFactoryCompiler.builder(module)
                                        .withInterpreterFallback(InterpreterFallback.FAIL)
                                        .withMethodSplitting(opts)
                                        .compile())
                        .build();
        for (int flag = 0; flag <= 7; flag++) {
            assertArrayEquals(
                    interp.export("run").apply(flag, 3), inst.export("run").apply(flag, 3));
        }
    }

    @Test
    public void residentHotLoopWorksWithSmallAndLargePrologues() {
        // Build a function with a non-trivial entry prologue before the hot loop, plus a cold arm
        // after the loop so resident mode triggers even when block 0 cannot fit inside Chunk 0.
        for (int prologueAdds : new int[] {4, 180}) {
            StringBuilder sb = new StringBuilder();
            sb.append(
                    "(module (func (export \"run\") (param $n i32) (param $cold i32) (result"
                            + " i32)\n");
            sb.append("  (local $acc i32)\n");
            sb.append("  (local $i i32)\n");
            appendUnusedSlotLocals(sb);
            sb.append("  (local.set $acc (local.get $n))\n");
            for (int k = 0; k < prologueAdds; k++) {
                sb.append("  (local.set $acc (i32.add (local.get $acc) (i32.const ")
                        .append((k % 7) + 1)
                        .append(")))\n");
            }
            sb.append("  (loop $L\n");
            sb.append("    (local.set $acc (i32.add (local.get $acc) (local.get $i)))\n");
            sb.append("    (local.set $i (i32.add (local.get $i) (i32.const 1)))\n");
            sb.append("    (br_if $L (i32.lt_s (local.get $i) (local.get $n)))\n");
            sb.append("  )\n");
            sb.append("  (if (local.get $cold) (then\n");
            for (int k = 0; k < 150; k++) {
                sb.append("    (local.set $acc (i32.add (local.get $acc) (i32.const 3)))\n");
            }
            sb.append("  ))\n");
            sb.append("  (local.get $acc)))\n");

            WasmModule module = Parser.parse(Wat2Wasm.parse(sb.toString()));
            var collector = new ProfileCollector(ProfileCollector.Scope.ALL_FUNCTIONS);
            var profInst =
                    Instance.builder(module)
                            .withMachineFactory(
                                    MachineFactoryCompiler.builder(module)
                                            .withInterpreterFallback(InterpreterFallback.FAIL)
                                            .withProfileCollector(collector)
                                            .compile())
                            .build();
            profInst.export("run").apply(50, 0);

            var opts =
                    MethodSplittingOptions.builder()
                            .withEnabled(true)
                            .withHugeMethodLimit(1200)
                            .withResidentHotChunk(true)
                            .withExecutionProfile(collector.snapshot())
                            .build();
            var splitFactory =
                    MachineFactoryCompiler.builder(module)
                            .withInterpreterFallback(InterpreterFallback.FAIL)
                            .withMethodSplitting(opts)
                            .compile();
            var interp = Instance.builder(module).build();
            var actual = Instance.builder(module).withMachineFactory(splitFactory).build();
            for (int[] args : new int[][] {{0, 0}, {10, 0}, {50, 0}, {5, 1}}) {
                assertArrayEquals(
                        interp.export("run").apply(args[0], args[1]),
                        actual.export("run").apply(args[0], args[1]),
                        "prologueAdds="
                                + prologueAdds
                                + " args="
                                + java.util.Arrays.toString(args));
            }
            var methods = inspectBytecodeSizes(module, opts);
            assertTrue(
                    methods.containsKey("trampoline_func_0")
                            && !methods.containsKey("chunk0_func_0"),
                    () ->
                            "Expected resident hot loop for prologueAdds="
                                    + prologueAdds
                                    + ": "
                                    + methods.keySet());
        }
    }

    @Test
    public void handlerGranularHotChunksProducesSingleEntryHotHandlers() {
        int arms = 14;
        StringBuilder sb = new StringBuilder();
        sb.append("(module (memory 1)\n");
        sb.append("  (func (export \"run\") (param $pc i32) (param $n i32) (result i32)\n");
        sb.append("    (local $acc i32)\n");
        appendUnusedSlotLocals(sb);
        sb.append("    (loop $L\n");
        sb.append("      (block $done\n");
        for (int k = arms - 1; k >= 0; k--) {
            sb.append("      (block $t").append(k).append("\n");
        }
        sb.append("        (br_table");
        for (int k = 0; k < arms; k++) {
            sb.append(" $t").append(k);
        }
        sb.append(" $done (local.get $pc)))\n");
        for (int k = 0; k < arms; k++) {
            // Each arm touches memory so its inline demand exceeds a shared chunk budget, forcing
            // dedicated handler chunks when handlerGranularHotChunks is enabled.
            for (int r = 0; r < 10; r++) {
                sb.append("      (i32.store (i32.const ")
                        .append((k * 10 + r) * 4)
                        .append(") (i32.add (local.get $acc) (i32.const ")
                        .append(r + 1)
                        .append(")))\n");
                sb.append("      (local.set $acc (i32.add (local.get $acc) (i32.load (i32.const ")
                        .append((k * 10 + r) * 4)
                        .append("))))\n");
            }
            if (k < 6) {
                sb.append(
                        "      (local.set $pc (select (i32.rem_u (i32.add (local.get $pc)"
                            + " (i32.const 1)) (i32.const 6)) (i32.const 14) (i32.gt_s (local.get"
                            + " $n) (i32.const 0))))\n");
                sb.append("      (local.set $n (i32.sub (local.get $n) (i32.const 1)))\n");
                sb.append("      (br $L))\n");
            } else {
                sb.append("      (return (local.get $acc)))\n");
            }
        }
        sb.append("    )\n");
        sb.append("    (local.get $acc)))\n");

        WasmModule module = Parser.parse(Wat2Wasm.parse(sb.toString()));
        var collector = new ProfileCollector(ProfileCollector.Scope.ALL_FUNCTIONS);
        var profInst =
                Instance.builder(module)
                        .withMachineFactory(
                                MachineFactoryCompiler.builder(module)
                                        .withInterpreterFallback(InterpreterFallback.FAIL)
                                        .withProfileCollector(collector)
                                        .compile())
                        .build();
        profInst.export("run").apply(0, 120);

        var opts =
                MethodSplittingOptions.builder()
                        .withEnabled(true)
                        .withHugeMethodLimit(2500)
                        .withInlineLimit(2500)
                        .withHandlerGranularHotChunks(true)
                        .withExecutionProfile(collector.snapshot())
                        .build();
        var compiled =
                Compiler.builder(module)
                        .withInterpreterFallback(InterpreterFallback.FAIL)
                        .withMethodSplitting(opts)
                        .build()
                        .compile();
        int singleEntryChunks = 0;
        for (byte[] bytes : compiled.classBytes().values()) {
            final int[] count = {0};
            new ClassReader(bytes)
                    .accept(
                            new ClassVisitor(Opcodes.ASM9) {
                                @Override
                                public MethodVisitor visitMethod(
                                        int access,
                                        String name,
                                        String descriptor,
                                        String signature,
                                        String[] exceptions) {
                                    // Single-entry chunks take 3 args (long[], Memory, Instance),
                                    // whereas multi-entry chunks append int localEntry.
                                    if (name.startsWith("chunk")
                                            && name.endsWith("_func_0")
                                            && !descriptor.contains("I)")) {
                                        count[0]++;
                                    }
                                    return null;
                                }
                            },
                            ClassReader.SKIP_CODE);
            singleEntryChunks += count[0];
        }
        int totalSingleEntryChunks = singleEntryChunks;
        assertTrue(
                totalSingleEntryChunks >= 2,
                () ->
                        "Expected multiple single-entry handler chunks, got "
                                + totalSingleEntryChunks);

        var splitFactory =
                MachineFactoryCompiler.builder(module)
                        .withInterpreterFallback(InterpreterFallback.FAIL)
                        .withMethodSplitting(opts)
                        .compile();
        var interp = Instance.builder(module).build();
        var actual = Instance.builder(module).withMachineFactory(splitFactory).build();
        for (int pc = 0; pc < arms; pc++) {
            assertArrayEquals(
                    interp.export("run").apply(pc, 12),
                    actual.export("run").apply(pc, 12),
                    "pc=" + pc);
        }
    }

    /**
     * Unused i64 locals push the function past the direct splitter's 255 parameter slots, forcing
     * the frame-based trampoline splitter (the one with exit store-backs and cold packing).
     */
    private static void appendUnusedSlotLocals(StringBuilder sb) {
        for (int v = 0; v < 130; v++) {
            sb.append("  (local $u").append(v).append(" i64)\n");
        }
    }

    private static Map<String, Integer> inspectBytecodeSizes(
            WasmModule module, MethodSplittingOptions opts) {
        var result =
                Compiler.builder(module)
                        .withInterpreterFallback(InterpreterFallback.FAIL)
                        .withMethodSplitting(opts)
                        .build()
                        .compile();
        Map<String, Integer> sizes = new LinkedHashMap<>();
        for (byte[] bytes : result.classBytes().values()) {
            new ClassReader(bytes)
                    .accept(
                            new ClassVisitor(Opcodes.ASM9) {
                                @Override
                                public MethodVisitor visitMethod(
                                        int access,
                                        String name,
                                        String descriptor,
                                        String signature,
                                        String[] exceptions) {
                                    return new MethodByteCounter(name, sizes);
                                }
                            },
                            0);
        }
        return sizes;
    }

    private static final class MethodByteCounter extends MethodVisitor {
        private final String name;
        private final Map<String, Integer> out;
        private int size;

        MethodByteCounter(String name, Map<String, Integer> out) {
            super(Opcodes.ASM9);
            this.name = name;
            this.out = out;
        }

        @Override
        public void visitInsn(int opcode) {
            size += 1;
        }

        @Override
        public void visitIntInsn(int opcode, int operand) {
            size += (opcode == Opcodes.SIPUSH) ? 3 : 2;
        }

        @Override
        public void visitVarInsn(int opcode, int var) {
            size += (var <= 3) ? 1 : (var > 255 ? 4 : 2);
        }

        @Override
        public void visitTypeInsn(int opcode, String type) {
            size += 3;
        }

        @Override
        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            size += 3;
        }

        @Override
        public void visitMethodInsn(
                int opcode, String owner, String name, String descriptor, boolean isInterface) {
            size += isInterface ? 5 : 3;
        }

        @Override
        public void visitInvokeDynamicInsn(
                String name, String descriptor, Handle bootstrapMethod, Object... args) {
            size += 5;
        }

        @Override
        public void visitJumpInsn(int opcode, Label label) {
            size += 3;
        }

        @Override
        public void visitLdcInsn(Object value) {
            size += (value instanceof Long || value instanceof Double) ? 3 : 2;
        }

        @Override
        public void visitIincInsn(int var, int increment) {
            size += (var > 255 || increment > 127 || increment < -128) ? 6 : 3;
        }

        @Override
        public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) {
            size += 16 + labels.length * 4;
        }

        @Override
        public void visitLookupSwitchInsn(Label dflt, int[] keys, Label[] labels) {
            size += 12 + labels.length * 8;
        }

        @Override
        public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
            size += 4;
        }

        @Override
        public void visitEnd() {
            out.merge(name, size, Math::max);
        }
    }
}
