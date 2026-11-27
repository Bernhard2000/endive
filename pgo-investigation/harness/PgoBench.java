import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;
import run.endive.compiler.MachineFactoryCompiler;
import run.endive.runtime.ExportFunction;
import run.endive.runtime.ImportValues;
import run.endive.runtime.Instance;
import run.endive.runtime.Machine;
import run.endive.wasi.WasiOptions;
import run.endive.wasi.WasiPreview1;
import run.endive.wasm.Parser;
import run.endive.wasm.WasmModule;

/**
 * Investigation harness (2026-11-26). Usage:
 *   PgoBench <wasm> <mode> <warmup> <reps> [-- guest args...]
 * mode: unsplit | blind | pgo | profile
 *   blind   : withMethodSplitting(true) -> stock upstream on the 8007f554 tree,
 *             "no_profile_opt" on the pgo-splitting tree
 *   pgo     : MethodSplittingOptions from -Dpgo.* system properties + -Dpgo.profile=<json>
 *   profile : instrumented compile, run all ';'-separated arg sets in -Dprofile.sets,
 *             write merged profile to -Dpgo.profile
 * Each measured invocation re-instantiates the module (same compiled classes) and runs _start.
 * Prints one JSON line with per-rep timings plus an FNV hash of guest stdout.
 */
public final class PgoBench {

    public static void main(String[] argv) throws Exception {
        String path = argv[0];
        String mode = argv[1];
        int warmup = Integer.parseInt(argv[2]);
        int reps = Integer.parseInt(argv[3]);
        List<String> guest = new ArrayList<>();
        guest.add(Path.of(path).getFileName().toString());
        int dd = Arrays.asList(argv).indexOf("--");
        if (dd >= 0) {
            guest.addAll(Arrays.asList(argv).subList(dd + 1, argv.length));
        }
        byte[] bytes = Files.readAllBytes(Path.of(path));
        WasmModule module = Parser.parse(bytes);

        if (mode.equals("profile")) {
            Pgo.profile(module, System.getProperty("profile.sets"), System.getProperty("pgo.profile"));
            return;
        }

        long c0 = System.nanoTime();
        Function<Instance, Machine> factory;
        switch (mode) {
            case "unsplit":
                factory = MachineFactoryCompiler.compile(module);
                break;
            case "blind":
                factory = MachineFactoryCompiler.builder(module).withMethodSplitting(true).compile();
                break;
            case "pgo":
                factory = Pgo.compile(module);
                break;
            default:
                throw new IllegalArgumentException(mode);
        }
        double compileMs = (System.nanoTime() - c0) / 1e6;

        // -Dbench.seconds=S: keep invoking until S seconds of guest time elapsed (at least
        // warmup+reps invocations), then report the median of the LAST reps samples.
        double budgetMs = Double.parseDouble(System.getProperty("bench.seconds", "0")) * 1000.0;
        List<Double> samples = new ArrayList<>();
        double spent = 0;
        long hash = 0;
        for (int i = 0; i < warmup + reps || spent < budgetMs; i++) {
            if (i >= 2000) {
                break;
            }
            var out = new ByteArrayOutputStream();
            long s = System.nanoTime();
            run(module, factory, guest, out);
            double ms = (System.nanoTime() - s) / 1e6;
            samples.add(ms);
            spent += ms;
            hash = fnv(out.toByteArray());
            if (Boolean.getBoolean("bench.echo") && i == 0) {
                System.err.print(out);
            }
        }
        double[] t = samples.stream().mapToDouble(Double::doubleValue).toArray();
        double[] m = Arrays.copyOfRange(t, Math.max(warmup, t.length - reps), t.length);
        double[] sorted = m.clone();
        Arrays.sort(sorted);
        double med = sorted[sorted.length / 2];
        StringBuilder sb = new StringBuilder();
        sb.append("{\"label\":\"").append(System.getProperty("bench.label", mode)).append('"');
        sb.append(",\"compile_ms\":").append(String.format(java.util.Locale.ROOT, "%.1f", compileMs));
        sb.append(",\"first_ms\":").append(String.format(java.util.Locale.ROOT, "%.2f", t[0]));
        sb.append(",\"median_ms\":").append(String.format(java.util.Locale.ROOT, "%.2f", med));
        sb.append(",\"min_ms\":").append(String.format(java.util.Locale.ROOT, "%.2f", sorted[0]));
        sb.append(",\"stdout_fnv\":\"").append(Long.toHexString(hash)).append('"');
        sb.append(",\"n\":").append(t.length);
        sb.append(",\"all\":[");
        for (int i = 0; i < t.length; i++) {
            sb.append(i == 0 ? "" : ",").append(String.format(java.util.Locale.ROOT, "%.2f", t[i]));
        }
        sb.append("]}");
        System.out.println(sb);
    }

    static void run(WasmModule module, Function<Instance, Machine> factory, List<String> args,
            ByteArrayOutputStream out) {
        var ob = WasiOptions.builder().withArguments(args).withStdout(out).withStderr(out);
        String mounts = System.getProperty("bench.mount", "");
        for (String m : mounts.split(";")) {
            if (!m.isEmpty()) {
                String[] gh = m.split("=", 2);
                ob.withDirectory(gh[0], Path.of(gh[1]));
            }
        }
        var opts = ob.build();
        try (var wasi = WasiPreview1.builder().withOptions(opts).build()) {
            var imports = ImportValues.builder().addFunction(wasi.toHostFunctions()).build();
            var ib = Instance.builder(module).withStart(false).withMachineFactory(factory)
                    .withImportValues(imports);
            if ("bytearray".equals(System.getProperty("bench.memory"))) {
                ib.withMemoryFactory(run.endive.runtime.ByteArrayMemory::new);
            }
            var inst = ib.build();
            ExportFunction start = inst.export("_start");
            try {
                start.apply();
            } catch (RuntimeException e) {
                String n = e.getClass().getName();
                if (!n.contains("WasiExitException") && !n.contains("TrapException")) {
                    throw e;
                }
                if (n.contains("WasiExitException")) {
                    try {
                        int code = (int) e.getClass().getMethod("exitCode").invoke(e);
                        if (code != 0) {
                            throw new RuntimeException("exit " + code, e);
                        }
                    } catch (ReflectiveOperationException ignored) {
                        // fine
                    }
                }
            }
        }
    }

    static long fnv(byte[] raw) {
        // Ignore guest lines that report wall-clock timings (AWFY harnesses print them).
        StringBuilder keep = new StringBuilder();
        for (String line : new String(raw, java.nio.charset.StandardCharsets.UTF_8).split("\n")) {
            if (!line.matches(".*\\d+ ?(us|ms)\\b.*") && !line.contains("Runtime")) {
                keep.append(line).append('\n');
            }
        }
        byte[] b = keep.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        long h = 0xcbf29ce484222325L;
        for (byte x : b) {
            h ^= (x & 0xff);
            h *= 0x100000001b3L;
        }
        return h;
    }

    /** Only loaded in pgo/profile modes so the class also links against upstream 8007f554. */
    static final class Pgo {
        static Function<Instance, Machine> compile(WasmModule module) throws Exception {
            var b = run.endive.compiler.MethodSplittingOptions.builder().withEnabled(true);
            String p = System.getProperty("pgo.profile");
            if (p != null && !p.isEmpty()) {
                b.withExecutionProfile(run.endive.compiler.ExecutionProfile.load(Path.of(p)));
            }
            // Only knobs given as -Dpgo.* override the tree's own MethodSplittingOptions defaults
            // (so "pgo" mode measures each tree's defaults).
            if (has("pgo.inlineLimit")) b.withInlineLimit(Integer.getInteger("pgo.inlineLimit"));
            if (has("pgo.inlineHeat")) b.withInlineHeat(Double.parseDouble(System.getProperty("pgo.inlineHeat")));
            if (has("pgo.maxMemSites")) b.withMaxMemorySites(Integer.getInteger("pgo.maxMemSites"));
            if (has("pgo.hub")) b.withDispatchHubThreading(Boolean.getBoolean("pgo.hub"));
            if (has("pgo.resident")) b.withResidentHotChunk(Boolean.getBoolean("pgo.resident"));
            if (has("pgo.coldLimit")) b.withColdChunkLimit(Integer.getInteger("pgo.coldLimit"));
            if (has("pgo.hugeLimit")) b.withHugeMethodLimit(Integer.getInteger("pgo.hugeLimit"));
            if (has("pgo.exitStores")) b.withExitSpecificStoreBacks(Boolean.getBoolean("pgo.exitStores"));
            if (has("pgo.perEntry")) b.withPerEntryLoads(Boolean.getBoolean("pgo.perEntry"));
            if (has("pgo.sparse")) b.withSparseSwitchLowering(Boolean.getBoolean("pgo.sparse"));
            if (has("pgo.coldDml")) b.withColdDmlSplitting(Boolean.getBoolean("pgo.coldDml"));
            // Only exists on trees after the 2026-11-27 fixes; resolved lazily, so older trees
            // still link as long as the property is not set.
            if (has("pgo.coldExitSharing")) b.withColdExitSharing(Boolean.getBoolean("pgo.coldExitSharing"));
            if (has("pgo.handlerGranular")) b.withHandlerGranularHotChunks(Boolean.getBoolean("pgo.handlerGranular"));
            return MachineFactoryCompiler.builder(module).withMethodSplitting(b.build()).compile();
        }

        static boolean has(String key) {
            return System.getProperty(key) != null;
        }

        static void profile(WasmModule module, String sets, String outPath) throws Exception {
            var collector = new run.endive.compiler.ProfileCollector();
            var factory = MachineFactoryCompiler.builder(module).withProfileCollector(collector)
                    .compile();
            for (String set : sets.split(";")) {
                List<String> args = new ArrayList<>();
                args.add("guest.wasm");
                for (String a : set.trim().split("\\s+")) {
                    if (!a.isEmpty()) {
                        args.add(a);
                    }
                }
                var out = new ByteArrayOutputStream();
                long s = System.nanoTime();
                run(module, factory, args, out);
                System.err.printf(java.util.Locale.ROOT, "profiled %s in %.1f ms (stdout fnv %s)%n", set,
                        (System.nanoTime() - s) / 1e6, Long.toHexString(fnv(out.toByteArray())));
            }
            var prof = collector.snapshot();
            prof.save(Path.of(outPath));
            System.err.println("wrote " + outPath + " functions=" + prof.functions().size());
        }
    }
}
