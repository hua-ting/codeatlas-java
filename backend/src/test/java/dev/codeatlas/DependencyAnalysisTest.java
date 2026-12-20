package dev.codeatlas;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.codeatlas.config.AtlasProperties;
import dev.codeatlas.dependency.*;
import dev.codeatlas.model.Graph;
import dev.codeatlas.parser.JavaAnalyzer;
import dev.codeatlas.store.SnapshotStore;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class DependencyAnalysisTest {
    @TempDir Path temporary;
    private AtlasProperties properties() {
        return new AtlasProperties(List.of(temporary.resolve("repos")), temporary.resolve("data"),
            100, 1024 * 1024, List.of(temporary.resolve("deps")));
    }
    private SnapshotStore store() { return new SnapshotStore(properties(), new ObjectMapper(), new JavaAnalyzer()); }
    private Path source(String text) throws Exception {
        Path root = Files.createDirectories(temporary.resolve("repos/project"));
        Files.writeString(root.resolve("Use.java"), text);
        return root;
    }
    private Graph analyze(Path source, Path... jars) throws Exception {
        return store().analyze(source.toString(), Arrays.stream(jars).map(Path::toString).toList());
    }
    private Graph.Edge call(Graph graph, String expression) {
        return graph.edges().stream().filter(e -> expression.equals(e.expression())).findFirst().orElseThrow();
    }
    private Path library(String name, String method) throws Exception {
        return DependencyFixtures.library(temporary.resolve("compile-" + UUID.randomUUID()), temporary.resolve("deps/" + name), method);
    }
    private void rejected(String code, Path source, Path... jars) throws Exception {
        var error = assertThrows(DependencyException.class, () -> analyze(source, jars));
        assertEquals(code, error.code(), error.getMessage());
        try (var files = Files.list(temporary.resolve("data"))) { assertEquals(0, files.count()); }
    }

    @Test void resolvesExternalSignaturesWithoutExecutingInitializers() throws Exception {
        System.clearProperty("codeatlas.fixture.executed");
        Path root = source("class Use { String run() { return fixture.Library.hello(); } }");
        Path jar = library("library.jar", "hello");
        assertEquals("SYMBOL_NOT_FOUND", call(analyze(root), "fixture.Library.hello()").reasonCode());
        Graph graph = analyze(root, jar);
        var edge = call(graph, "fixture.Library.hello()");
        assertEquals("EXTERNAL_DECLARATION", edge.reasonCode());
        assertEquals("fixture.Library.hello()", edge.declaredSignature());
        assertEquals("library.jar@" + graph.dependencies().getFirst().sha256(), edge.declarationOrigin());
        assertNull(edge.target());
        assertEquals("UNRESOLVED", edge.resolution());
        assertNull(System.getProperty("codeatlas.fixture.executed"));
    }

    @Test void followsGenericInheritedReturnTypeBackToProjectSource() throws Exception {
        Path root = source("import fixture.Base; class Item { void touch() {} } "
            + "class Repo extends Base<Item> {} class Use { void run(Repo repo) { repo.first().touch(); } }");
        Path jar = DependencyFixtures.jar(temporary.resolve("deps/generics.jar"),
            DependencyFixtures.compile(temporary.resolve("compile"), Map.of("fixture/Base.java",
                "package fixture; public class Base<T> { public T first() { return null; } }")), false);
        var graph = analyze(root, jar);
        assertEquals("EXTERNAL_DECLARATION", call(graph, "repo.first()").reasonCode());
        assertEquals("JAVA_DECLARATION", call(graph, "repo.first().touch()").reasonCode());
        assertTrue(call(graph, "repo.first().touch()").target().contains("Item.touch()"));
    }

    @Test void preservesOldSnapshotAfterJarReplacementDeletionAndStoreRestart() throws Exception {
        Path root = source("class Use { void run() { fixture.Library.hello(); } }");
        Path jar = library("library.jar", "hello");
        Graph old = analyze(root, jar);
        library("library.jar", "changed");
        Graph changed = analyze(root, jar);
        assertNotEquals(old.snapshotId(), changed.snapshotId());
        assertNotEquals(old.dependencies(), changed.dependencies());
        assertEquals("SYMBOL_NOT_FOUND", call(changed, "fixture.Library.hello()").reasonCode());
        Files.delete(jar);
        assertEquals(old, store().get(old.snapshotId()));
        assertEquals(changed, store().get(changed.snapshotId()));
        try (var files = Files.list(temporary.resolve("data"))) {
            assertEquals(Set.of(old.snapshotId() + ".json", changed.snapshotId() + ".json", "history"),
                new HashSet<>(files.map(p -> p.getFileName().toString()).toList()));
        }
        assertTrue(store().history(0, 10).snapshots().stream().allMatch(s -> s.dependencyCount() == 1));
    }

    @Test void canonicalizesOrderAndDeduplicatesSamePath() throws Exception {
        Path root = source("class Use {}");
        Path one = library("a.jar", "hello");
        Path two = DependencyFixtures.jar(temporary.resolve("deps/b.jar"),
            DependencyFixtures.compile(temporary.resolve("other"), Map.of("Other.java", "public class Other {}")), false);
        Graph first = analyze(root, one, two);
        assertEquals(first.snapshotId(), analyze(root, two, one, one).snapshotId());
        assertEquals(2, first.dependencies().size());
    }

    @Test void rejectsDuplicateTypesWithoutPublishingOrLeakingStaging() throws Exception {
        Path root = source("class Use {}");
        rejected("DEPENDENCY_CLASS_CONFLICT", root, library("a.jar", "hello"), library("b.jar", "hello"));
    }

    @Test void rejectsMissingOutsideAndInvalidPaths() throws Exception {
        Path root = source("class Use {}");
        rejected("DEPENDENCY_NOT_FOUND", root, temporary.resolve("missing.jar"));
        Path outside = Files.writeString(temporary.resolve("outside.jar"), "not a jar");
        rejected("DEPENDENCY_OUTSIDE_ROOT", root, outside);
        Path directory = Files.createDirectories(temporary.resolve("deps/directory.jar"));
        rejected("INVALID_DEPENDENCY_PATH", root, directory);
        var error = assertThrows(DependencyException.class,
            () -> store().analyze(root.toString(), List.of(" ")));
        assertEquals("INVALID_DEPENDENCY_PATH", error.code());
    }

    @Test void rejectsCorruptEmptyTraversalAndTruncatedClasses() throws Exception {
        Path root = source("class Use {}");
        Path deps = Files.createDirectories(temporary.resolve("deps"));
        rejected("INVALID_DEPENDENCY_JAR", root, Files.writeString(deps.resolve("corrupt.jar"), "oops"));
        rejected("DEPENDENCY_NO_CLASSES", root, DependencyFixtures.jar(deps.resolve("sources.jar"),
            Map.of("X.java", "class X {}".getBytes()), false));
        byte[] header = {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe, 0, 0, 0, 65};
        rejected("UNSUPPORTED_JAR_LAYOUT", root, DependencyFixtures.jar(deps.resolve("traversal.jar"),
            Map.of("../X.class", header), false));
        rejected("INVALID_CLASS_FILE", root, DependencyFixtures.jar(deps.resolve("truncated.jar"),
            Map.of("X.class", header), false));
        header[7] = 66;
        rejected("UNSUPPORTED_BYTECODE_VERSION", root, DependencyFixtures.jar(deps.resolve("future.jar"),
            Map.of("X.class", header), false));
    }

    @Test void rejectsClassNameMismatchAndFilesystemCaseCollision() throws Exception {
        Path root = source("class Use {}");
        byte[] bytes = DependencyFixtures.compile(temporary.resolve("compile"),
            Map.of("X.java", "public class X {}")).get("X.class");
        rejected("INVALID_CLASS_FILE", root, DependencyFixtures.jar(temporary.resolve("deps/mismatch.jar"),
            Map.of("Other.class", bytes), false));
        rejected("DEPENDENCY_CASE_CONFLICT", root, DependencyFixtures.jar(temporary.resolve("deps/case.jar"),
            Map.of("X.class", bytes, "x.class", bytes), false));
    }

    @Test void boundsCompressedFilesExpandedClassesAndManifest() throws Exception {
        Path root = source("class Use {}");
        Path huge = temporary.resolve("deps/huge.jar");
        Files.createDirectories(huge.getParent());
        try (var file = new java.io.RandomAccessFile(huge.toFile(), "rw")) {
            file.setLength(DependencyLoader.MAX_JAR_BYTES + 1);
        }
        rejected("DEPENDENCY_SIZE_LIMIT", root, huge);
        rejected("DEPENDENCY_EXPANSION_LIMIT", root, DependencyFixtures.jar(temporary.resolve("deps/expanded.jar"),
            Map.of("X.class", new byte[4 * 1024 * 1024 + 1]), false));
        Path manifest = temporary.resolve("deps/manifest.jar");
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(manifest))) {
            zip.putNextEntry(new java.util.zip.ZipEntry("META-INF/MANIFEST.MF"));
            zip.write(new byte[65537]);
            zip.closeEntry();
        }
        rejected("DEPENDENCY_MANIFEST_LIMIT", root, manifest);
    }

    @Test void rejectsPackageCaseCollisionsEvenWhenClassNamesDiffer() throws Exception {
        Path root = source("class Use {}");
        var entries = new TreeMap<>(DependencyFixtures.compile(temporary.resolve("upper"),
            Map.of("Upper.java", "package P; public class Upper {}")));
        entries.putAll(DependencyFixtures.compile(temporary.resolve("lower"),
            Map.of("Lower.java", "package p; public class Lower {}")));
        rejected("DEPENDENCY_CASE_CONFLICT", root,
            DependencyFixtures.jar(temporary.resolve("deps/package-case.jar"), entries, false));
    }

    @Test void selectsHighestSupportedMultiReleaseVersionOnlyWhenEnabled() throws Exception {
        Path root = source("class Use { void run() { fixture.Library.v21(); } }");
        Map<String, byte[]> entries = new TreeMap<>();
        for (int version : List.of(0, 17, 21, 22)) {
            var compiled = DependencyFixtures.compile(temporary.resolve("compile-" + version),
                Map.of("fixture/Library.java", "package fixture; public class Library { public static void v" + version + "() {} }"));
            entries.put((version == 0 ? "" : "META-INF/versions/" + version + "/") + "fixture/Library.class",
                compiled.get("fixture/Library.class"));
        }
        Path jar = DependencyFixtures.jar(temporary.resolve("deps/multi.jar"), entries, true);
        assertEquals("EXTERNAL_DECLARATION", call(analyze(root, jar), "fixture.Library.v21()").reasonCode());
        DependencyFixtures.jar(jar, entries, false);
        assertEquals("SYMBOL_NOT_FOUND", call(analyze(root, jar), "fixture.Library.v21()").reasonCode());
    }

    @Test void sourceWinsOverDependencyAndOldJsonRemainsReadable() throws Exception {
        Path root = source("class Use { void run() { fixture.Library.hello(); } }");
        Path packageDir = Files.createDirectories(root.resolve("fixture"));
        Files.writeString(packageDir.resolve("Library.java"),
            "package fixture; public class Library { public static void hello() {} }");
        Graph graph = analyze(root, library("library.jar", "hello"));
        assertEquals("JAVA_DECLARATION", call(graph, "fixture.Library.hello()").reasonCode());
        assertTrue(graph.diagnostics().contains("SOURCE_SHADOWS_DEPENDENCY fixture.Library"));
        var mapper = new ObjectMapper();
        var json = mapper.valueToTree(graph);
        ((com.fasterxml.jackson.databind.node.ObjectNode) json).remove("dependencies");
        for (var edge : json.path("edges"))
            ((com.fasterxml.jackson.databind.node.ObjectNode) edge).remove("declarationOrigin");
        assertTrue(mapper.treeToValue(json, Graph.class).dependencies().isEmpty());
    }
}
