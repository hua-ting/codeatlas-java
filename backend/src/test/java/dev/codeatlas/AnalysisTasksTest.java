package dev.codeatlas;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.codeatlas.config.AtlasProperties;
import dev.codeatlas.model.Graph;
import dev.codeatlas.parser.JavaAnalyzer;
import dev.codeatlas.store.SnapshotStore;
import dev.codeatlas.task.AnalysisTasks;
import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class AnalysisTasksTest {
    @TempDir Path temp;
    final ObjectMapper mapper = new ObjectMapper();
    AtlasProperties properties() { return new AtlasProperties(List.of(temp), temp.resolve("data"), 100, 100000, List.of()); }
    class ControlledStore extends SnapshotStore {
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        volatile boolean fail;
        ControlledStore() { super(properties(), mapper, new JavaAnalyzer()); }
        @Override public Graph analyze(String source, List<String> dependencies, Consumer<String> progress) throws InterruptedException {
            progress.accept("PARSING"); entered.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("test gate timed out");
            if (fail) throw new IllegalArgumentException("fixture failed");
            return new Graph("a".repeat(64), "fixture", "0.6.0", List.of(), List.of(), List.of(), Map.of(), List.of(), List.of());
        }
    }
    AnalysisTasks.Task finished(AnalysisTasks tasks, String id) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < end) {
            var task = tasks.get(id);
            if (Set.of("SUCCEEDED", "FAILED").contains(task.status())) return task;
            Thread.sleep(10);
        }
        throw new AssertionError("Task stuck: " + tasks.get(id));
    }
    @Test void boundsQueueDeduplicatesActiveRequestsAndPersistsCompletion() throws Exception {
        var store = new ControlledStore();
        String id;
        try (var tasks = new AnalysisTasks(store, properties(), mapper)) {
            id = tasks.submit(temp.resolve("source").toString(), List.of()).id();
            assertTrue(store.entered.await(3, TimeUnit.SECONDS));
            assertEquals("PARSING", tasks.get(id).stage());
            assertEquals(id, tasks.submit(temp.resolve("source/../source").toString(), List.of()).id());
            for (int i = 0; i < 8; i++) tasks.submit(temp.resolve("source" + i).toString(), List.of());
            assertEquals("QUEUE_FULL", assertThrows(AnalysisTasks.TaskRejected.class,
                () -> tasks.submit(temp.resolve("overflow").toString(), List.of())).code());
            assertEquals(9, tasks.list(0, 100).total());
            store.release.countDown();
            for (var task : tasks.list(0, 100).tasks()) assertEquals("SUCCEEDED", finished(tasks, task.id()).status());
        }
        try (var tasks = new AnalysisTasks(store, properties(), mapper)) {
            assertEquals("SUCCEEDED", tasks.get(id).status());
            assertEquals(9, tasks.list(0, 100).total());
        }
    }
    @Test void failedTaskCanRetryAndRetryReusesActiveRequest() throws Exception {
        var store = new ControlledStore(); store.fail = true; store.release.countDown();
        String failedId;
        try (var tasks = new AnalysisTasks(store, properties(), mapper)) {
            failedId = tasks.submit(temp.toString(), List.of()).id();
            assertEquals("INVALID_INPUT", finished(tasks, failedId).errorCode());
        }
        var retryStore = new ControlledStore();
        try (var tasks = new AnalysisTasks(retryStore, properties(), mapper)) {
            var retry = tasks.retry(failedId);
            assertEquals(failedId, retry.retryOf()); assertNotEquals(failedId, retry.id());
            assertTrue(retryStore.entered.await(3, TimeUnit.SECONDS));
            assertEquals(retry.id(), tasks.retry(failedId).id());
            retryStore.release.countDown();
            assertEquals("SUCCEEDED", finished(tasks, retry.id()).status());
            assertThrows(AnalysisTasks.TaskRejected.class, () -> tasks.retry(retry.id()));
        }
    }
    @Test void restartMarksInterruptedTasksFailedAndReportsCorruptRecords() throws Exception {
        Path directory = Files.createDirectories(properties().dataDir().resolve("tasks"));
        String now = Instant.now().toString(), id = UUID.randomUUID().toString();
        mapper.writeValue(directory.resolve(id + ".json").toFile(), new AnalysisTasks.Task(id, temp.toString(), List.of(),
            "RUNNING", "PARSING", now, now, null, null, null, null));
        Files.writeString(directory.resolve(UUID.randomUUID() + ".json"), "{broken");
        try (var tasks = new AnalysisTasks(new ControlledStore(), properties(), mapper)) {
            assertEquals("FAILED", tasks.get(id).status()); assertEquals("SERVER_RESTART", tasks.get(id).errorCode());
            assertEquals(1, tasks.list(0, 10).diagnostics().size());
            assertThrows(IllegalArgumentException.class, () -> tasks.get("../escape"));
            assertThrows(NoSuchFileException.class, () -> tasks.get(UUID.randomUUID().toString()));
            assertThrows(IllegalArgumentException.class, () -> tasks.list(0, 101));
        }
    }
    @Test void exclusiveWriterLockAndShutdownFailPendingTasks() throws Exception {
        var store = new ControlledStore();
        String id, queued;
        try (var tasks = new AnalysisTasks(store, properties(), mapper)) {
            assertThrows(IOException.class, () -> new AnalysisTasks(store, properties(), mapper));
            id = tasks.submit(temp.toString(), List.of()).id();
            assertTrue(store.entered.await(3, TimeUnit.SECONDS));
            queued = tasks.submit(temp.resolve("next").toString(), List.of()).id();
        }
        try (var tasks = new AnalysisTasks(new ControlledStore(), properties(), mapper)) {
            assertEquals("SERVER_STOPPED", tasks.get(id).errorCode());
            assertEquals("SERVER_STOPPED", tasks.get(queued).errorCode());
        }
    }
    private void seedTask(Path directory, String id, String createdAt) throws Exception {
        mapper.writeValue(directory.resolve(id + ".json").toFile(), new AnalysisTasks.Task(id, temp.toString(), List.of(),
            "SUCCEEDED", "COMPLETED", createdAt, createdAt, "a".repeat(64), null, null, null));
    }
    @Test void archivesOldTerminalAndUnreadableRecordsRecoverably() throws Exception {
        Path directory = Files.createDirectories(properties().dataDir().resolve("tasks"));
        String oldest = UUID.randomUUID().toString(), middle = UUID.randomUUID().toString(), newest = UUID.randomUUID().toString();
        seedTask(directory, oldest, "2026-01-01T00:00:00Z");
        seedTask(directory, middle, "2026-01-01T00:00:01Z");
        seedTask(directory, newest, "2026-01-01T00:00:02Z");
        Files.writeString(directory.resolve(UUID.randomUUID() + ".json"), "{broken");
        try (var tasks = new AnalysisTasks(new ControlledStore(), properties(), mapper)) {
            assertEquals(1, tasks.list(0, 10).diagnostics().size());
            var result = tasks.archive(1);
            assertEquals(2, result.archivedTasks());
            assertEquals(1, result.archivedUnreadable());
            assertEquals(1, result.remainingRecords());
            assertEquals(1, result.keepRecent());
            assertTrue(result.archiveDirectory().startsWith("archive/"));
            assertEquals(newest, tasks.get(newest).id());
            assertThrows(NoSuchFileException.class, () -> tasks.get(oldest));
            assertTrue(tasks.list(0, 10).diagnostics().isEmpty());
            Path archivedDir = directory.resolve(result.archiveDirectory());
            try (var files = Files.list(archivedDir)) { assertEquals(3, files.count()); }
            assertTrue(Files.isRegularFile(archivedDir.resolve(oldest + ".json")));
        }
        // Archived files live in a subdirectory recovery ignores, and can be moved back.
        try (var tasks = new AnalysisTasks(new ControlledStore(), properties(), mapper)) {
            assertEquals(1, tasks.list(0, 10).total());
            assertTrue(tasks.list(0, 10).diagnostics().isEmpty());
            assertThrows(NoSuchFileException.class, () -> tasks.get(middle));
        }
    }
    @Test void archiveNeverTouchesActiveTasksAndValidatesKeepRecent() throws Exception {
        var store = new ControlledStore();
        try (var tasks = new AnalysisTasks(store, properties(), mapper)) {
            String id = tasks.submit(temp.toString(), List.of()).id();
            assertTrue(store.entered.await(3, TimeUnit.SECONDS));
            var during = tasks.archive(0);
            assertEquals(0, during.archivedTasks());
            assertEquals(1, during.remainingRecords());
            assertEquals("RUNNING", tasks.get(id).status());
            assertThrows(IllegalArgumentException.class, () -> tasks.archive(-1));
            assertThrows(IllegalArgumentException.class, () -> tasks.archive(1001));
            store.release.countDown();
            assertEquals("SUCCEEDED", finished(tasks, id).status());
            var after = tasks.archive(0);
            assertEquals(1, after.archivedTasks());
            assertEquals(0, after.remainingRecords());
            assertThrows(NoSuchFileException.class, () -> tasks.get(id));
        }
    }
    @Test void writeFailureIsReportedWithoutLeavingTaskRunning() throws Exception {
        var store = new ControlledStore();
        try (var tasks = new AnalysisTasks(store, properties(), mapper)) {
            String id = tasks.submit(temp.toString(), List.of()).id();
            assertTrue(store.entered.await(3, TimeUnit.SECONDS));
            Path record = properties().dataDir().resolve("tasks").resolve(id + ".json");
            Files.delete(record); Files.createDirectory(record); Files.writeString(record.resolve("block"), "fixture");
            store.release.countDown();
            assertEquals("TASK_PERSISTENCE_FAILED", finished(tasks, id).errorCode());
        }
    }
}
