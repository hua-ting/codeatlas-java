package dev.codeatlas.dependency;

import dev.codeatlas.config.AtlasProperties;
import dev.codeatlas.model.Graph.Dependency;
import java.io.*;
import java.nio.file.*;
import java.nio.ByteBuffer;
import java.security.*;
import java.util.*;
import java.util.jar.*;

/** Reads class metadata only. Never creates a class loader or executes target builds. */
public final class DependencyLoader {
    public static final int TARGET_JAVA = 21;
    public static final int MAX_JARS = 64;
    public static final long MAX_JAR_BYTES = 64L * 1024 * 1024;
    public static final long MAX_TOTAL_BYTES = 256L * 1024 * 1024;
    private static final int MAX_ENTRIES = 100_000;
    private static final int MAX_CLASSES = 50_000;
    private static final int MAX_CLASS_BYTES = 4 * 1024 * 1024;
    private final AtlasProperties properties;

    public DependencyLoader(AtlasProperties properties) { this.properties = properties; }
    public record Loaded(List<Dependency> metadata, List<Path> classRoots, Map<String, String> origins) {}
    private record Selected(JarEntry entry, int version) {}

    public Loaded load(List<String> requested, Path staging) throws IOException {
        if (requested == null || requested.isEmpty()) return new Loaded(List.of(), List.of(), Map.of());
        if (requested.size() > MAX_JARS) throw failure("DEPENDENCY_LIMIT", "classpath", "最多允许 64 个 JAR");
        SortedSet<Path> paths = new TreeSet<>();
        for (String value : requested) paths.add(validatePath(value));
        Files.createDirectories(staging);
        List<Dependency> metadata = new ArrayList<>();
        List<Path> roots = new ArrayList<>();
        Map<String, String> origins = new TreeMap<>();
        long[] totals = {0, 0}; // compressed input bytes, expanded class bytes
        int entries = 0;
        int index = 0;
        for (Path path : paths) {
            String name = path.getFileName().toString();
            Path frozen = staging.resolve("input-" + index + ".jar");
            MessageDigest digest = sha256();
            long copied = 0;
            try (InputStream input = Files.newInputStream(path); OutputStream output = Files.newOutputStream(frozen)) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    copied += count; totals[0] += count;
                    if (copied > MAX_JAR_BYTES || totals[0] > MAX_TOTAL_BYTES)
                        throw failure("DEPENDENCY_SIZE_LIMIT", name, "单个 JAR 上限 64 MiB，总计 256 MiB");
                    digest.update(buffer, 0, count);
                    output.write(buffer, 0, count);
                }
            } catch (DependencyException e) { throw e; }
            catch (IOException e) { throw failure("DEPENDENCY_UNREADABLE", name, "无法读取依赖文件"); }
            String hash = HexFormat.of().formatHex(digest.digest());
            Path classes = Files.createDirectory(staging.resolve("classes-" + index++));
            try (JarFile jar = new JarFile(frozen.toFile(), false)) {
                boolean multiRelease = multiRelease(jar, name);
                Map<String, Selected> selected = new TreeMap<>();
                Set<String> archiveNames = new HashSet<>();
                Map<String, String> diskNames = new HashMap<>();
                var enumeration = jar.entries();
                while (enumeration.hasMoreElements()) {
                    JarEntry entry = enumeration.nextElement();
                    if (++entries > MAX_ENTRIES) throw failure("DEPENDENCY_ENTRY_LIMIT", name, "归档条目总数超过 100000");
                    if (entry.isDirectory()) continue;
                    String entryName = entry.getName();
                    if (!archiveNames.add(entryName)) throw failure("DUPLICATE_JAR_ENTRY", name, entryName);
                    if (!entryName.endsWith(".class")) continue;
                    int version = 0;
                    String logical = entryName;
                    if (logical.startsWith("META-INF/versions/")) {
                        String[] parts = logical.split("/", 4);
                        if (parts.length != 4) throw failure("INVALID_CLASS_ENTRY", name, entryName);
                        try { version = Integer.parseInt(parts[2]); }
                        catch (NumberFormatException e) { throw failure("INVALID_CLASS_ENTRY", name, entryName); }
                        if (!multiRelease || version < 9 || version > TARGET_JAVA) continue;
                        logical = parts[3];
                    }
                    if (logical.equals("module-info.class") || logical.endsWith("/module-info.class")
                        || logical.equals("package-info.class") || logical.endsWith("/package-info.class")) continue;
                    if (!validClassPath(logical)) throw failure("UNSUPPORTED_JAR_LAYOUT", name, "仅支持普通类条目：" + entryName);
                    var previous = selected.get(logical);
                    if (previous == null || version > previous.version()) selected.put(logical, new Selected(entry, version));
                }
                if (selected.isEmpty()) throw failure("DEPENDENCY_NO_CLASSES", name, "没有可用于 Java 21 分析的类");
                String origin = name + "@" + hash;
                for (var choice : selected.entrySet()) {
                    String logical = choice.getKey();
                    String prefix = "";
                    for (String part : logical.split("/")) {
                        prefix += "/" + part;
                        String existing = diskNames.putIfAbsent(prefix.toLowerCase(Locale.ROOT), prefix);
                        if (existing != null && !existing.equals(prefix))
                            throw failure("DEPENDENCY_CASE_CONFLICT", name, logical);
                    }
                    String qualified = logical.substring(0, logical.length() - 6).replace('/', '.').replace('$', '.');
                    String previous = origins.putIfAbsent(qualified, origin);
                    if (previous != null) throw failure("DEPENDENCY_CLASS_CONFLICT", name,
                        qualified + " 同时存在于 " + previous + "；请提供唯一版本");
                    if (origins.size() > MAX_CLASSES) throw failure("DEPENDENCY_CLASS_LIMIT", name, "类总数超过 50000");
                    byte[] bytes;
                    try (InputStream input = jar.getInputStream(choice.getValue().entry())) {
                        bytes = input.readNBytes(MAX_CLASS_BYTES + 1);
                    }
                    totals[1] += bytes.length;
                    if (bytes.length > MAX_CLASS_BYTES || totals[1] > MAX_TOTAL_BYTES)
                        throw failure("DEPENDENCY_EXPANSION_LIMIT", name, "单个 class 上限 4 MiB，展开总量上限 256 MiB");
                    if (bytes.length < 8 || bytes[0] != (byte) 0xca || bytes[1] != (byte) 0xfe
                        || bytes[2] != (byte) 0xba || bytes[3] != (byte) 0xbe)
                        throw failure("INVALID_CLASS_FILE", name, logical);
                    int major = (Byte.toUnsignedInt(bytes[6]) << 8) | Byte.toUnsignedInt(bytes[7]);
                    if (major > TARGET_JAVA + 44) throw failure("UNSUPPORTED_BYTECODE_VERSION", name, logical + " 超过 Java 21");
                    validateClass(bytes, logical, name);
                    Path destination = classes.resolve(logical).normalize();
                    if (!destination.startsWith(classes)) throw failure("INVALID_CLASS_ENTRY", name, logical);
                    Files.createDirectories(destination.getParent());
                    Files.write(destination, bytes, StandardOpenOption.CREATE_NEW);
                }
                metadata.add(new Dependency(name, hash, copied, selected.size(), multiRelease));
                roots.add(classes);
            } catch (DependencyException e) { throw e; }
            catch (IOException | RuntimeException e) { throw failure("INVALID_DEPENDENCY_JAR", name, "无法读取 JAR 或 class 内容"); }
        }
        return new Loaded(List.copyOf(metadata), List.copyOf(roots), Map.copyOf(origins));
    }

    private boolean multiRelease(JarFile jar, String name) throws IOException {
        var entry = jar.getJarEntry("META-INF/MANIFEST.MF");
        if (entry == null) return false;
        try (var input = jar.getInputStream(entry)) {
            byte[] bytes = input.readNBytes(65537);
            if (bytes.length > 65536) throw failure("DEPENDENCY_MANIFEST_LIMIT", name, "Manifest 上限 64 KiB");
            return "true".equalsIgnoreCase(new Manifest(new ByteArrayInputStream(bytes))
                .getMainAttributes().getValue("Multi-Release"));
        }
    }

    // Bounds-check class structure before passing metadata to the solver. This is not a JVM verifier.
    private void validateClass(byte[] bytes, String logical, String name) {
        try {
            ByteBuffer b = ByteBuffer.wrap(bytes);
            b.position(8);
            int count = Short.toUnsignedInt(b.getShort());
            String[] utf = new String[count];
            int[] classNames = new int[count];
            for (int i = 1; i < count; i++) {
                int tag = Byte.toUnsignedInt(b.get());
                switch (tag) {
                    case 1 -> {
                        int length = Short.toUnsignedInt(b.getShort());
                        int start = b.position();
                        skip(b, length);
                        try (var in = new DataInputStream(new ByteArrayInputStream(bytes, start - 2, length + 2))) {
                            utf[i] = in.readUTF();
                        }
                    }
                    case 3, 4 -> skip(b, 4);
                    case 5, 6 -> { skip(b, 8); if (++i >= count) throw new IOException(); }
                    case 7 -> classNames[i] = Short.toUnsignedInt(b.getShort());
                    case 8, 16, 19, 20 -> skip(b, 2);
                    case 9, 10, 11, 12, 17, 18 -> skip(b, 4);
                    case 15 -> skip(b, 3);
                    default -> throw new IOException();
                }
            }
            skip(b, 2);
            int thisClass = Short.toUnsignedInt(b.getShort());
            String binaryName = utf[classNames[thisClass]];
            if (!logical.equals(binaryName + ".class")) throw new IOException();
            skip(b, 2);
            skip(b, 2L * Short.toUnsignedInt(b.getShort()));
            for (int kind = 0; kind < 2; kind++) {
                int members = Short.toUnsignedInt(b.getShort());
                for (int i = 0; i < members; i++) { skip(b, 6); skipAttributes(b); }
            }
            skipAttributes(b);
            if (b.hasRemaining()) throw new IOException();
        } catch (IOException | RuntimeException e) {
            throw failure("INVALID_CLASS_FILE", name, logical);
        }
    }
    private void skipAttributes(ByteBuffer b) throws IOException {
        int count = Short.toUnsignedInt(b.getShort());
        for (int i = 0; i < count; i++) { skip(b, 2); skip(b, Integer.toUnsignedLong(b.getInt())); }
    }
    private void skip(ByteBuffer b, long length) throws IOException {
        if (length > b.remaining()) throw new IOException();
        b.position(b.position() + (int) length);
    }

    private Path validatePath(String value) throws IOException {
        if (value == null || value.isBlank()) throw failure("INVALID_DEPENDENCY_PATH", "classpath", "依赖路径不能为空");
        Path requested;
        try { requested = Path.of(value).toAbsolutePath().normalize(); }
        catch (InvalidPathException e) { throw failure("INVALID_DEPENDENCY_PATH", "classpath", "依赖路径无效"); }
        String name = requested.getFileName() == null ? "classpath" : requested.getFileName().toString();
        Path real;
        try { real = requested.toRealPath(); }
        catch (IOException e) { throw failure("DEPENDENCY_NOT_FOUND", name, "依赖文件不存在或不可读"); }
        boolean allowed = false;
        for (Path root : properties.allowedDependencyRoots()) {
            if (Files.isDirectory(root) && real.startsWith(root.toRealPath())) allowed = true;
        }
        if (!allowed) throw failure("DEPENDENCY_OUTSIDE_ROOT", name, "依赖必须位于允许的依赖目录");
        if (!Files.isRegularFile(real) || !name.toLowerCase(Locale.ROOT).endsWith(".jar"))
            throw failure("INVALID_DEPENDENCY_PATH", name, "只接受本地 JAR 文件");
        if (Files.size(real) > MAX_JAR_BYTES) throw failure("DEPENDENCY_SIZE_LIMIT", name, "单个 JAR 上限 64 MiB");
        return real;
    }

    private boolean validClassPath(String path) {
        if (!path.endsWith(".class") || path.contains("\\") || path.startsWith("java/")) return false;
        String[] names = path.substring(0, path.length() - 6).split("/", -1);
        for (String name : names) {
            if (name.isEmpty() || !Character.isJavaIdentifierStart(name.codePointAt(0))) return false;
            if (!name.codePoints().allMatch(Character::isJavaIdentifierPart)) return false;
        }
        return true;
    }
    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private static DependencyException failure(String code, String name, String detail) {
        return new DependencyException(code, name, detail);
    }
}
