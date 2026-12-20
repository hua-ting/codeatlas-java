package dev.codeatlas.store;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.codeatlas.config.AtlasProperties;
import dev.codeatlas.dependency.DependencyLoader;
import dev.codeatlas.model.Graph;
import dev.codeatlas.model.SnapshotComparison;
import dev.codeatlas.parser.JavaAnalyzer;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import org.springframework.stereotype.Service;

@Service
public class SnapshotStore {
    private static final Set<String> SKIP = Set.of(".git", "target", "build", "node_modules", ".idea", ".gradle", "test", "generated", "generated-sources");
    private final AtlasProperties properties;
    private final ObjectMapper mapper;
    private final JavaAnalyzer analyzer;
    private final ReentrantLock analysisLock = new ReentrantLock(true);
    public static class AnalysisBusyException extends RuntimeException {
        public AnalysisBusyException() { super("分析器忙碌，请通过异步任务接口排队或稍后重试。"); }
    }
    public record SnapshotMetadata(String snapshotId, String createdAt, String sourcePath) {}
    public record HistoryItem(String snapshotId, String repositoryName, String analyzerVersion,
                              String createdAt, String sourcePath, int fileCount, int dependencyCount) {}
    public record HistoryPage(int total, int offset, int limit, Integer nextOffset,
                              List<HistoryItem> snapshots, List<String> diagnostics) {}
    public record ArchiveResult(String snapshotId, boolean snapshotReadable, boolean metadataArchived, String archiveDirectory) {}

    public SnapshotStore(AtlasProperties properties, ObjectMapper mapper, JavaAnalyzer analyzer) {
        this.properties = properties; this.mapper = mapper; this.analyzer = analyzer;
    }

    public Graph analyze(String sourcePath) throws IOException {
        return analyze(sourcePath, List.of());
    }

    public Graph analyze(String sourcePath, List<String> dependencyPaths) throws IOException {
        if (!analysisLock.tryLock()) throw new AnalysisBusyException();
        try { return analyzeLocked(sourcePath, dependencyPaths, stage -> {}); }
        finally { analysisLock.unlock(); }
    }

    public Graph analyze(String sourcePath, List<String> dependencyPaths, Consumer<String> progress) throws IOException, InterruptedException {
        analysisLock.lockInterruptibly();
        try { return analyzeLocked(sourcePath, dependencyPaths, progress); }
        finally { analysisLock.unlock(); }
    }

    private Graph analyzeLocked(String sourcePath, List<String> dependencyPaths, Consumer<String> progress) throws IOException {
        progress.accept("VALIDATING");
        if (sourcePath == null || sourcePath.isBlank()) throw new IllegalArgumentException("sourcePath is required");
        Path root = Path.of(sourcePath).toRealPath();
        boolean allowed = false;
        for (Path configured : properties.allowedRoots()) {
            if (Files.exists(configured) && root.startsWith(configured.toRealPath())) allowed = true;
        }
        if (!allowed || !Files.isDirectory(root)) throw new IllegalArgumentException("Repository must be inside an allowed root");
        progress.accept("SCANNING");
        Map<String, String> files = new TreeMap<>();
        List<String> diagnostics = new ArrayList<>();
        long[] totalBytes = {0};
        int[] visited = {0};
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (++visited[0] > 20000) throw new IllegalArgumentException("Directory entry limit exceeded");
                if (!dir.equals(root) && (SKIP.contains(dir.getFileName().toString()) || Files.isSymbolicLink(dir))) return FileVisitResult.SKIP_SUBTREE;
                if (!dir.toRealPath().startsWith(root)) return FileVisitResult.SKIP_SUBTREE;
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                if (++visited[0] > 20000) throw new IllegalArgumentException("Directory entry limit exceeded");
                if (!attrs.isRegularFile() || Files.isSymbolicLink(path) || !path.toRealPath().startsWith(root)) return FileVisitResult.CONTINUE;
                String name = path.getFileName().toString();
                if (!(name.endsWith(".java") || name.endsWith(".xml") || name.endsWith(".yml") || name.endsWith(".yaml") || name.endsWith(".properties") || name.endsWith(".sql"))) return FileVisitResult.CONTINUE;
                if (attrs.size() > properties.maxFileBytes()) throw new IllegalArgumentException("File exceeds size limit: " + name);
                byte[] bytes;
                try (var stream = Files.newInputStream(path)) { bytes = stream.readNBytes((int) properties.maxFileBytes() + 1); }
                if (bytes.length > properties.maxFileBytes()) throw new IllegalArgumentException("File exceeds size limit: " + name);
                totalBytes[0] += bytes.length;
                if (totalBytes[0] > 50L * 1024 * 1024) throw new IllegalArgumentException("Repository exceeds 50 MiB source limit");
                if (files.size() >= properties.maxFiles()) throw new IllegalArgumentException("Source file count limit exceeded");
                String relative = root.relativize(path).toString().replace(java.io.File.separator, "/");
                try { files.put(relative, StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()); }
                catch (java.nio.charset.CharacterCodingException e) { throw new IllegalArgumentException("Only UTF-8 sources are supported: " + relative); }
                return FileVisitResult.CONTINUE;
            }
        });
        if (files.keySet().stream().noneMatch(p -> p.endsWith(".java"))) throw new IllegalArgumentException("No Java source files found");
        Path data = properties.dataDir().toAbsolutePath().normalize();
        Files.createDirectories(data);
        Path staging = Files.createTempDirectory(data, "index-");
        try {
            progress.accept("DEPENDENCIES");
            var dependencies = new DependencyLoader(properties).load(dependencyPaths, staging.resolve("dependencies"));
            String id = digest(root.toString(), files, dependencies.metadata());
            Path target = data.resolve(id + ".json");
            if (Files.exists(target)) { progress.accept("LOADING_SNAPSHOT"); return get(id); }
            Path sourceRoot = Files.createDirectory(staging.resolve("source"));
            for (var entry : files.entrySet()) {
                Path destination = sourceRoot.resolve(entry.getKey());
                Files.createDirectories(destination.getParent());
                Files.writeString(destination, entry.getValue(), StandardCharsets.UTF_8);
            }
            progress.accept("PARSING");
            Graph result = analyzer.analyze(sourceRoot, id, root.getFileName().toString(), files, diagnostics, dependencies);
            progress.accept("SAVING");
            Path pending = Files.createTempFile(data, "snapshot-", ".tmp");
            try {
                mapper.writeValue(pending.toFile(), result);
                // Publish evidence only after its separate provenance record is safely written.
                // An orphan metadata record is harmless: history enumerates snapshot files only.
                saveMetadata(new SnapshotMetadata(id, Instant.now().toString(), root.toString()));
                Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE);
            } finally { Files.deleteIfExists(pending); }
            return result;
        } finally {
            try (var paths = Files.walk(staging)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    public Graph get(String id) throws IOException {
        if (id == null || !id.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid snapshot ID");
        Path file = properties.dataDir().resolve(id + ".json");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new NoSuchFileException("Snapshot not found");
        try {
            Graph graph = mapper.readValue(file.toFile(), Graph.class);
            if (graph == null || !id.equals(graph.snapshotId()) || graph.repositoryName() == null
                || graph.analyzerVersion() == null || graph.nodes() == null || graph.edges() == null
                || graph.files() == null || graph.diagnostics() == null
                || graph.nodes().stream().anyMatch(n -> n == null || n.id() == null || n.kind() == null || n.name() == null || n.filePath() == null)
                || graph.edges().stream().anyMatch(e -> e == null || e.source() == null || e.kind() == null || e.expression() == null)
                || graph.files().entrySet().stream().anyMatch(e -> e.getKey() == null || e.getValue() == null))
                throw new IOException("Invalid snapshot structure");
            return graph;
        } catch (IOException | RuntimeException error) { throw new SnapshotReadException(error); }
    }

    private void saveMetadata(SnapshotMetadata metadata) throws IOException {
        Path directory = properties.dataDir().resolve("history");
        Files.createDirectories(directory);
        if (Files.isSymbolicLink(directory)) throw new IOException("History directory cannot be a symbolic link");
        Path target = directory.resolve(metadata.snapshotId() + ".json");
        Path pending = Files.createTempFile(directory, "metadata-", ".tmp");
        try {
            mapper.writeValue(pending.toFile(), metadata);
            Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE);
        } finally { Files.deleteIfExists(pending); }
    }

    public HistoryPage history(int offset, int limit) throws IOException {
        if (offset < 0 || limit < 1 || limit > 100) throw new IllegalArgumentException("offset must be >= 0; limit must be 1–100");
        List<HistoryItem> items = new ArrayList<>();
        List<String> diagnostics = new ArrayList<>();
        Path data = properties.dataDir();
        if (Files.exists(data)) try (var paths = Files.list(data)) {
            for (Path path : paths.filter(p -> p.getFileName().toString().matches("[a-f0-9]{64}[.]json")).sorted().toList()) {
                String id = path.getFileName().toString().substring(0, 64);
                try {
                    Graph graph = get(id);
                    String createdAt = null, sourcePath = null;
                    try {
                        SnapshotMetadata metadata = readMetadata(id);
                        if (metadata != null) {
                            createdAt = metadata.createdAt();
                            sourcePath = metadata.sourcePath();
                        }
                    } catch (IOException | RuntimeException error) {
                        diagnostics.add("METADATA_UNREADABLE: " + id + "; time and source are unknown");
                    }
                    items.add(new HistoryItem(id, graph.repositoryName(), graph.analyzerVersion(), createdAt, sourcePath,
                        graph.files().size(), graph.dependencies().size()));
                } catch (IOException | RuntimeException error) {
                    diagnostics.add("SNAPSHOT_UNREADABLE: " + id + "; skipped");
                }
            }
        }
        items.sort(Comparator.comparing((HistoryItem item) -> item.createdAt() == null ? null : Instant.parse(item.createdAt()), Comparator.nullsLast(Comparator.reverseOrder()))
            .thenComparing(HistoryItem::snapshotId));
        int from = Math.min(offset, items.size()), to = from + Math.min(limit, items.size() - from);
        return new HistoryPage(items.size(), offset, limit, to < items.size() ? to : null,
            List.copyOf(items.subList(from, to)), List.copyOf(diagnostics));
    }

    public Graph.Source source(String id, String path, int start, int end) throws IOException {
        Graph graph = get(id);
        String content = graph.files().get(path);
        if (content == null) throw new NoSuchFileException("File is not part of this snapshot");
        String[] lines = content.split("\\R", -1);
        if (start < 1 || end < start || end > lines.length || end - start >= 500) throw new IllegalArgumentException("Invalid source range (maximum 500 lines)");
        return new Graph.Source(id, path, start, end, String.join("\n", Arrays.copyOfRange(lines, start - 1, end)));
    }

    public SnapshotComparison compare(String baseId, String targetId, int depth) throws IOException {
        if (depth < 0 || depth > 8) throw new IllegalArgumentException("depth must be between 0 and 8");
        Graph baseGraph = get(baseId);
        Graph targetGraph = get(targetId);
        var diagnostics = new ArrayList<String>();
        SnapshotMetadata baseMetadata = metadataQuiet(baseId, diagnostics);
        SnapshotMetadata targetMetadata = metadataQuiet(targetId, diagnostics);
        return SnapshotComparison.compare(baseGraph, targetGraph, baseMetadata, targetMetadata, diagnostics, depth);
    }

    private SnapshotMetadata metadataQuiet(String id, List<String> diagnostics) {
        try { return readMetadata(id); }
        catch (IOException | RuntimeException error) {
            diagnostics.add("METADATA_UNREADABLE: " + id + "; time and source are unknown");
            return null;
        }
    }

    private SnapshotMetadata readMetadata(String id) throws IOException {
        Path directory = properties.dataDir().resolve("history");
        Path metadataFile = directory.resolve(id + ".json");
        if (!Files.exists(metadataFile, LinkOption.NOFOLLOW_LINKS)) return null;
        if (Files.isSymbolicLink(directory) || !Files.isRegularFile(metadataFile, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Invalid metadata file");
        SnapshotMetadata metadata = mapper.readValue(metadataFile.toFile(), SnapshotMetadata.class);
        if (metadata == null || !id.equals(metadata.snapshotId()) || metadata.sourcePath() == null
            || !Path.of(metadata.sourcePath()).isAbsolute()) throw new IOException("Invalid metadata");
        return new SnapshotMetadata(metadata.snapshotId(), Instant.parse(metadata.createdAt()).toString(), metadata.sourcePath());
    }

    /**
     * Moves one snapshot file (and its history metadata, when present) into a
     * new {@code archive/<timestamp>-<suffix>} directory, split into
     * {@code snapshot/} and {@code history/} subdirectories so the identically
     * named files do not collide. History listing and {@link #get} scan only
     * the data directory's direct files, so archived snapshots disappear from
     * both; moving the files back restores them. Runs under the analysis lock
     * so a snapshot cannot be (re)created while it is moved. Corrupt snapshot
     * files can also be archived ({@code snapshotReadable} is then false).
     */
    public ArchiveResult archiveSnapshot(String id) throws IOException {
        if (id == null || !id.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid snapshot ID");
        analysisLock.lock();
        try {
            Path data = properties.dataDir().toAbsolutePath().normalize();
            Path source = data.resolve(id + ".json");
            if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) throw new NoSuchFileException("Snapshot not found");
            boolean readable;
            try { get(id); readable = true; }
            catch (SnapshotReadException error) { readable = false; }
            Path historyDirectory = data.resolve("history");
            Path metadata = historyDirectory.resolve(id + ".json");
            boolean hasMetadata = Files.exists(metadata, LinkOption.NOFOLLOW_LINKS);
            if (hasMetadata && (Files.isSymbolicLink(historyDirectory) || !Files.isRegularFile(metadata, LinkOption.NOFOLLOW_LINKS)))
                throw new IOException("Invalid metadata file");
            Path archiveRoot = data.resolve("archive");
            if (Files.isSymbolicLink(archiveRoot)) throw new IOException("Snapshot archive directory cannot be a symbolic link");
            Files.createDirectories(archiveRoot);
            String name = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmssSSS").withZone(ZoneOffset.UTC).format(Instant.now())
                + "-" + UUID.randomUUID().toString().substring(0, 8);
            Path archiveDirectory = archiveRoot.resolve(name);
            Files.createDirectories(archiveDirectory.resolve("snapshot"));
            if (hasMetadata) Files.createDirectories(archiveDirectory.resolve("history"));
            Files.move(source, archiveDirectory.resolve("snapshot").resolve(id + ".json"), StandardCopyOption.ATOMIC_MOVE);
            boolean metadataArchived = false;
            if (hasMetadata) {
                Files.move(metadata, archiveDirectory.resolve("history").resolve(id + ".json"), StandardCopyOption.ATOMIC_MOVE);
                metadataArchived = true;
            }
            return new ArchiveResult(id, readable, metadataArchived, "archive/" + name);
        } finally { analysisLock.unlock(); }
    }

    private String digest(String root, Map<String, String> files, List<Graph.Dependency> dependencies) {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            hash.update((JavaAnalyzer.VERSION + "\0" + root + "\0").getBytes(StandardCharsets.UTF_8));
            hash.update((System.getProperty("java.runtime.version") + "\0").getBytes(StandardCharsets.UTF_8));
            for (var dependency : dependencies) {
                hash.update((dependency.name() + "\0" + dependency.sha256() + "\0").getBytes(StandardCharsets.UTF_8));
            }
            for (var file : files.entrySet()) {
                byte[] data = file.getValue().getBytes(StandardCharsets.UTF_8);
                hash.update((file.getKey() + "\0" + data.length + "\0").getBytes(StandardCharsets.UTF_8));
                hash.update(data);
            }
            return HexFormat.of().formatHex(hash.digest());
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
