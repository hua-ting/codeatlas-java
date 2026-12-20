package dev.codeatlas;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.codeatlas.config.AtlasProperties;
import dev.codeatlas.model.Graph;
import dev.codeatlas.parser.JavaAnalyzer;
import dev.codeatlas.store.SnapshotStore;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class CallResolutionTest {
    @TempDir Path temporary;

    private Graph analyze(Map<String, String> sources) throws Exception {
        Path root = temporary.resolve("repo");
        for (var entry : sources.entrySet()) {
            Path file = root.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, entry.getValue());
        }
        return new SnapshotStore(new AtlasProperties(List.of(root), temporary.resolve("snapshots"), 100, 1024 * 1024, List.of()),
            new ObjectMapper(), new JavaAnalyzer()).analyze(root.toString());
    }
    private Graph analyze(String source) throws Exception {
        return analyze(Map.of("src/main/java/demo/Example.java", source));
    }
    private List<Graph.Edge> calls(Graph graph) {
        return graph.edges().stream().filter(e -> e.kind().equals("CALLS")).toList();
    }
    private Graph.Edge expression(Graph graph, String text) {
        return calls(graph).stream().filter(e -> e.expression().equals(text)).findFirst().orElseThrow();
    }
    private String beanSource(String injection) {
        return """
            package demo;
            import org.springframework.stereotype.Service;
            import org.springframework.context.annotation.Primary;
            import org.springframework.beans.factory.annotation.*;
            interface ServiceApi { void work(); }
            @Primary @Service("first") class First implements ServiceApi { public void work() {} }
            @Service("second") class Second implements ServiceApi { public void work() {} }
            """ + injection;
    }

    @Test void resolvesCrossFileOverloadsInheritedAndStaticMethodsWithoutNameBasedGuessing() throws Exception {
        Graph graph = analyze(Map.of(
            "src/main/java/demo/Base.java", "package demo; class Base { void inherited() {} }",
            "src/main/java/demo/Worker.java", """
                package demo;
                class Worker extends Base {
                    void work(long id) {}
                    void work(String name) {}
                    static void helper() {}
                    void run() { inherited(); }
                }
                """,
            "src/main/java/demo/Example.java", """
                package demo;
                class Example {
                    void run(Worker worker) { worker.work(1L); worker.work("one"); worker.inherited(); Worker.helper(); }
                }
                """));
        assertEquals(5, calls(graph).size());
        assertTrue(calls(graph).stream().allMatch(e -> e.reasonCode().equals("JAVA_DECLARATION")));
        assertTrue(expression(graph, "worker.work(1L)").target().endsWith("Worker.work(long)"));
        assertTrue(expression(graph, "worker.work(\"one\")").target().endsWith("Worker.work(java.lang.String)"));
        assertTrue(expression(graph, "worker.inherited()").target().endsWith("Base.inherited()"));
        assertTrue(expression(graph, "inherited()").target().endsWith("Base.inherited()"));
        assertTrue(expression(graph, "Worker.helper()").target().endsWith("Worker.helper()"));
    }

    @Test void distinguishesKnownExternalDeclarationFromMissingSymbolInformation() throws Exception {
        Graph graph = analyze("""
            package demo;
            class Example {
                void run(String value, MissingDependency missing) { value.trim(); missing.work(); }
                void work() {}
            }
            """);
        var external = expression(graph, "value.trim()");
        assertEquals("EXTERNAL_DECLARATION", external.reasonCode());
        assertEquals("java.lang.String.trim()", external.declaredSignature());
        assertNull(external.target());
        var missing = expression(graph, "missing.work()");
        assertEquals("SYMBOL_NOT_FOUND", missing.reasonCode());
        assertEquals("UNRESOLVED", missing.resolution());
        assertNull(missing.target(), "A same-named local method must not be used as a fallback");
    }

    @Test void resolvesProjectEnumExplicitMethodInsteadOfExternal() throws Exception {
        Graph graph = analyze("""
            package demo;
            enum State { READY; void touch() {} }
            class Example { void run() { State.READY.touch(); } }
            """);
        assertEquals("JAVA_DECLARATION", expression(graph, "State.READY.touch()").reasonCode());
        assertEquals("RESOLVED", expression(graph, "State.READY.touch()").resolution());
        assertEquals("demo.State.touch()", expression(graph, "State.READY.touch()").declaredSignature());
        assertTrue(expression(graph, "State.READY.touch()").target().endsWith("State.touch()"));
    }

    @Test void ambiguousOverloadsDoNotChooseAnArbitraryTarget() throws Exception {
        Graph graph = analyze("""
            package demo;
            class Example {
                void choose(String value) {}
                void choose(Integer value) {}
                void run() { choose(null); }
            }
            """);
        var edge = expression(graph, "choose(null)");
        assertEquals("AMBIGUOUS_OVERLOAD", edge.reasonCode());
        assertEquals("AMBIGUOUS", edge.resolution());
        assertNull(edge.target());
    }

    @Test void duplicateDeclarationsRemainAmbiguousAcrossSourceRoots() throws Exception {
        Graph graph = analyze(Map.of(
            "one/src/main/java/demo/Worker.java", "package demo; class Worker { void work() {} }",
            "two/src/main/java/demo/Worker.java", "package demo; class Worker { void work() {} }",
            "one/src/main/java/demo/Example.java", "package demo; class Example { void run(Worker worker) { worker.work(); } }"));
        var calls = calls(graph);
        assertEquals(2, calls.size());
        assertTrue(calls.stream().allMatch(e -> e.reasonCode().equals("DUPLICATE_DECLARATION") && e.resolution().equals("AMBIGUOUS")));
        assertEquals(2, calls.stream().map(Graph.Edge::target).distinct().count());
    }

    @Test void constructorParameterQualifierOverridesPrimaryAndRecordsItsEvidence() throws Exception {
        Graph graph = analyze(beanSource("""
            class Example {
                private final ServiceApi service;
                Example(@Qualifier("second") ServiceApi service) { this.service = service; }
                void run() { service.work(); }
            }
            """));
        var candidates = calls(graph).stream().filter(e -> e.resolution().equals("INFERRED")).toList();
        assertEquals(1, candidates.size());
        assertTrue(candidates.getFirst().target().endsWith("Second.work()"));
        assertEquals("SPRING_CANDIDATE", candidates.getFirst().reasonCode());
        assertEquals("demo.ServiceApi.work()", candidates.getFirst().declaredSignature());
        assertTrue(candidates.getFirst().reason().contains("@Qualifier(\"second\")"));
        assertTrue(calls(graph).stream().anyMatch(e -> e.reasonCode().equals("JAVA_DECLARATION")));
    }

    @Test void primaryCandidateIsInferredAndExplained() throws Exception {
        Graph graph = analyze(beanSource("class Example { @Autowired ServiceApi service; void run() { service.work(); } }"));
        var candidate = calls(graph).stream().filter(e -> e.reasonCode().equals("SPRING_CANDIDATE")).findFirst().orElseThrow();
        assertTrue(candidate.target().endsWith("First.work()"));
        assertTrue(candidate.reason().contains("@Primary"));
    }

    @Test void nonLiteralQualifierDoesNotSilentlyFallBackToPrimary() throws Exception {
        Graph graph = analyze(beanSource("""
            class Example {
                static final String NAME = "second";
                @Autowired @Qualifier(NAME) ServiceApi service;
                void run() { service.work(); }
            }
            """));
        assertTrue(calls(graph).stream().anyMatch(e -> e.reasonCode().equals("UNSUPPORTED_INJECTION")));
        assertFalse(calls(graph).stream().anyMatch(e -> e.resolution().equals("INFERRED")));
    }

    @Test void resourceInjectionDoesNotPretendToApplyAutowiredSelectionRules() throws Exception {
        Graph graph = analyze(beanSource("class Example { @jakarta.annotation.Resource ServiceApi second; void run() { second.work(); } }"));
        assertTrue(calls(graph).stream().anyMatch(e -> e.reasonCode().equals("UNSUPPORTED_INJECTION")));
        assertFalse(calls(graph).stream().anyMatch(e -> e.resolution().equals("INFERRED")));
    }

    @Test void conditionalConstructorAssignmentIsNotTrustedAsInjection() throws Exception {
        Graph graph = analyze(beanSource("""
            class Example {
                ServiceApi service;
                Example(ServiceApi service, boolean use) { if (use) { this.service = service; } }
                void run() { this.service.work(); }
            }
            """));
        assertTrue(calls(graph).stream().anyMatch(e -> e.reasonCode().equals("UNSUPPORTED_INJECTION")));
        assertFalse(calls(graph).stream().anyMatch(e -> e.resolution().equals("INFERRED")));
    }

    @Test void missingBeanCandidateHasExplicitReasonButRetainsInterfaceDeclaration() throws Exception {
        Graph graph = analyze("""
            package demo;
            interface ServiceApi { void work(); }
            class Example {
                @org.springframework.beans.factory.annotation.Autowired ServiceApi service;
                void run() { service.work(); }
            }
            """);
        assertEquals(2, calls(graph).size());
        assertTrue(calls(graph).stream().anyMatch(e -> e.reasonCode().equals("JAVA_DECLARATION")));
        assertTrue(calls(graph).stream().anyMatch(e -> e.reasonCode().equals("NO_IMPLEMENTATION_CANDIDATE") && e.target() == null));
    }

    @Test void multipleInjectionConstructorsDoNotSelectAnArbitraryQualifier() throws Exception {
        Graph graph = analyze(beanSource("""
            class Example {
                ServiceApi service;
                @Autowired Example(@Qualifier("first") ServiceApi service) { this.service = service; }
                @Autowired Example(@Qualifier("second") ServiceApi service, int unused) { this.service = service; }
                void run() { service.work(); }
            }
            """));
        assertTrue(calls(graph).stream().anyMatch(e -> e.reasonCode().equals("UNSUPPORTED_INJECTION")));
        assertFalse(calls(graph).stream().anyMatch(e -> e.resolution().equals("INFERRED")));
    }

    @Test void inheritedBeanImplementationIsDiagnosedWithoutFabricatingAnImplementationEdge() throws Exception {
        Graph graph = analyze("""
            package demo;
            interface ServiceApi { void work(); }
            class Base { public void work() {} }
            @org.springframework.stereotype.Service class Worker extends Base implements ServiceApi {}
            class Example {
                @org.springframework.beans.factory.annotation.Autowired ServiceApi service;
                void run() { service.work(); }
            }
            """);
        assertTrue(calls(graph).stream().anyMatch(e -> e.reasonCode().equals("UNSUPPORTED_IMPLEMENTATION")));
        assertFalse(calls(graph).stream().anyMatch(e -> e.resolution().equals("INFERRED")));
    }

    @Test void callEvidencePreservesAdjacentColumnsAndMultilineRange() throws Exception {
        Graph graph = analyze("""
            package demo;
            class Example {
                void run() {
                    work(); work();
                    accept(
                        "value");
                }
                void work() {}
                void accept(String value) {}
            }
            """);
        var adjacent = calls(graph).stream().filter(e -> e.callLine() == 4).toList();
        assertEquals(2, adjacent.size());
        assertNotEquals(adjacent.get(0).callColumn(), adjacent.get(1).callColumn());
        var multiline = calls(graph).stream().filter(e -> e.callLine() == 5).findFirst().orElseThrow();
        assertEquals(6, multiline.callEndLine());
        assertTrue(calls(graph).stream().allMatch(e -> e.declaredSignature() != null && e.callColumn() > 0));
    }

    @Test void nestedMethodCallsAreNotAttributedToEnclosingMethod() throws Exception {
        Graph graph = analyze("""
            package demo;
            class Example {
                void run() {
                    Runnable r = new Runnable() { public void run() { System.gc(); } };
                    work();
                }
                void work() {}
            }
            """);
        // One direct call plus the anonymous-class creation edge; the anonymous
        // run() body's System.gc() call is not attributed to the enclosing run().
        assertEquals(2, calls(graph).size());
        var direct = calls(graph).stream().filter(e -> e.expression().equals("work()")).toList();
        assertEquals(1, direct.size());
        assertTrue(direct.getFirst().source().endsWith("Example.run()"));
        assertTrue(calls(graph).stream().noneMatch(e -> e.expression().startsWith("System.gc")));
    }

    @Test void oldSnapshotEdgesRemainReadableWithoutInventingReasonClassification() throws Exception {
        var edge = new ObjectMapper().readValue("""
            {"source":"A.run()","target":null,"kind":"CALLS","resolution":"UNRESOLVED",
             "reason":"old reason","filePath":"A.java","callLine":7,"expression":"missing()"}
            """, Graph.Edge.class);
        assertEquals("LEGACY_UNCLASSIFIED", edge.reasonCode());
        assertEquals(1, edge.callColumn());
        assertEquals(7, edge.callEndLine());
        assertNull(edge.declaredSignature());
    }
}
