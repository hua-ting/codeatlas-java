package dev.codeatlas;

import dev.codeatlas.model.Graph;
import dev.codeatlas.model.SnapshotComparison;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SnapshotComparisonTest {
    private static final String WORK = "src/Work.java";
    private static final String ENTRY = "src/Entry.java";

    private Graph.Symbol type(String fqcn, String file, int start, int end) {
        String simple = fqcn.substring(fqcn.lastIndexOf('.') + 1);
        return new Graph.Symbol(file + "::" + fqcn, file + "::" + fqcn, simple,
            fqcn.endsWith("Entry") ? "CLASS" : "CLASS", "OTHER", file, start, end, false);
    }
    private Graph.Symbol method(String ownerFqcn, String name, String file, int start, int end, boolean entry) {
        return new Graph.Symbol(file + "::" + ownerFqcn + "." + name, file + "::" + ownerFqcn, name,
            "METHOD", "OTHER", file, start, end, entry);
    }
    private Graph.Edge call(String source, String target) {
        return new Graph.Edge(source, target, "CALLS", "RESOLVED", "Declared", ENTRY, 3, "work.go(in)",
            "JAVA_DECLARATION", "Work.go", 5, 3);
    }

    private String workBase() {
        return String.join("\n",
            "package demo;",
            "public class Work {",
            "  String go(String in) {",
            "    return in;",
            "  }",
            "  String keep() {",
            "    return \"k\";",
            "  }",
            "  String gone() {",
            "    return \"g\";",
            "  }",
            "}");
    }
    private String workTarget() {
        return String.join("\n",
            "package demo;",
            "// shifted by one line",
            "public class Work {",
            "  String go(String in) {",
            "    return in + \"!\";",
            "  }",
            "  String keep() {",
            "    return \"k\";",
            "  }",
            "  String fresh() {",
            "    return \"f\";",
            "  }",
            "}");
    }
    private String entrySource() {
        return String.join("\n",
            "package demo;",
            "class Entry {",
            "  String handle() { return work.go(in); }",
            "}");
    }

    private Graph baseGraph() {
        var work = type("demo.Work", WORK, 2, 12);
        var entry = type("demo.Entry", ENTRY, 2, 4);
        var go = method("demo.Work", "go(String)", WORK, 3, 5, false);
        var keep = method("demo.Work", "keep()", WORK, 6, 8, false);
        var gone = method("demo.Work", "gone()", WORK, 9, 11, false);
        var handle = method("demo.Entry", "handle()", ENTRY, 3, 3, true);
        var files = new LinkedHashMap<String, String>();
        files.put(WORK, workBase());
        files.put(ENTRY, entrySource());
        files.put("src/Old.java", "package demo;\nclass Old {}");
        return new Graph("a".repeat(64), "shop", "0.6.0",
            List.of(work, entry, go, keep, gone, handle),
            List.of(call(handle.id(), go.id())), List.of(), files, List.of(), List.of());
    }
    private Graph targetGraph() {
        var work = type("demo.Work", WORK, 3, 13);
        var entry = type("demo.Entry", ENTRY, 2, 4);
        var go = method("demo.Work", "go(String)", WORK, 4, 6, false);
        var keep = method("demo.Work", "keep()", WORK, 7, 9, false);
        var fresh = method("demo.Work", "fresh()", WORK, 10, 12, false);
        var handle = method("demo.Entry", "handle()", ENTRY, 3, 3, true);
        var files = new LinkedHashMap<String, String>();
        files.put(WORK, workTarget());
        files.put(ENTRY, entrySource());
        files.put("src/New.java", "package demo;\nclass New {}");
        return new Graph("b".repeat(64), "shop", "0.6.0",
            List.of(work, entry, go, keep, fresh, handle),
            List.of(call(handle.id(), go.id())), List.of(), files, List.of(), List.of());
    }

    private SnapshotComparison compare(Graph base, Graph target) {
        return SnapshotComparison.compare(base, target, null, null, List.of(), 4);
    }
    private SnapshotComparison.SymbolChange change(SnapshotComparison result, String key, String change) {
        return result.symbolChanges().stream()
            .filter(c -> c.key().equals(key) && c.change().equals(change))
            .findFirst().orElseThrow(() -> new AssertionError("missing " + change + " " + key + " in " + result.symbolChanges()));
    }

    @Test void reportsFileAndSymbolChangesWithStaticImpactCandidates() {
        var result = compare(baseGraph(), targetGraph());
        assertFalse(result.sameSnapshot());
        assertTrue(result.comparable());
        assertEquals(1, result.files().added());
        assertEquals(1, result.files().removed());
        assertEquals(1, result.files().modified());
        assertEquals(1, result.files().unchanged());
        // Work type text changed; Entry type text is identical.
        assertEquals(1, result.symbols().typesChanged());
        assertEquals(1, result.symbols().typesUnchanged());
        // go changed; keep() only moved down one line and handle() is unchanged.
        assertEquals(1, result.symbols().methodsChanged());
        assertEquals(2, result.symbols().methodsUnchanged());
        assertEquals(1, result.symbols().methodsAdded());
        assertEquals(1, result.symbols().methodsRemoved());
        assertTrue(result.uncertain().isEmpty(), result.uncertain().toString());

        var go = change(result, "demo.Work.go(String)", "CHANGED");
        assertEquals("src/Work.java::demo.Work.go(String)", go.baseSymbolId());
        assertEquals(Integer.valueOf(3), go.baseStartLine());
        assertEquals(Integer.valueOf(4), go.targetStartLine());
        assertTrue(go.baseImpact().available());
        assertEquals(1, go.baseImpact().entryPaths().size());
        assertTrue(go.baseImpact().entryPaths().get(0).entry().id().contains("Entry.handle"));
        assertEquals(1, go.targetImpact().entryPaths().size());
        assertEquals("Entry.java", go.targetImpact().entryPaths().get(0).edges().get(0).filePath().replace("src/", ""));

        var fresh = change(result, "demo.Work.fresh()", "ADDED");
        assertNull(fresh.baseSymbolId());
        assertTrue(fresh.targetImpact().available());
        var gone = change(result, "demo.Work.gone()", "REMOVED");
        assertNull(gone.targetSymbolId());
        assertTrue(gone.baseImpact().available());
        // Types carry no caller impact computation.
        var work = result.symbolChanges().stream().filter(c -> c.key().equals("demo.Work")).findFirst().orElseThrow();
        assertNull(work.baseImpact());
        assertNull(work.targetImpact());
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.contains("CALLERS_STATIC_CANDIDATES")));
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.contains("RENAMES_NOT_GUESSED")));

        var modified = result.fileChanges().stream().filter(f -> f.path().equals(WORK)).findFirst().orElseThrow();
        assertEquals("MODIFIED", modified.change());
        assertNotNull(modified.baseSha256());
        assertNotEquals(modified.baseSha256(), modified.targetSha256());
        var added = result.fileChanges().stream().filter(f -> f.path().equals("src/New.java")).findFirst().orElseThrow();
        assertEquals("ADDED", added.change());
        assertNull(added.baseLineCount());
        assertNotNull(added.targetLineCount());
    }

    @Test void sameSnapshotHasEmptyChanges() {
        var graph = baseGraph();
        var result = compare(graph, graph);
        assertTrue(result.sameSnapshot());
        assertTrue(result.fileChanges().isEmpty());
        assertTrue(result.symbolChanges().isEmpty());
        assertEquals(graph.files().size(), result.files().unchanged());
        assertEquals(2, result.symbols().typesUnchanged());
        assertEquals(4, result.symbols().methodsUnchanged());
    }

    @Test void duplicateSymbolKeysAreUncertainInsteadOfMerged() {
        var target = targetGraph();
        var nodes = new ArrayList<>(target.nodes());
        // A second go(String) declaration under the same method key, in another file.
        nodes.add(new Graph.Symbol("src/Copy.java::demo.Work.go(String)", "src/Copy.java::demo.Work",
            "go(String)", "METHOD", "OTHER", "src/Copy.java", 1, 1, false));
        var files = new LinkedHashMap<>(target.files());
        files.put("src/Copy.java", "package demo;\nclass Copy { String go(String in) { return in; } }");
        var duplicated = new Graph(target.snapshotId(), target.repositoryName(), target.analyzerVersion(),
            nodes, target.edges(), target.diagnostics(), files, target.dependencies(), target.repositories());
        var result = compare(baseGraph(), duplicated);
        assertTrue(result.uncertain().stream().anyMatch(u -> u.contains("DUPLICATE_SYMBOL_KEY")
            && u.contains("demo.Work.go(String)")), result.uncertain().toString());
        assertTrue(result.symbolChanges().stream().noneMatch(c -> c.key().equals("demo.Work.go(String)")));
    }

    @Test void differentWrittenSignatureFormIsRemovalPlusAdditionNotAGuess() {
        var target = targetGraph();
        var nodes = new ArrayList<Graph.Symbol>();
        for (var node : target.nodes()) {
            if (node.kind().equals("METHOD") && node.name().equals("go(String)")) {
                nodes.add(new Graph.Symbol("src/Work.java::demo.Work.go(java.lang.String)",
                    "src/Work.java::demo.Work", "go(java.lang.String)", "METHOD", "OTHER", WORK, 4, 6, false));
            } else nodes.add(node);
        }
        var rewritten = new Graph(target.snapshotId(), target.repositoryName(), target.analyzerVersion(),
            nodes, target.edges(), target.diagnostics(), target.files(), target.dependencies(), target.repositories());
        var result = compare(baseGraph(), rewritten);
        assertEquals("REMOVED", change(result, "demo.Work.go(String)", "REMOVED").change());
        assertEquals("ADDED", change(result, "demo.Work.go(java.lang.String)", "ADDED").change());
        assertTrue(result.symbolChanges().stream().noneMatch(c -> c.key().contains("go(") && c.change().equals("CHANGED")));
    }

    @Test void analyzerAndDependencyDifferencesDisableComparability() {
        var target = targetGraph();
        var changed = new Graph(target.snapshotId(), "other", "0.7.0", target.nodes(), target.edges(),
            target.diagnostics(), target.files(),
            List.of(new Graph.Dependency("lib.jar", "c".repeat(64), 10, 3, false)), target.repositories());
        var result = compare(baseGraph(), changed);
        assertFalse(result.comparable());
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.contains("ANALYZER_VERSION_DIFFERS")));
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.contains("DEPENDENCY_SET_DIFFERS")));
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.contains("REPOSITORY_NAME_DIFFERS")));
    }

    @Test void unreadableSymbolRangeIsUncertainAndDepthIsValidated() {
        var target = targetGraph();
        var nodes = new ArrayList<Graph.Symbol>();
        for (var node : target.nodes()) {
            if (node.kind().equals("METHOD") && node.name().equals("go(String)")) {
                nodes.add(new Graph.Symbol(node.id(), node.owner(), node.name(), node.kind(), node.layer(),
                    "src/Missing.java", 1, 1, false));
            } else nodes.add(node);
        }
        var broken = new Graph(target.snapshotId(), target.repositoryName(), target.analyzerVersion(),
            nodes, target.edges(), target.diagnostics(), target.files(), target.dependencies(), target.repositories());
        var result = compare(baseGraph(), broken);
        assertTrue(result.uncertain().stream().anyMatch(u -> u.contains("SYMBOL_RANGE_UNREADABLE")), result.uncertain().toString());
        assertThrows(IllegalArgumentException.class,
            () -> SnapshotComparison.compare(baseGraph(), targetGraph(), null, null, List.of(), 9));
    }
}
