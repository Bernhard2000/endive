package run.endive.testing;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.commons.CodeSizeEvaluator;
import run.endive.compiler.InterpreterFallback;
import run.endive.compiler.internal.ClassLoadingCollector;
import run.endive.compiler.internal.Compiler;
import run.endive.corpus.WatGenerator;
import run.endive.runtime.Instance;
import run.endive.tools.wasm.Wat2Wasm;
import run.endive.wasm.Parser;

public class DirectSplitSwitchTest {

    @Test
    public void largeDirectSwitchFitsWithTheSameResultsAsTheInterpreter() {
        int limit = 8000;
        assumeTrue(Integer.getInteger("endive.hugeMethodLimit", limit) == limit);
        int cases = 900;
        var module = Parser.parse(Wat2Wasm.parse(WatGenerator.directSplitSwitch(cases)));
        var result =
                Compiler.builder(module)
                        .withMethodSplitting(true)
                        .withInterpreterFallback(InterpreterFallback.FAIL)
                        .build()
                        .compile();
        var sizes = new HashMap<String, Integer>();
        for (byte[] bytes : result.classBytes().values()) {
            readSplitSizes(bytes, sizes);
        }
        assertTrue(sizes.containsKey("func_0"), sizes::toString);
        for (var entry : sizes.entrySet()) {
            assertTrue(entry.getValue() <= limit, entry::toString);
        }
        assertTrue(sizes.keySet().stream().anyMatch(name -> name.startsWith("switch")));

        var collector = (ClassLoadingCollector) result.collector();
        try (var interpreted = Instance.builder(module).build();
                var compiled =
                        Instance.builder(module)
                                .withMachineFactory(collector.machineFactory())
                                .build()) {
            var expected = interpreted.export("run");
            var actual = compiled.export("run");
            for (int selector = -1; selector <= cases + 1; selector++) {
                long argument = 0x0102_0304_0506_0708L;
                assertArrayEquals(
                        expected.apply(selector, argument),
                        actual.apply(selector, argument),
                        "selector " + selector);
            }
        }
    }

    private static void readSplitSizes(byte[] bytes, Map<String, Integer> sizes) {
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
                                if (name.equals("func_0")
                                        || name.startsWith("switch")
                                        || name.startsWith("chunk")) {
                                    return new CodeSizeEvaluator(null) {
                                        @Override
                                        public void visitEnd() {
                                            sizes.put(name, getMaxSize());
                                        }
                                    };
                                }
                                return null;
                            }
                        },
                        ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    }
}
