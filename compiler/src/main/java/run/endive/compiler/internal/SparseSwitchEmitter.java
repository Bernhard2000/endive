package run.endive.compiler.internal;

import static org.objectweb.asm.Type.INT_TYPE;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.objectweb.asm.Label;
import org.objectweb.asm.commons.InstructionAdapter;

/**
 * Lowers sparse {@code br_table} ({@link CompilerOpCode#SWITCH}) instructions to JVM {@code
 * lookupswitch}, optionally peeling 1&ndash;3 dominant hot cases when PGO edge counts are present.
 */
final class SparseSwitchEmitter {

    private static final int MIN_TABLE_ENTRIES = 32;
    private static final int MAX_PEELED_CASES = 3;

    private SparseSwitchEmitter() {}

    /**
     * Returns true when {@code ins} is a sparse {@code SWITCH} whose {@code lookupswitch} encoding
     * is strictly smaller than a dense {@code tableswitch}.
     */
    static boolean shouldLower(CompilerInstruction ins) {
        if (ins.opcode() != CompilerOpCode.SWITCH) {
            return false;
        }
        int n = ins.operandCount() - 1;
        if (n < MIN_TABLE_ENTRIES) {
            return false;
        }
        long defaultTarget = ins.operand(n);
        int nonDefault = 0;
        for (int i = 0; i < n; i++) {
            if (ins.operand(i) != defaultTarget) {
                nonDefault++;
            }
        }
        // tableswitch: 16 + 4*n; lookupswitch: 12 + 8*nonDefault
        return nonDefault * 2 + 4 < n;
    }

    /**
     * Emits a sparse {@code SWITCH} as optional hot-case {@code if_icmpeq} peels followed by a
     * sorted {@code lookupswitch}. {@code targetResolver} maps a Wasm target label id to the ASM
     * {@link Label} to jump to (either the in-chunk label or a cross-chunk transition stub).
     */
    static void emit(
            CompilerInstruction ins,
            Map<Long, Long> targetCounts,
            java.util.function.LongFunction<Label> targetResolver,
            InstructionAdapter asm) {
        int n = ins.operandCount() - 1;
        long defaultTarget = ins.operand(n);

        // Collect all non-default (key, targetLabelId) pairs, plus frequency per targetLabelId.
        List<int[]> keyTargets = new ArrayList<>();
        Map<Long, Integer> labelOccurrences = new java.util.HashMap<>();
        for (int i = 0; i < n; i++) {
            long target = ins.operand(i);
            if (target != defaultTarget) {
                keyTargets.add(new int[] {i, -1});
                labelOccurrences.merge(target, 1, Integer::sum);
            }
        }

        // Optionally peel up to MAX_PEELED_CASES unique-target hot keys when profile counts exist.
        boolean[] peeled = new boolean[n];
        if (targetCounts != null && !targetCounts.isEmpty() && !keyTargets.isEmpty()) {
            long totalNonDefaultWeight = 0;
            for (var e : targetCounts.entrySet()) {
                if (e.getKey() != defaultTarget) {
                    totalNonDefaultWeight += Math.max(0L, e.getValue());
                }
            }
            if (totalNonDefaultWeight > 0) {
                List<Integer> uniqueHotKeys = new ArrayList<>();
                for (int[] kt : keyTargets) {
                    int k = kt[0];
                    long target = ins.operand(k);
                    if (labelOccurrences.getOrDefault(target, 0) == 1
                            && targetCounts.getOrDefault(target, 0L) * 4 >= totalNonDefaultWeight) {
                        uniqueHotKeys.add(k);
                    }
                }
                uniqueHotKeys.sort(
                        Comparator.comparingLong(
                                        (Integer k) ->
                                                targetCounts.getOrDefault(ins.operand(k), 0L))
                                .reversed()
                                .thenComparingInt(k -> k));
                int peelLimit = Math.min(MAX_PEELED_CASES, uniqueHotKeys.size());
                if (peelLimit > 0) {
                    List<Label> hitLabels = new ArrayList<>(peelLimit);
                    List<Long> hitTargets = new ArrayList<>(peelLimit);
                    for (int p = 0; p < peelLimit; p++) {
                        int key = uniqueHotKeys.get(p);
                        peeled[key] = true;
                        Label hit = new Label();
                        hitLabels.add(hit);
                        hitTargets.add(ins.operand(key));
                        asm.dup();
                        asm.iconst(key);
                        asm.ificmpeq(hit);
                    }
                    Label lookupStart = new Label();
                    asm.goTo(lookupStart);
                    for (int p = 0; p < peelLimit; p++) {
                        asm.mark(hitLabels.get(p));
                        asm.pop();
                        asm.goTo(targetResolver.apply(hitTargets.get(p)));
                    }
                    asm.mark(lookupStart);
                }
            }
        }

        // Build remaining sorted keys and ASM labels for lookupswitch.
        int remaining = 0;
        for (int[] kt : keyTargets) {
            if (!peeled[kt[0]]) {
                remaining++;
            }
        }
        Label defaultLabel = targetResolver.apply(defaultTarget);
        if (remaining == 0) {
            asm.pop();
            asm.goTo(defaultLabel);
            return;
        }
        int[] keys = new int[remaining];
        Label[] labels = new Label[remaining];
        int idx = 0;
        for (int[] kt : keyTargets) {
            int k = kt[0];
            if (!peeled[k]) {
                keys[idx] = k;
                labels[idx] = targetResolver.apply(ins.operand(k));
                idx++;
            }
        }
        // keys are already strictly ascending because we iterated i = 0..n-1.
        asm.lookupswitch(defaultLabel, keys, labels);
    }

    /** Utility check that key array is strictly ascending. */
    static boolean isSorted(int[] keys) {
        for (int i = 1; i < keys.length; i++) {
            if (keys[i] <= keys[i - 1]) {
                return false;
            }
        }
        return Arrays.stream(keys).count() >= 0;
    }

    // Keep INT_TYPE referenced cleanly only if needed; avoid unused imports.
    static void popSelector(InstructionAdapter asm) {
        asm.pop();
    }

    static org.objectweb.asm.Type selectorType() {
        return INT_TYPE;
    }
}
