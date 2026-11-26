package run.endive.build.time.compiler;

import java.io.IOException;
import java.nio.file.Path;
import run.endive.compiler.InterpreterFallback;

public final class GeneratorMain {

    private GeneratorMain() {}

    public static void main(String[] args) throws IOException {
        if (args.length < 5) {
            throw new IllegalArgumentException(
                    "Usage: GeneratorMain <wasmFile> <name> <targetClassFolder>"
                            + " <targetSourceFolder> <targetWasmFolder>"
                            + " [interpreterFallback] [moduleInterface] [methodSplitting]"
                            + " [profileFile]");
        }
        var configBuilder =
                Config.builder()
                        .withWasmFile(Path.of(args[0]))
                        .withName(args[1])
                        .withTargetClassFolder(Path.of(args[2]))
                        .withTargetSourceFolder(Path.of(args[3]))
                        .withTargetWasmFolder(Path.of(args[4]));
        if (args.length > 5 && !args[5].isEmpty()) {
            configBuilder.withInterpreterFallback(InterpreterFallback.valueOf(args[5]));
        }
        if (args.length > 6 && !args[6].isEmpty()) {
            configBuilder.withModuleInterface(args[6]);
        }
        if (args.length > 7) {
            configBuilder.withMethodSplitting(Boolean.parseBoolean(args[7]));
        }
        if (args.length > 8 && !args[8].isEmpty()) {
            configBuilder.withProfileFile(Path.of(args[8]));
        }
        var config = configBuilder.build();
        var generator = new Generator(config);
        var interpreted = generator.generateResources();
        generator.generateMetaWasm(interpreted);
        generator.generateSources();
        if (config.moduleInterface() != null && !config.moduleInterface().isEmpty()) {
            generator.generateModuleInterface(config.moduleInterface());
        }
    }
}
