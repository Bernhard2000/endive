package run.endive.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import run.endive.compiler.ExecutionProfile;
import run.endive.compiler.InterpreterFallback;
import run.endive.compiler.MachineFactoryCompiler;
import run.endive.compiler.ProfileCollector;
import run.endive.corpus.WatGenerator;
import run.endive.runtime.Instance;
import run.endive.wabt.Wat2Wasm;
import run.endive.wasm.Parser;

/** Tests pure-Endive block and edge profile collection, JSON round-trip, and auto-splitting. */
public class ProfileCollectorTest {

    @Test
    public void collectsExactLoopBranchAndSwitchCounts() {
        String wat =
                "(module\n"
                        + "  (func (export \"run\") (param $n i32) (param $sel i32) (result i32)\n"
                        + "    (local $i i32) (local $acc i32)\n"
                        + "    (loop $L\n"
                        + "      (block $B2\n"
                        + "        (block $B1\n"
                        + "          (block $B0\n"
                        + "            (br_table $B0 $B1 $B2 (local.get $sel)))\n"
                        + "          (local.set $acc (i32.add (local.get $acc) (i32.const 10)))\n"
                        + "          (br $B2))\n"
                        + "        (local.set $acc (i32.add (local.get $acc) (i32.const 100))))\n"
                        + "      (local.set $i (i32.add (local.get $i) (i32.const 1)))\n"
                        + "      (br_if $L (i32.lt_s (local.get $i) (local.get $n))))\n"
                        + "    (local.get $acc)))";
        var module = Parser.parse(Wat2Wasm.parse(wat));
        var collector = new ProfileCollector(ProfileCollector.Scope.ALL_FUNCTIONS);
        var factory =
                MachineFactoryCompiler.builder(module)
                        .withProfileCollector(collector)
                        .withInterpreterFallback(InterpreterFallback.FAIL)
                        .compile();
        var instance = Instance.builder(module).withMachineFactory(factory).build();

        assertEquals(50L, instance.export("run").apply(5, 0)[0]);
        assertEquals(300L, instance.export("run").apply(3, 1)[0]);
        assertEquals(0L, instance.export("run").apply(2, 2)[0]);

        ExecutionProfile profile = collector.snapshot();
        var fp = profile.function(0);
        assertNotNull(fp);
        assertEquals(3L, fp.entryCount());
        assertEquals(10L, fp.hottestBlockCount());
        long edgeTotal = 0;
        for (int i = 0; i < fp.edgeCountLength(); i++) {
            edgeTotal += fp.edgeCountAt(i);
        }
        assertTrue(edgeTotal >= 10L);

        // JSON serialization round-trip and merge
        String json = profile.toJson();
        ExecutionProfile parsed = ExecutionProfile.fromJson(json);
        assertEquals(fp.entryCount(), parsed.function(0).entryCount());
        assertEquals(fp.hottestBlockCount(), parsed.function(0).hottestBlockCount());

        ExecutionProfile merged = ExecutionProfile.merge(List.of(profile, parsed));
        assertEquals(6L, merged.function(0).entryCount());
        assertEquals(20L, merged.function(0).hottestBlockCount());
    }

    @Test
    public void autoSplitsLargeInstrumentedFunctionDuringProfiling() {
        // WatGenerator.simdSplit(true) exceeds 8 KB and requires trampoline splitting.
        var module = Parser.parse(Wat2Wasm.parse(WatGenerator.simdSplit(true)));
        var collector = new ProfileCollector(ProfileCollector.Scope.CANDIDATES);
        var factory =
                MachineFactoryCompiler.builder(module)
                        .withProfileCollector(collector)
                        .withInterpreterFallback(InterpreterFallback.FAIL)
                        .compile();
        var instance = Instance.builder(module).withMachineFactory(factory).build();
        long[] unsplit = Instance.builder(module).build().export("run").apply(0, 11L, 22L);
        long[] profiled = instance.export("run").apply(0, 11L, 22L);
        org.junit.jupiter.api.Assertions.assertArrayEquals(unsplit, profiled);

        ExecutionProfile profile = collector.snapshot();
        var fp = profile.function(0);
        assertNotNull(fp);
        assertEquals(1L, fp.entryCount());
        assertTrue(fp.hottestBlockCount() >= 1L);
    }

    @Test
    public void mergeRejectsDifferentDigests() {
        var p1 = new ExecutionProfile("digestA", java.util.Map.of());
        var p2 = new ExecutionProfile("digestB", java.util.Map.of());
        assertThrows(IllegalArgumentException.class, () -> ExecutionProfile.merge(List.of(p1, p2)));
    }
}
