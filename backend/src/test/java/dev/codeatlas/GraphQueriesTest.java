package dev.codeatlas;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.codeatlas.model.Graph;
import dev.codeatlas.model.GraphQueries;
import java.nio.file.NoSuchFileException;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GraphQueriesTest {
    private Graph.Symbol method(String id, boolean entry) { return new Graph.Symbol(id, "Type", id, "METHOD", "OTHER", "Example.java", 1, 2, entry); }
    private Graph.Edge edge(String source, String target, String state, int line) {
        return new Graph.Edge(source, target, "CALLS", state, "Evidence", "Example.java", line, "call()",
            state.equals("RESOLVED") ? "JAVA_DECLARATION" : state.equals("INFERRED") ? "SPRING_CANDIDATE" : "MULTIPLE_BEAN_CANDIDATES", "Type.call()", 1, line);
    }
    private Graph graph(List<Graph.Symbol> nodes, List<Graph.Edge> edges) {
        return new Graph("snapshot", "example", "0.6.0", nodes, edges, List.of(), Map.of(), List.of(), List.of());
    }
    private Graph chain() {
        return graph(List.of(method("root", false), method("service", false), method("entry", true)),
            List.of(edge("service", "root", "RESOLVED", 1), edge("entry", "service", "INFERRED", 2)));
    }

    @Test void searchesQualifiedNamesSignaturesAndCaseWithoutMergingOverloads() {
        var nodes = List.of(
            new Graph.Symbol("A.java::demo.Work.go(long)", "A.java::demo.Work", "go(long)", "METHOD", "OTHER", "A.java", 2, 3, false),
            new Graph.Symbol("A.java::demo.Work.go(String)", "A.java::demo.Work", "go(String)", "METHOD", "OTHER", "A.java", 4, 5, false),
            new Graph.Symbol("A.java::demo.Work", "A.java::demo.Work", "Work", "CLASS", "OTHER", "A.java", 1, 6, false));
        var graph = graph(nodes, List.of());
        assertEquals(2, GraphQueries.search(graph, "  WORK.GO  ", "METHOD", 0, 30).total());
        assertEquals(1, GraphQueries.search(graph, "demo.Work.go(long)", "ALL", 0, 30).total());
        assertEquals(1, GraphQueries.search(graph, "work", "TYPE", 0, 30).total());
        assertEquals(0, GraphQueries.search(graph, "A.java", "ALL", 0, 30).total());
        assertEquals(0, GraphQueries.search(graph, "missing", "ALL", 0, 30).total());
    }

    @Test void paginationIsDeterministicAndHandlesLargeOffsets() {
        var nodes = new ArrayList<Graph.Symbol>();
        for (int i = 0; i < 45; i++) nodes.add(method("Method" + i, false));
        var graph = graph(nodes, List.of());
        var first = GraphQueries.search(graph, "Method", "ALL", 0, 20);
        var second = GraphQueries.search(graph, "Method", "ALL", first.nextOffset(), 20);
        assertEquals(45, first.total());
        assertTrue(Collections.disjoint(first.symbols(), second.symbols()));
        assertNull(GraphQueries.search(graph, "Method", "ALL", 40, 20).nextOffset());
        assertTrue(GraphQueries.search(graph, "Method", "ALL", Integer.MAX_VALUE, 20).symbols().isEmpty());
        Collections.reverse(nodes);
        assertEquals(first, GraphQueries.search(graph(nodes, List.of()), "Method", "ALL", 0, 20));
    }

    @Test void queryLimitsRejectInvalidInputs() {
        for (String query : List.of("", " ", "x".repeat(201)))
            assertThrows(IllegalArgumentException.class, () -> GraphQueries.search(chain(), query, "ALL", 0, 20));
        assertThrows(IllegalArgumentException.class, () -> GraphQueries.search(chain(), "a", "bad", 0, 20));
        assertThrows(IllegalArgumentException.class, () -> GraphQueries.search(chain(), "a", "ALL", -1, 20));
        for (int limit : List.of(0, 101)) assertThrows(IllegalArgumentException.class, () -> GraphQueries.search(chain(), "a", "ALL", 0, limit));
    }

    @Test void reverseChainKeepsDirectionAndInferenceEvidence() throws Exception {
        var result = GraphQueries.callers(chain(), "root", 4);
        assertFalse(result.truncated());
        assertEquals(3, result.graph().nodes().size());
        assertEquals(2, result.graph().edges().size());
        var path = result.entryPaths().getFirst();
        assertEquals("entry", path.entry().id());
        assertEquals(List.of("entry", "service"), path.edges().stream().map(Graph.Edge::source).toList());
        assertEquals("INFERRED", path.edges().getFirst().resolution());
        assertEquals("root", path.edges().getLast().target());
        assertEquals(chain().edges().getFirst(), result.graph().edges().getFirst());
    }

    @Test void depthZeroAndDepthOneExplicitlyReportIncompleteResults() throws Exception {
        var zero = GraphQueries.callers(chain(), "root", 0);
        assertEquals(1, zero.graph().nodes().size());
        assertTrue(zero.graph().edges().isEmpty());
        assertEquals(List.of("DEPTH_LIMIT"), zero.limits());
        var one = GraphQueries.callers(chain(), "root", 1);
        assertEquals(2, one.graph().nodes().size());
        assertTrue(one.entryPaths().isEmpty());
        assertEquals(List.of("DEPTH_LIMIT"), one.limits());
    }

    @Test void cyclesSelfCallsAndMultipleSitesTerminateWithoutLosingEdges() throws Exception {
        var graph = graph(List.of(method("root", false), method("entry", true)), List.of(
            edge("entry", "root", "RESOLVED", 1), edge("entry", "root", "RESOLVED", 2),
            edge("root", "entry", "RESOLVED", 3), edge("root", "root", "RESOLVED", 4)));
        var result = GraphQueries.callers(graph, "root", 8);
        assertEquals(4, result.graph().edges().size());
        assertEquals(1, result.entryPaths().size());
        assertEquals(1, result.entryPaths().getFirst().edges().size());
        assertFalse(result.truncated());
    }

    @Test void ambiguousTargetsAndDiamondRetainAllEdgesButOneShortestEntryPath() throws Exception {
        var graph = graph(List.of(method("root", false), method("left", false), method("right", false), method("entry", true)), List.of(
            edge("left", "root", "AMBIGUOUS", 1), edge("right", "root", "AMBIGUOUS", 2),
            edge("entry", "left", "RESOLVED", 3), edge("entry", "right", "RESOLVED", 4)));
        var result = GraphQueries.callers(graph, "root", 8);
        assertEquals(4, result.graph().edges().size());
        assertEquals(1, result.entryPaths().size());
        assertEquals(2, result.entryPaths().getFirst().edges().size());
        assertEquals("AMBIGUOUS", result.entryPaths().getFirst().edges().getLast().resolution());
    }

    @Test void doesNotGuessUnresolvedTargetsOrCrossToSimilarMethodNames() throws Exception {
        var graph = graph(List.of(method("root(long)", false), method("root(String)", false), method("entry", true)), List.of(
            edge("entry", null, "UNRESOLVED", 1), edge("entry", "root(String)", "RESOLVED", 2)));
        assertTrue(GraphQueries.callers(graph, "root(long)", 8).graph().edges().isEmpty());
        assertEquals(1, GraphQueries.callers(graph, "root(String)", 8).entryPaths().size());
    }

    @Test void rootEntryHasZeroLengthPathAndNoCallersDoesNotClaimNoImpact() throws Exception {
        var result = GraphQueries.callers(graph(List.of(method("entry", true)), List.of()), "entry", 4);
        assertEquals(1, result.entryPaths().size());
        assertTrue(result.entryPaths().getFirst().edges().isEmpty());
        assertTrue(result.graph().diagnostics().getFirst().contains("no runtime impact guarantee"));
    }

    @Test void nodeAndEdgeCapsKeepValidGraphEndpointsAndReportLimits() throws Exception {
        var nodes = new ArrayList<Graph.Symbol>(); nodes.add(method("root", false));
        var edges = new ArrayList<Graph.Edge>();
        for (int i = 0; i < 220; i++) { nodes.add(method("caller" + i, true)); edges.add(edge("caller" + i, "root", "RESOLVED", i + 1)); }
        var result = GraphQueries.callers(graph(nodes, edges), "root", 4);
        assertEquals(200, result.graph().nodes().size());
        assertEquals(199, result.graph().edges().size());
        assertTrue(result.limits().contains("NODE_LIMIT"));
        edges.clear();
        for (int i = 0; i < 510; i++) edges.add(edge("caller0", "root", "RESOLVED", i + 1));
        result = GraphQueries.callers(graph(nodes, edges), "root", 4);
        assertEquals(500, result.graph().edges().size());
        assertTrue(result.limits().contains("EDGE_LIMIT"));
        var ids = result.graph().nodes().stream().map(Graph.Symbol::id).toList();
        assertTrue(result.graph().edges().stream().allMatch(e -> ids.contains(e.source()) && ids.contains(e.target())));
    }

    @Test void duplicateSymbolsAreRejectedOrSkippedInsteadOfMerged() throws Exception {
        var graph = graph(List.of(method("root", false), method("entry", true), method("entry", true)), List.of(edge("entry", "root", "RESOLVED", 1)));
        assertThrows(IllegalArgumentException.class, () -> GraphQueries.callers(graph, "entry", 4));
        var result = GraphQueries.callers(graph, "root", 4);
        assertTrue(result.graph().edges().isEmpty());
        assertTrue(result.graph().diagnostics().contains("CALLERS_INVALID_OR_DUPLICATE_SYMBOL_EDGES_SKIPPED"));
    }

    @Test void invalidRootsAndDepthAreRejected() {
        assertThrows(NoSuchFileException.class, () -> GraphQueries.callers(chain(), "missing", 4));
        assertThrows(IllegalArgumentException.class, () -> GraphQueries.callers(chain(), "root", 9));
        assertThrows(IllegalArgumentException.class, () -> GraphQueries.callers(chain(), "root", -1));
        var type = new Graph.Symbol("Type", "Type", "Type", "CLASS", "OTHER", "A.java", 1, 2, false);
        assertThrows(IllegalArgumentException.class, () -> GraphQueries.callers(graph(List.of(type), List.of()), "Type", 4));
    }

    @Test void oldSnapshotJsonSupportsSearchAndCallersWithoutMigration() throws Exception {
        var mapper = new ObjectMapper();
        var json = mapper.valueToTree(chain());
        ((com.fasterxml.jackson.databind.node.ObjectNode) json).remove(List.of("dependencies", "repositories"));
        for (var edge : json.path("edges")) ((com.fasterxml.jackson.databind.node.ObjectNode) edge).remove(List.of("dataAccess", "mapperAccess"));
        var old = mapper.treeToValue(json, Graph.class);
        assertEquals(1, GraphQueries.search(old, "root", "METHOD", 0, 10).total());
        assertEquals(1, GraphQueries.callers(old, "root", 4).entryPaths().size());
    }
}
