package dev.codeatlas.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.codeatlas.config.AtlasProperties;
import dev.codeatlas.dependency.DependencyException;
import dev.codeatlas.store.SnapshotStore;
import dev.codeatlas.store.SnapshotReadException;
import jakarta.annotation.PreDestroy;
import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.stereotype.Service;

/** A single local worker with a bounded queue and durable status records. */
@Service
public class AnalysisTasks implements AutoCloseable {
    public static final int MAX_ACTIVE = 9; // one worker plus eight waiting tasks
    public static final int MAX_RECORDS = 1000;
    public record Task(String id, String sourcePath, List<String> dependencyPaths, String status, String stage,
                       String createdAt, String updatedAt, String snapshotId, String errorCode, String message, String retryOf) {}
    public record Page(int total, int offset, int limit, Integer nextOffset, List<Task> tasks, List<String> diagnostics) {}
    public record ArchiveResult(int archivedTasks, int archivedUnreadable, int remainingRecords, int keepRecent, String archiveDirectory) {}
    public static class TaskRejected extends RuntimeException {
        private final String code;
        public TaskRejected(String code, String message) { super(message); this.code = code; }
        public String code() { return code; }
    }
    private final SnapshotStore store;
    private final ObjectMapper mapper;
    private final Path directory;
    private final Map<String, Task> records = new LinkedHashMap<>();
    private final List<String> diagnostics = new ArrayList<>();
    private final ThreadPoolExecutor executor;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private boolean closed;

    public AnalysisTasks(SnapshotStore store, AtlasProperties properties, ObjectMapper mapper) throws IOException {
        this.store = store; this.mapper = mapper;
        directory = properties.dataDir().toAbsolutePath().normalize().resolve("tasks");
        Files.createDirectories(directory);
        if (Files.isSymbolicLink(directory)) throw new IOException("Task directory cannot be a symbolic link");
        Path lockPath = directory.resolve("writer.lock");
        if (Files.isSymbolicLink(lockPath)) throw new IOException("Task lock cannot be a symbolic link");
        lockChannel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock acquired;
        try {
            acquired = lockChannel.tryLock();
            if (acquired == null) throw new IOException("Task directory is already owned by another server");
        } catch (OverlappingFileLockException error) {
            lockChannel.close(); throw new IOException("Task directory is already owned by another server", error);
        } catch (IOException | RuntimeException error) { lockChannel.close(); throw error; }
        lock = acquired;
        try { recover(); } catch (IOException | RuntimeException error) { lock.release(); lockChannel.close(); throw error; }
        executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(8), runnable -> {
            Thread thread = new Thread(runnable, "codeatlas-analysis"); thread.setDaemon(true); return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    private void recover() throws IOException {
        try (var paths = Files.list(directory)) {
            var files = paths.filter(p -> p.getFileName().toString().matches("[a-f0-9-]{36}[.]json")).sorted().toList();
            if (files.size() > MAX_RECORDS) throw new IOException("Task record limit exceeded");
            for (Path file : files) {
                Task task;
                try {
                    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 1024 * 1024) throw new IOException("Invalid task file");
                    task = mapper.readValue(file.toFile(), Task.class);
                    if (task == null || !file.getFileName().toString().equals(task.id() + ".json") || !validId(task.id())
                        || task.sourcePath() == null || !Path.of(task.sourcePath()).isAbsolute() || task.dependencyPaths() == null
                        || !Set.of("QUEUED", "RUNNING", "SUCCEEDED", "FAILED").contains(task.status())
                        || task.stage() == null || task.dependencyPaths().stream().anyMatch(Objects::isNull)) throw new IOException("Invalid task record");
                    Instant.parse(task.createdAt()); Instant.parse(task.updatedAt());
                    if (task.status().equals("SUCCEEDED") && (task.snapshotId() == null || !task.snapshotId().matches("[a-f0-9]{64}"))) throw new IOException("Invalid snapshot reference");
                } catch (IOException | RuntimeException error) {
                    diagnostics.add("TASK_UNREADABLE: " + file.getFileName()); continue;
                }
                if (active(task)) task = change(task, "FAILED", task.stage(), null, "SERVER_RESTART", "服务在任务完成前停止，未自动重新执行；可手动重试。");
                save(task); records.put(task.id(), task);
            }
        }
    }
    private static boolean validId(String id) { return id != null && id.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"); }
    private static boolean active(Task task) { return task.status().equals("QUEUED") || task.status().equals("RUNNING"); }
    private static String path(String value) {
        if (value == null || value.isBlank() || value.length() > 4096) throw new IllegalArgumentException("路径不能为空且最多 4096 字符。");
        return Path.of(value).toAbsolutePath().normalize().toString();
    }
    public synchronized Task submit(String source, List<String> dependencies) throws IOException { return submit(source, dependencies, null); }
    private Task submit(String source, List<String> dependencies, String retryOf) throws IOException {
        source = path(source);
        if (dependencies == null) dependencies = List.of();
        if (dependencies.size() > 64) throw new IllegalArgumentException("最多允许 64 个依赖路径。");
        dependencies = dependencies.stream().map(AnalysisTasks::path).distinct().sorted().toList();
        if (closed) throw new TaskRejected("SERVICE_STOPPING", "服务正在停止，请稍后重试。");
        // Repeat clicks and retries while the same request is active reuse its ID.
        for (Task task : records.values()) if (active(task) && task.sourcePath().equals(source) && task.dependencyPaths().equals(dependencies)) return task;
        if (records.values().stream().filter(AnalysisTasks::active).count() >= MAX_ACTIVE)
            throw new TaskRejected("QUEUE_FULL", "分析队列已满（最多 9 个进行中任务），请稍后重试。");
        if (records.size() + diagnostics.size() >= MAX_RECORDS) throw new TaskRejected("TASK_HISTORY_FULL", "任务记录已达 1000 条上限，请先由管理员归档任务记录。");
        String now = Instant.now().toString();
        Task task = new Task(UUID.randomUUID().toString(), source, dependencies, "QUEUED", "QUEUED", now, now, null, null, null, retryOf);
        save(task); records.put(task.id(), task);
        try { executor.execute(() -> run(task.id())); }
        catch (RejectedExecutionException error) {
            Task failed = change(task, "FAILED", "QUEUED", null, "QUEUE_FULL", "分析队列暂不可用，请稍后重试。");
            save(failed); records.put(task.id(), failed); return failed;
        }
        return task;
    }
    public synchronized Task retry(String id) throws IOException {
        Task task = get(id);
        if (!task.status().equals("FAILED")) throw new TaskRejected("TASK_NOT_FAILED", "只有失败任务可以重试。");
        return submit(task.sourcePath(), task.dependencyPaths(), task.id());
    }
    public synchronized Task get(String id) throws NoSuchFileException {
        if (!validId(id)) throw new IllegalArgumentException("Invalid task ID");
        Task task = records.get(id);
        if (task == null) throw new NoSuchFileException("Task not found");
        return task;
    }
    public synchronized Page list(int offset, int limit) {
        if (offset < 0 || limit < 1 || limit > 100) throw new IllegalArgumentException("offset must be >= 0; limit must be 1–100");
        var sorted = records.values().stream().sorted(Comparator.comparing((Task t) -> Instant.parse(t.createdAt())).reversed().thenComparing(Task::id)).toList();
        int from = Math.min(offset, sorted.size()), to = from + Math.min(limit, sorted.size() - from);
        return new Page(sorted.size(), offset, limit, to < sorted.size() ? to : null, List.copyOf(sorted.subList(from, to)), List.copyOf(diagnostics));
    }
    /**
     * Moves terminal records older than the newest {@code keepRecent} terminal
     * records (plus every unreadable record file) into a new
     * {@code tasks/archive/<timestamp>-<suffix>} directory, where recovery
     * ignores them; an administrator can move files back to restore. Active
     * records are never archived. Synchronized with the worker's own
     * synchronized updates, so a record cannot be saved while it is moved.
     */
    public synchronized ArchiveResult archive(int keepRecent) throws IOException {
        if (keepRecent < 0 || keepRecent > MAX_RECORDS) throw new IllegalArgumentException("keepRecent must be between 0 and 1000");
        var terminal = records.values().stream().filter(task -> !active(task))
            .sorted(Comparator.comparing((Task t) -> Instant.parse(t.createdAt())).reversed().thenComparing(Task::id, Comparator.reverseOrder()))
            .toList();
        var candidates = terminal.size() <= keepRecent ? List.<Task>of() : terminal.subList(keepRecent, terminal.size());
        List<Path> unreadable;
        try (var paths = Files.list(directory)) {
            unreadable = paths.filter(p -> p.getFileName().toString().matches("[a-f0-9-]{36}[.]json")
                && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
                && !records.containsKey(p.getFileName().toString().replaceFirst("[.]json$", ""))).sorted().toList();
        }
        if (candidates.isEmpty() && unreadable.isEmpty())
            return new ArchiveResult(0, 0, records.size(), keepRecent, null);
        Path archiveRoot = directory.resolve("archive");
        if (Files.isSymbolicLink(archiveRoot)) throw new IOException("Task archive directory cannot be a symbolic link");
        Files.createDirectories(archiveRoot);
        String name = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmssSSS").withZone(ZoneOffset.UTC).format(Instant.now())
            + "-" + UUID.randomUUID().toString().substring(0, 8);
        Path archiveDirectory = archiveRoot.resolve(name);
        Files.createDirectory(archiveDirectory);
        int archivedTasks = 0;
        for (Task task : candidates) {
            Path source = directory.resolve(task.id() + ".json");
            if (Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS))
                Files.move(source, archiveDirectory.resolve(task.id() + ".json"), StandardCopyOption.ATOMIC_MOVE);
            records.remove(task.id());
            archivedTasks++;
        }
        var archivedNames = new HashSet<String>();
        for (Path file : unreadable) {
            Files.move(file, archiveDirectory.resolve(file.getFileName().toString()), StandardCopyOption.ATOMIC_MOVE);
            archivedNames.add(file.getFileName().toString());
        }
        if (!archivedNames.isEmpty())
            diagnostics.removeIf(d -> d.startsWith("TASK_UNREADABLE: ") && archivedNames.contains(d.substring("TASK_UNREADABLE: ".length())));
        return new ArchiveResult(archivedTasks, archivedNames.size(), records.size(), keepRecent, "archive/" + name);
    }
    private void run(String id) {
        try {
            Task task = get(id);
            stage(id, "WAITING_ANALYZER");
            var graph = store.analyze(task.sourcePath(), task.dependencyPaths(), value -> stage(id, value));
            synchronized (this) {
                if (closed) return;
                Task done = change(records.get(id), "SUCCEEDED", "COMPLETED", graph.snapshotId(), null, null);
                save(done); records.put(id, done);
            }
        } catch (Exception error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            String code = error instanceof DependencyException d ? d.code() : error instanceof SnapshotReadException ? "SNAPSHOT_UNREADABLE"
                : error instanceof NoSuchFileException ? "SOURCE_NOT_FOUND" : error instanceof IllegalArgumentException ? "INVALID_INPUT"
                : error instanceof IOException || error instanceof UncheckedIOException ? "STORAGE_ERROR" : "ANALYSIS_FAILED";
            synchronized (this) {
                if (closed) return;
                Task task = records.get(id);
                String message = error.getMessage() == null ? "分析未完成，请检查服务日志后重试。" : error.getMessage();
                if (message.length() > 1000) message = message.substring(0, 1000);
                Task failed = change(task, "FAILED", task.stage(), null, code, message);
                records.put(id, failed);
                try { save(failed); } catch (IOException persistenceError) {
                    records.put(id, change(task, "FAILED", task.stage(), null, "TASK_PERSISTENCE_FAILED", "任务记录写入失败，当前结果仅在内存中；请检查数据目录。"));
                }
            }
        }
    }
    private synchronized void stage(String id, String value) {
        if (closed || Thread.currentThread().isInterrupted()) throw new CancellationException("服务正在停止。");
        Task task = change(records.get(id), "RUNNING", value, null, null, null);
        try { save(task); } catch (IOException error) { throw new UncheckedIOException(error); }
        records.put(id, task);
    }
    private static Task change(Task task, String status, String stage, String snapshot, String code, String message) {
        return new Task(task.id(), task.sourcePath(), task.dependencyPaths(), status, stage, task.createdAt(), Instant.now().toString(), snapshot, code, message, task.retryOf());
    }
    private void save(Task task) throws IOException {
        Path pending = Files.createTempFile(directory, "task-", ".tmp");
        try {
            mapper.writeValue(pending.toFile(), task);
            Files.move(pending, directory.resolve(task.id() + ".json"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(pending); }
    }
    @Override @PreDestroy public void close() throws IOException {
        synchronized (this) {
            if (closed) return;
            closed = true;
            executor.shutdownNow();
            for (Task task : new ArrayList<>(records.values())) if (active(task)) {
                Task failed = change(task, "FAILED", task.stage(), null, "SERVER_STOPPED", "服务在任务完成前停止，可手动重试。");
                records.put(task.id(), failed);
                try { save(failed); } catch (IOException error) { diagnostics.add("TASK_SHUTDOWN_WRITE_FAILED: " + task.id()); }
            }
        }
        boolean terminated = false;
        try { terminated = executor.awaitTermination(5, TimeUnit.SECONDS); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        // Keep ownership if an uninterruptible parser is still running; the OS releases it on process exit.
        if (terminated) { lock.release(); lockChannel.close(); }
    }
}
