package run.endive.compiler.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

public class HugeMethodLimitTest {
    public static void main(String[] args) {
        System.out.println(Compiler.HUGE_METHOD_LIMIT);
    }

    @Test
    public void configurationIsCheckedInSeparateVms() throws Exception {
        for (String value :
                new String[] {
                    "256", "1500", "8000", "2147483647", "0", "-1", "255", "garbage", "2147483648"
                }) {
            var process =
                    new ProcessBuilder(
                                    Path.of(System.getProperty("java.home"), "bin", "java")
                                            .toString(),
                                    "-Dendive.hugeMethodLimit=" + value,
                                    "-cp",
                                    System.getProperty(
                                                    "surefire.test.class.path",
                                                    System.getProperty("java.class.path"))
                                            + java.io.File.pathSeparator
                                            + System.getProperty("jdk.module.path", ""),
                                    HugeMethodLimitTest.class.getName())
                            .redirectErrorStream(true)
                            .start();
            String output =
                    new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int exit = process.waitFor();
            boolean valid =
                    value.equals("256")
                            || value.equals("1500")
                            || value.equals("8000")
                            || value.equals("2147483647");
            assertEquals(valid ? 0 : 1, exit, output);
            assertTrue(output.contains(valid ? value : "endive.hugeMethodLimit must be"), output);
        }
    }
}
