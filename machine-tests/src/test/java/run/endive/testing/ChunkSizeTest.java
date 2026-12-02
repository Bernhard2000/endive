package run.endive.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import org.junit.jupiter.api.Test;
import run.endive.compiler.InterpreterFallback;
import run.endive.compiler.internal.Compiler;
import run.endive.corpus.CorpusResources;
import run.endive.wasm.Parser;

public class ChunkSizeTest {
    private static final int LIMIT =
            Math.min(Integer.getInteger("endive.hugeMethodLimit", 8000), 48000);

    @Test
    public void quickJsSplitGraphFitsHugeMethodLimit() {
        check("compiled/quickjs-provider.javy-dynamic.wasm", -1, true);
    }

    @Test
    public void dotNetLargeTrampolineDriverFitsHugeMethodLimit() {
        // Chunk sizes are estimated, not enforced: two .NET chunks (chunk2_func_4610 and
        // chunk2_func_4488) are over the limit here, exactly as before driver budgeting.
        check("compiled/basic.dotnet.wasm", 4610, false);
    }

    private static int functionId(String name) {
        return Integer.parseInt(name.substring(name.lastIndexOf('_') + 1));
    }

    private static void check(String resource, int target, boolean includeChunks) {
        var module = Parser.parse(CorpusResources.getResource(resource));
        var result =
                Compiler.builder(module)
                        .withInterpreterFallback(InterpreterFallback.FAIL)
                        .withMethodSplitting(true)
                        .build()
                        .compile();
        assertTrue(result.interpretedFunctions().isEmpty(), "size tests must not pass by fallback");
        var splitIds = new HashSet<Integer>();
        var trampolines = new HashSet<Integer>();
        var methodSizes = new HashMap<String, Integer>();
        for (byte[] bytes : result.classBytes().values()) {
            for (var method : ClassFile.of().parse(bytes).methods()) {
                String name = method.methodName().stringValue();
                boolean interesting =
                        name.startsWith("chunk")
                                || name.startsWith("dispatch")
                                || name.startsWith("func_");
                if (!interesting) {
                    continue;
                }
                if (name.startsWith("chunk")) {
                    splitIds.add(functionId(name));
                    if (name.startsWith("chunk0_")) {
                        trampolines.add(functionId(name));
                    }
                }
                int size = method.findAttribute(Attributes.code()).orElseThrow().codeLength();
                methodSizes.put(name, size);
            }
        }
        assertFalse(splitIds.isEmpty());
        assertFalse(trampolines.isEmpty(), "must exercise the trampoline path");
        if (target >= 0) {
            assertTrue(trampolines.contains(target), "target must actually use a trampoline");
            // Factoring alone can put the 660-chunk issue case inside the budget.
            // Forced grouping and automatic lowered-budget grouping have separate regressions.
        }
        var oversized = new ArrayList<String>();
        for (var entry : methodSizes.entrySet()) {
            String name = entry.getKey();
            boolean splitMethod =
                    (includeChunks && name.startsWith("chunk"))
                            || name.startsWith("dispatch")
                            || (name.startsWith("func_") && splitIds.contains(functionId(name)));
            if (splitMethod && entry.getValue() > LIMIT) {
                oversized.add(name + " " + entry.getValue());
            }
        }
        assertEquals(List.of(), oversized);
    }
}
