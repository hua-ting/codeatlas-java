package dev.codeatlas;

import java.nio.file.*;
import java.util.*;
import java.util.jar.*;
import javax.tools.ToolProvider;

/** Compiles only test-owned fixture sources, never an analyzed repository. */
public final class DependencyFixtures {
    public static Map<String, byte[]> compile(Path work, Map<String, String> sources) throws Exception {
        Path source = Files.createDirectories(work.resolve("src"));
        Path classes = Files.createDirectories(work.resolve("classes"));
        List<String> args = new ArrayList<>(List.of("-proc:none", "--release", "21", "-d", classes.toString()));
        for (var entry : sources.entrySet()) {
            Path file = source.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, entry.getValue());
            args.add(file.toString());
        }
        int result = ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new));
        if (result != 0) throw new IllegalStateException("Fixture compilation failed: " + result);
        Map<String, byte[]> entries = new TreeMap<>();
        try (var files = Files.walk(classes)) {
            for (Path file : files.filter(Files::isRegularFile).toList())
                entries.put(classes.relativize(file).toString().replace('\\', '/'), Files.readAllBytes(file));
        }
        return entries;
    }
    public static Path jar(Path path, Map<String, byte[]> entries, boolean multiRelease) throws Exception {
        Files.createDirectories(path.getParent());
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        if (multiRelease) manifest.getMainAttributes().putValue("Multi-Release", "true");
        try (var out = new JarOutputStream(Files.newOutputStream(path), manifest)) {
            for (var entry : entries.entrySet()) {
                JarEntry item = new JarEntry(entry.getKey());
                item.setTime(0);
                out.putNextEntry(item);
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
        return path;
    }
    public static Path library(Path work, Path path, String method) throws Exception {
        return jar(path, compile(work, Map.of("fixture/Library.java",
            "package fixture; public class Library { static { System.setProperty(\"codeatlas.fixture.executed\", \"yes\"); }"
                + "public static String " + method + "() { return \"ok\"; } }")), false);
    }
}
