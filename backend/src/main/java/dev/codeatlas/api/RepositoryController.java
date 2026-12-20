package dev.codeatlas.api;

import dev.codeatlas.model.Graph;
import dev.codeatlas.model.GraphQueries;
import dev.codeatlas.model.SnapshotComparison;
import dev.codeatlas.dependency.DependencyException;
import dev.codeatlas.store.SnapshotStore;
import dev.codeatlas.store.SnapshotReadException;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/repositories")
public class RepositoryController {
    private final SnapshotStore store;
    public RepositoryController(SnapshotStore store) { this.store = store; }
    public record AnalyzeRequest(String sourcePath, List<String> dependencyPaths) {}
    public record Analysis(String snapshotId, String repositoryName, int nodeCount, int edgeCount, List<String> diagnostics) {}
    public record SourceFile(String filePath, int lineCount) {}

    @GetMapping("/snapshots")
    public SnapshotStore.HistoryPage snapshots(@RequestParam(defaultValue = "0") int offset,
        @RequestParam(defaultValue = "20") int limit) throws IOException {
        return store.history(offset, limit);
    }

    @PostMapping("/snapshots/{snapshotId}/archive")
    public SnapshotStore.ArchiveResult archiveSnapshot(@PathVariable String snapshotId) throws IOException {
        return store.archiveSnapshot(snapshotId);
    }

    @GetMapping("/compare")
    public SnapshotComparison compare(@RequestParam String base, @RequestParam String target,
        @RequestParam(defaultValue = "4") int depth) throws IOException {
        return store.compare(base, target, depth);
    }

    @PostMapping("/analyze")
    public Analysis analyze(@RequestBody AnalyzeRequest request) throws IOException {
        Graph graph = store.analyze(request.sourcePath(), request.dependencyPaths());
        return new Analysis(graph.snapshotId(), graph.repositoryName(), graph.nodes().size(), graph.edges().size(), graph.diagnostics());
    }
    @GetMapping("/{snapshotId}/graph")
    public Graph.View graph(@PathVariable String snapshotId) throws IOException { return store.get(snapshotId).view(); }

    @GetMapping("/{snapshotId}/symbols")
    public GraphQueries.SearchResult symbols(@PathVariable String snapshotId, @RequestParam String query,
        @RequestParam(defaultValue = "ALL") String kind, @RequestParam(defaultValue = "0") int offset,
        @RequestParam(defaultValue = "30") int limit) throws IOException {
        return GraphQueries.search(store.get(snapshotId), query, kind, offset, limit);
    }

    @GetMapping("/{snapshotId}/callers")
    public GraphQueries.CallersResult callers(@PathVariable String snapshotId, @RequestParam String symbolKey,
        @RequestParam(defaultValue = "4") int depth) throws IOException {
        return GraphQueries.callers(store.get(snapshotId), symbolKey, depth);
    }

    @GetMapping("/{snapshotId}/files")
    public List<SourceFile> files(@PathVariable String snapshotId) throws IOException {
        return store.get(snapshotId).files().entrySet().stream().sorted(Map.Entry.comparingByKey())
            .map(f -> new SourceFile(f.getKey(), f.getValue().split("\\R", -1).length)).toList();
    }

    @GetMapping("/{snapshotId}/trace")
    public Graph.View trace(@PathVariable String snapshotId, @RequestParam String symbolKey, @RequestParam(defaultValue = "3") int depth) throws IOException {
        if (depth < 0 || depth > 8) throw new IllegalArgumentException("depth must be between 0 and 8");
        Graph graph = store.get(snapshotId);
        if (graph.nodes().stream().noneMatch(n -> n.id().equals(symbolKey))) throw new NoSuchFileException("Symbol not found");
        Set<String> visited = new LinkedHashSet<>();
        List<Graph.Edge> edges = new ArrayList<>();
        visited.add(symbolKey);
        Set<String> frontier = Set.of(symbolKey);
        boolean truncated = false;
        for (int hop = 0; hop < depth && !frontier.isEmpty(); hop++) {
            Set<String> next = new LinkedHashSet<>();
            for (var edge : graph.edges()) {
                if (!edge.kind().equals("CALLS") || !frontier.contains(edge.source())) continue;
                if (edges.size() >= 500 || (edge.target() != null && !visited.contains(edge.target()) && visited.size() >= 200)) { truncated = true; continue; }
                edges.add(edge);
                if (edge.target() != null && visited.add(edge.target())) next.add(edge.target());
            }
            frontier = next;
        }
        var diagnostics = new ArrayList<>(graph.diagnostics());
        if (truncated) diagnostics.add("TRACE_TRUNCATED: maximum 200 nodes / 500 edges");
        Set<String> repositoryTypes = new HashSet<>();
        edges.stream().map(Graph.Edge::dataAccess).filter(Objects::nonNull).forEach(a -> repositoryTypes.add(a.repositoryType()));
        return new Graph.View(snapshotId, graph.repositoryName(), graph.analyzerVersion(), graph.nodes().stream().filter(n -> visited.contains(n.id())).toList(), edges, diagnostics, graph.dependencies(),
            graph.repositories().stream().filter(r -> repositoryTypes.contains(r.repositoryType())).toList());
    }
    @GetMapping("/{snapshotId}/source")
    public Graph.Source source(@PathVariable String snapshotId, @RequestParam String filePath, @RequestParam int startLine, @RequestParam int endLine) throws IOException {
        return store.source(snapshotId, filePath, startLine, endLine);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalid(IllegalArgumentException error) { return Map.of("message", error.getMessage()); }
    @ExceptionHandler(SnapshotStore.AnalysisBusyException.class)
    @ResponseStatus(HttpStatus.TOO_MANY_REQUESTS)
    public Map<String, String> busy(SnapshotStore.AnalysisBusyException error) { return Map.of("code", "ANALYZER_BUSY", "message", error.getMessage()); }
    @ExceptionHandler(DependencyException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidDependency(DependencyException error) {
        return Map.of("message", error.getMessage(), "code", error.code(), "dependency", error.dependency());
    }
    @ExceptionHandler(NoSuchFileException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> missing(NoSuchFileException error) { return Map.of("message", "Snapshot, symbol, or file not found"); }
    @ExceptionHandler(SnapshotReadException.class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    public Map<String, String> unreadable(SnapshotReadException error) {
        return Map.of("code", "SNAPSHOT_UNREADABLE", "message", "快照损坏或无法读取，请选择其他快照。");
    }
}
