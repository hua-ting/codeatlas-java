package dev.codeatlas;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.codeatlas.api.RepositoryController;
import dev.codeatlas.config.AtlasProperties;
import dev.codeatlas.model.Graph;
import dev.codeatlas.parser.JavaAnalyzer;
import dev.codeatlas.store.SnapshotStore;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SnapshotStoreTest {
    @TempDir Path temporary;
    private SnapshotStore store() {
        return new SnapshotStore(new AtlasProperties(List.of(temporary.resolve("repos")), temporary.resolve("data"), 300, 1024 * 1024, List.of()), new ObjectMapper(), new JavaAnalyzer());
    }
    private Path write(String repository, String file, String source) throws Exception {
        Path root = temporary.resolve("repos").resolve(repository);
        Path path = root.resolve("src/main/java/demo/" + file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, source);
        return root;
    }
    private Graph analyze(String source) throws Exception { return store().analyze(write("test", "Example.java", source).toString()); }

    @Test void overloadedMethodsHaveDistinctKeysAndCorrectTargets() throws Exception {
        Graph graph = analyze("""
            package demo;
            class Example {
                void run() { find(1L); find("one"); }
                void find(long id) {}
                void find(String name) {}
            }
            """);
        var calls = graph.edges().stream().filter(e -> e.kind().equals("CALLS")).toList();
        assertEquals(2, calls.size());
        assertTrue(calls.stream().allMatch(e -> e.resolution().equals("RESOLVED")));
        assertEquals(2, calls.stream().map(Graph.Edge::target).distinct().count());
        assertTrue(calls.stream().anyMatch(e -> e.target().endsWith("Example.find(long)")));
        assertTrue(calls.stream().anyMatch(e -> e.target().endsWith("Example.find(java.lang.String)")));
    }

    @Test void constructorInjectionIsExplicitlyInferred() throws Exception {
        Graph graph = analyze("""
            package demo;
            import org.springframework.stereotype.Service;
            import org.springframework.web.bind.annotation.*;
            interface ServiceApi { void work(); }
            @Service class Worker implements ServiceApi { public void work() {} }
            @RestController class Example {
                private final ServiceApi service;
                Example(ServiceApi service) { this.service = service; }
                @GetMapping public void run() { service.work(); }
            }
            """);
        assertEquals(1, graph.nodes().stream().filter(Graph.Symbol::entryPoint).count());
        assertTrue(graph.edges().stream().anyMatch(e -> e.target() != null && e.target().endsWith("Worker.work()") && e.resolution().equals("INFERRED")));
        assertTrue(graph.edges().stream().anyMatch(e -> e.target() != null && e.target().endsWith("ServiceApi.work()") && e.resolution().equals("RESOLVED")));
    }

    @Test void constructorsAreIndexedAndCreationCallsAreResolved() throws Exception {
        Graph graph = analyze("""
            package demo;
            class Example {
                static Example create() { return new Example(1L); }
                static Object makeOther() { return new Other(); }
                static Object makeBuilder() { return new StringBuilder(); }
                Example() { this(2L); }
                Example(long id) { noop(); }
                void noop() {}
            }
            class Other {}
            """);
        assertEquals("0.7.0", graph.analyzerVersion());
        var constructors = graph.nodes().stream().filter(n -> n.kind().equals("METHOD") && n.name().startsWith("Example(")).toList();
        assertEquals(List.of("Example()", "Example(long)"),
            constructors.stream().map(Graph.Symbol::name).sorted().toList());
        var creation = graph.edges().stream().filter(e -> e.expression().equals("new Example(1L)")).toList();
        assertEquals(1, creation.size());
        assertEquals("RESOLVED", creation.get(0).resolution());
        assertEquals("JAVA_DECLARATION", creation.get(0).reasonCode());
        assertTrue(creation.get(0).target().endsWith("Example(long)"), creation.get(0).target());
        var explicit = graph.edges().stream().filter(e -> e.expression().startsWith("this(2L)")).toList();
        assertEquals(1, explicit.size());
        assertEquals("RESOLVED", explicit.get(0).resolution());
        assertTrue(explicit.get(0).target().endsWith("Example(long)"), explicit.get(0).target());
        var insideConstructor = graph.edges().stream().filter(e -> e.expression().equals("noop()")).toList();
        assertEquals(1, insideConstructor.size());
        assertEquals("RESOLVED", insideConstructor.get(0).resolution());
        assertTrue(insideConstructor.get(0).source().endsWith("Example(long)"), insideConstructor.get(0).source());
        var implicit = graph.edges().stream().filter(e -> e.expression().equals("new Other()")).toList();
        assertEquals(1, implicit.size());
        assertEquals("UNRESOLVED", implicit.get(0).resolution());
        assertEquals("UNSUPPORTED_DECLARATION", implicit.get(0).reasonCode());
        assertNull(implicit.get(0).target());
        var external = graph.edges().stream().filter(e -> e.expression().equals("new StringBuilder()")).toList();
        assertEquals(1, external.size());
        assertEquals("EXTERNAL_DECLARATION", external.get(0).reasonCode());
        assertEquals("JDK", external.get(0).declarationOrigin());
    }

    @Test void recordAndEnumExplicitMembersAreIndexedButImplicitOnesAreNotInvented() throws Exception {
        Graph graph = analyze("""
            package demo;
            record Point(int x, int y) {
                int sum() { return x + y; }
            }
            enum State { READY; boolean ready() { return true; } }
            class Example {
                int run(Point point) { return point.sum() + point.x(); }
                void touch() { State.READY.ready(); }
                Point make() { return new Point(1, 2); }
            }
            """);
        var point = graph.nodes().stream().filter(n -> n.name().equals("Point")).findFirst().orElseThrow();
        assertEquals("RECORD", point.kind());
        var state = graph.nodes().stream().filter(n -> n.name().equals("State")).findFirst().orElseThrow();
        assertEquals("ENUM", state.kind());
        assertTrue(graph.nodes().stream().anyMatch(n -> n.id().contains("Point.sum()")));
        assertTrue(graph.nodes().stream().anyMatch(n -> n.id().contains("State.ready()")));
        assertTrue(graph.diagnostics().stream().anyMatch(d -> d.startsWith("RECORD_ENUM_SCOPE")));

        var sum = graph.edges().stream().filter(e -> e.expression().equals("point.sum()")).findFirst().orElseThrow();
        assertEquals("RESOLVED", sum.resolution());
        assertTrue(sum.target().contains("Point.sum()"), sum.target());
        var accessor = graph.edges().stream().filter(e -> e.expression().equals("point.x()")).findFirst().orElseThrow();
        assertEquals("UNRESOLVED", accessor.resolution());
        assertEquals("UNSUPPORTED_DECLARATION", accessor.reasonCode());
        assertNull(accessor.target());
        assertEquals("demo.Point.x()", accessor.declaredSignature());
        var ready = graph.edges().stream().filter(e -> e.expression().equals("State.READY.ready()")).findFirst().orElseThrow();
        assertEquals("RESOLVED", ready.resolution());
        var canonical = graph.edges().stream().filter(e -> e.expression().equals("new Point(1, 2)")).findFirst().orElseThrow();
        assertEquals("UNRESOLVED", canonical.resolution());
        assertEquals("UNSUPPORTED_DECLARATION", canonical.reasonCode());
        assertNull(canonical.target());
    }

    @Test void multipleBeansRemainAmbiguous() throws Exception {
        Graph graph = analyze("""
            package demo;
            import org.springframework.stereotype.Service;
            import org.springframework.beans.factory.annotation.Autowired;
            interface ServiceApi { void work(); }
            @Service class First implements ServiceApi { public void work() {} }
            @Service class Second implements ServiceApi { public void work() {} }
            class Example { @Autowired ServiceApi service; void run() { service.work(); } }
            """);
        assertEquals(2, graph.edges().stream().filter(e -> e.resolution().equals("AMBIGUOUS")).count());
        assertFalse(graph.edges().stream().anyMatch(e -> e.resolution().equals("INFERRED")));
    }

    @Test void qualifierSelectsCandidateButStillDoesNotClaimRuntimeCertainty() throws Exception {
        Graph graph = analyze("""
            package demo;
            import org.springframework.stereotype.Service;
            import org.springframework.beans.factory.annotation.*;
            interface ServiceApi { void work(); }
            @Service("first") class First implements ServiceApi { public void work() {} }
            @Service("second") class Second implements ServiceApi { public void work() {} }
            class Example { @Autowired @Qualifier("second") ServiceApi service; void run() { service.work(); } }
            """);
        var inferred = graph.edges().stream().filter(e -> e.resolution().equals("INFERRED")).toList();
        assertEquals(1, inferred.size());
        assertTrue(inferred.getFirst().target().endsWith("Second.work()"));
    }

    @Test void shadowingParameterIsNotTreatedAsInjectedField() throws Exception {
        Graph graph = analyze("""
            package demo;
            import org.springframework.stereotype.Service;
            import org.springframework.beans.factory.annotation.Autowired;
            interface ServiceApi { void work(); }
            @Service class Worker implements ServiceApi { public void work() {} }
            class Example { @Autowired ServiceApi service; void run(ServiceApi service) { service.work(); } }
            """);
        assertFalse(graph.edges().stream().anyMatch(e -> e.resolution().equals("INFERRED")));
    }

    @Test void oldSnapshotSurvivesSourceEditsAndStoreRestart() throws Exception {
        Path root = write("test", "Example.java", "package demo;\nclass Example { void before() {} }\n");
        SnapshotStore first = store();
        Graph old = first.analyze(root.toString());
        assertEquals(old.snapshotId(), first.analyze(root.toString()).snapshotId());
        write("test", "Example.java", "package demo;\nclass Example { void after() {} }\n");
        Graph updated = first.analyze(root.toString());
        assertNotEquals(old.snapshotId(), updated.snapshotId());
        assertTrue(store().source(old.snapshotId(), "src/main/java/demo/Example.java", 2, 2).content().contains("before()"));
        assertTrue(store().source(updated.snapshotId(), "src/main/java/demo/Example.java", 2, 2).content().contains("after()"));
        assertThrows(NoSuchFileException.class, () -> store().source(old.snapshotId(), "../../pom.xml", 1, 1));
        assertThrows(IllegalArgumentException.class, () -> store().source(old.snapshotId(), "src/main/java/demo/Example.java", 0, 2));
    }

    @Test void rejectsOutsideRootsAndOversizedFiles() throws Exception {
        Path root = write("test", "Example.java", "class Example {}");
        assertThrows(IllegalArgumentException.class, () -> store().analyze(temporary.toString()));
        SnapshotStore small = new SnapshotStore(new AtlasProperties(List.of(root), temporary.resolve("data"), 300, 4, List.of()), new ObjectMapper(), new JavaAnalyzer());
        assertThrows(IllegalArgumentException.class, () -> small.analyze(root.toString()));
    }

    @Test void parseFailuresAreReportedAndResourcesArePreserved() throws Exception {
        Path root = write("test", "Broken.java", "class Broken { void incomplete(");
        Files.writeString(root.resolve("mapper.xml"), "<mapper>SQL evidence</mapper>");
        Graph graph = store().analyze(root.toString());
        assertTrue(graph.diagnostics().stream().anyMatch(d -> d.startsWith("PARSE_FAILED")));
        assertEquals("<mapper>SQL evidence</mapper>", store().source(graph.snapshotId(), "mapper.xml", 1, 1).content());
    }

    @Test void recursiveTraceTerminatesAndUnknownSymbolsFail() throws Exception {
        Graph graph = analyze("package demo; class Example { void run() { run(); } }");
        var controller = new RepositoryController(store());
        String method = graph.nodes().stream().filter(n -> n.kind().equals("METHOD")).findFirst().orElseThrow().id();
        assertEquals(1, controller.trace(graph.snapshotId(), method, 8).edges().size());
        assertThrows(NoSuchFileException.class, () -> controller.trace(graph.snapshotId(), "missing", 3));
        assertThrows(IllegalArgumentException.class, () -> controller.trace(graph.snapshotId(), method, 9));
    }

    @Test void historyMetadataSurvivesRestartAndDuplicateAnalysisWithoutRewritingEvidence() throws Exception {
        Path root = write("same", "Example.java", "class Example { void run() {} }");
        var first = store().analyze(root.toString());
        byte[] bytes = Files.readAllBytes(temporary.resolve("data/" + first.snapshotId() + ".json"));
        var item = store().history(0, 10).snapshots().getFirst();
        assertEquals(first.snapshotId(), item.snapshotId());
        assertEquals(root.toRealPath().toString(), item.sourcePath());
        assertNotNull(java.time.Instant.parse(item.createdAt()));
        assertEquals(1, item.fileCount());
        assertEquals(0, item.dependencyCount());
        assertEquals(first.snapshotId(), store().analyze(root.toString()).snapshotId());
        assertEquals(item, store().history(0, 10).snapshots().getFirst());
        assertArrayEquals(bytes, Files.readAllBytes(temporary.resolve("data/" + first.snapshotId() + ".json")));
    }

    @Test void legacyHistoryNeverInventsTimeOrSourceAndDoesNotRewriteSnapshots() throws Exception {
        var old = analyze("class Example {}");
        Path file = temporary.resolve("data/" + old.snapshotId() + ".json");
        Files.delete(temporary.resolve("data/history/" + old.snapshotId() + ".json"));
        byte[] bytes = Files.readAllBytes(file);
        var item = store().history(0, 10).snapshots().getFirst();
        assertNull(item.createdAt()); assertNull(item.sourcePath());
        assertArrayEquals(bytes, Files.readAllBytes(file));
        assertEquals(old.snapshotId(), store().analyze(temporary.resolve("repos/test").toString()).snapshotId());
        assertNull(store().history(0, 10).snapshots().getFirst().createdAt());
    }

    @Test void sameNamedRepositoriesAreDistinguishedBySourceAndSnapshot() throws Exception {
        Path first = write("a/shop", "Example.java", "class Example {}");
        Path second = write("b/shop", "Example.java", "class Example {}");
        store().analyze(first.toString()); store().analyze(second.toString());
        var history = store().history(0, 10);
        assertEquals(2, history.total());
        assertTrue(history.snapshots().stream().allMatch(s -> s.repositoryName().equals("shop")));
        assertEquals(2, history.snapshots().stream().map(SnapshotStore.HistoryItem::sourcePath).distinct().count());
        assertEquals(2, history.snapshots().stream().map(SnapshotStore.HistoryItem::snapshotId).distinct().count());
    }

    @Test void historyPagesSortByRecordedTimeAndPutUnknownTimesLast() throws Exception {
        var ids = new ArrayList<String>();
        for (int i = 0; i < 3; i++) ids.add(store().analyze(write("repo" + i, "Example.java", "class Example {}").toString()).snapshotId());
        var mapper = new ObjectMapper();
        mapper.writeValue(temporary.resolve("data/history/" + ids.get(0) + ".json").toFile(),
            new SnapshotStore.SnapshotMetadata(ids.get(0), "2026-12-01T00:00:00Z", temporary.toString()));
        mapper.writeValue(temporary.resolve("data/history/" + ids.get(1) + ".json").toFile(),
            new SnapshotStore.SnapshotMetadata(ids.get(1), "2026-12-01T00:00:00.100Z", temporary.toString()));
        Files.delete(temporary.resolve("data/history/" + ids.get(2) + ".json"));
        assertEquals(ids.get(1), store().history(0, 1).snapshots().getFirst().snapshotId());
        assertEquals(1, store().history(0, 1).nextOffset());
        assertEquals(ids.get(0), store().history(1, 1).snapshots().getFirst().snapshotId());
        assertEquals(ids.get(2), store().history(2, 1).snapshots().getFirst().snapshotId());
        assertNull(store().history(2, 1).nextOffset());
        assertTrue(store().history(Integer.MAX_VALUE, 1).snapshots().isEmpty());
    }

    @Test void corruptAndMissingRecordsDoNotBreakHistoryOrAlterGoodSnapshots() throws Exception {
        var good = analyze("class Example {}");
        Path data = temporary.resolve("data");
        Files.writeString(data.resolve("a".repeat(64) + ".json"), "{broken");
        Files.writeString(data.resolve("b".repeat(64) + ".json"), "{}");
        Files.writeString(data.resolve("unfinished.tmp"), "unfinished");
        Files.writeString(data.resolve("history/" + good.snapshotId() + ".json"), "{broken");
        var page = store().history(0, 10);
        assertEquals(1, page.total()); assertEquals(3, page.diagnostics().size());
        assertNull(page.snapshots().getFirst().createdAt());
        assertThrows(dev.codeatlas.store.SnapshotReadException.class, () -> store().get("a".repeat(64)));
        assertThrows(dev.codeatlas.store.SnapshotReadException.class, () -> store().get("b".repeat(64)));
        Files.delete(data.resolve(good.snapshotId() + ".json"));
        assertEquals(0, store().history(0, 10).total());
        assertThrows(NoSuchFileException.class, () -> store().get(good.snapshotId()));
    }

    @Test void emptyHistoryAndInvalidPaginationAreHandled() throws Exception {
        assertEquals(0, store().history(0, 10).total());
        assertThrows(IllegalArgumentException.class, () -> store().history(-1, 10));
        assertThrows(IllegalArgumentException.class, () -> store().history(0, 0));
        assertThrows(IllegalArgumentException.class, () -> store().history(0, 101));
    }

    @Test void archivesSnapshotAndMetadataRecoverably() throws Exception {
        var store = store();
        var graph = store.analyze(write("test", "Example.java", "package demo;\nclass Example {}").toString());
        assertEquals(1, store.history(0, 10).total());
        var result = store.archiveSnapshot(graph.snapshotId());
        assertTrue(result.snapshotReadable());
        assertTrue(result.metadataArchived());
        assertTrue(result.archiveDirectory().startsWith("archive/"));
        assertThrows(NoSuchFileException.class, () -> store.get(graph.snapshotId()));
        assertEquals(0, store.history(0, 10).total());
        Path data = temporary.resolve("data");
        Path archived = data.resolve(result.archiveDirectory());
        assertTrue(Files.isRegularFile(archived.resolve("snapshot/" + graph.snapshotId() + ".json")));
        assertTrue(Files.isRegularFile(archived.resolve("history/" + graph.snapshotId() + ".json")));
        // Moving both files back (the documented admin restore) brings the snapshot back.
        Files.move(archived.resolve("snapshot/" + graph.snapshotId() + ".json"), data.resolve(graph.snapshotId() + ".json"));
        Files.createDirectories(data.resolve("history"));
        Files.move(archived.resolve("history/" + graph.snapshotId() + ".json"), data.resolve("history/" + graph.snapshotId() + ".json"));
        assertEquals(graph.snapshotId(), store.get(graph.snapshotId()).snapshotId());
        assertEquals(1, store.history(0, 10).total());
        assertThrows(NoSuchFileException.class, () -> store.archiveSnapshot("0".repeat(64)));
        assertThrows(IllegalArgumentException.class, () -> store.archiveSnapshot("not-a-snapshot"));
    }

    @Test void corruptSnapshotCanBeArchivedForCleanup() throws Exception {
        var store = store();
        Path data = Files.createDirectories(temporary.resolve("data"));
        String corruptId = "e".repeat(64);
        Files.writeString(data.resolve(corruptId + ".json"), "{broken");
        var result = store.archiveSnapshot(corruptId);
        assertFalse(result.snapshotReadable());
        assertFalse(result.metadataArchived());
        assertThrows(NoSuchFileException.class, () -> store.get(corruptId));
        assertEquals(0, store.history(0, 10).total());
    }

    @Test void metadataWriteFailureDoesNotPublishAnIncompleteSnapshot() throws Exception {
        Path root = write("test", "Example.java", "class Example {}");
        Path data = Files.createDirectories(temporary.resolve("data"));
        Files.writeString(data.resolve("history"), "blocks directory creation");
        assertThrows(java.io.IOException.class, () -> store().analyze(root.toString()));
        try (var files = Files.list(data)) { assertEquals(List.of("history"), files.map(p -> p.getFileName().toString()).toList()); }
        assertEquals(0, store().history(0, 10).total());
    }
}
