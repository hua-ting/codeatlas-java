package dev.codeatlas.model;

import java.nio.file.NoSuchFileException;
import java.util.*;

/** Queries immutable graph evidence; never invents edges from names or interface similarity. */
public final class GraphQueries {
    private GraphQueries() {}
    public record SearchResult(String snapshotId, String query, String kind, int total, int offset,
                               int limit, Integer nextOffset, List<Graph.Symbol> symbols) {}
    public record EntryPath(Graph.Symbol entry, List<Graph.Edge> edges) {}
    public record CallersResult(Graph.Symbol root, int depth, boolean truncated, List<String> limits,
                                List<EntryPath> entryPaths, Graph.View graph) {}

    public static SearchResult search(Graph graph, String query, String kind, int offset, int limit) {
        if (query == null || query.isBlank() || query.length() > 200)
            throw new IllegalArgumentException("query must contain 1–200 characters");
        if (!Set.of("ALL", "METHOD", "TYPE").contains(kind)) throw new IllegalArgumentException("kind must be ALL, METHOD or TYPE");
        if (offset < 0 || limit < 1 || limit > 100) throw new IllegalArgumentException("offset must be >= 0; limit must be 1–100");
        String normalized = query.strip().toLowerCase(Locale.ROOT);
        var matches = graph.nodes().stream()
            .filter(n -> kind.equals("ALL") || (kind.equals("METHOD") == n.kind().equals("METHOD")))
            .filter(n -> qualified(n).toLowerCase(Locale.ROOT).contains(normalized)
                || n.name().toLowerCase(Locale.ROOT).contains(normalized))
            .sorted(Comparator.comparingInt((Graph.Symbol n) -> rank(n, normalized)).thenComparing(Graph.Symbol::id)
                .thenComparingInt(Graph.Symbol::startLine)).toList();
        int from = Math.min(offset, matches.size());
        int to = from + Math.min(limit, matches.size() - from);
        return new SearchResult(graph.snapshotId(), query.strip(), kind, matches.size(), offset, limit,
            to < matches.size() ? to : null, List.copyOf(matches.subList(from, to)));
    }

    private static String qualified(Graph.Symbol node) {
        int separator = node.id().indexOf("::");
        return separator < 0 ? node.id() : node.id().substring(separator + 2);
    }
    private static int rank(Graph.Symbol node, String query) {
        String qualified = qualified(node).toLowerCase(Locale.ROOT);
        String name = node.name().toLowerCase(Locale.ROOT);
        if (qualified.equals(query)) return 0;
        if (name.equals(query)) return 1;
        if (qualified.startsWith(query) || name.startsWith(query)) return 2;
        return 3;
    }

    public static CallersResult callers(Graph graph, String symbolKey, int depth) throws NoSuchFileException {
        if (depth < 0 || depth > 8) throw new IllegalArgumentException("depth must be between 0 and 8");
        Map<String, Graph.Symbol> symbols = new HashMap<>();
        Set<String> duplicates = new HashSet<>();
        for (var node : graph.nodes()) if (symbols.putIfAbsent(node.id(), node) != null) duplicates.add(node.id());
        var root = symbols.get(symbolKey);
        if (root == null) throw new NoSuchFileException("Symbol not found");
        if (!root.kind().equals("METHOD")) throw new IllegalArgumentException("caller tracing requires a METHOD symbol");
        if (duplicates.contains(symbolKey)) throw new IllegalArgumentException("selected symbol has duplicate declarations");
        Map<String, List<Graph.Edge>> incoming = new HashMap<>();
        boolean invalidEdges = false;
        for (var edge : graph.edges()) {
            if (!edge.kind().equals("CALLS") || edge.target() == null) continue;
            if (!symbols.containsKey(edge.source()) || !symbols.containsKey(edge.target())
                || duplicates.contains(edge.source()) || duplicates.contains(edge.target())) {
                invalidEdges = true; continue;
            }
            incoming.computeIfAbsent(edge.target(), k -> new ArrayList<>()).add(edge);
        }
        Comparator<Graph.Edge> order = Comparator.comparing(Graph.Edge::source).thenComparing(Graph.Edge::filePath)
            .thenComparingInt(Graph.Edge::callLine).thenComparingInt(Graph.Edge::callColumn)
            .thenComparing(Graph.Edge::expression).thenComparing(Graph.Edge::target)
            .thenComparing(Graph.Edge::reasonCode).thenComparing(Graph.Edge::resolution);
        incoming.values().forEach(list -> list.sort(order));
        Map<String, Integer> distances = new LinkedHashMap<>();
        Map<String, Graph.Edge> towardRoot = new HashMap<>();
        LinkedHashSet<Graph.Edge> edges = new LinkedHashSet<>();
        LinkedHashSet<String> limits = new LinkedHashSet<>();
        distances.put(symbolKey, 0);
        Deque<String> queue = new ArrayDeque<>();
        queue.add(symbolKey);
        while (!queue.isEmpty()) {
            String target = queue.removeFirst();
            int distance = distances.get(target);
            var candidates = incoming.getOrDefault(target, List.of());
            if (distance == depth) {
                if (candidates.stream().anyMatch(e -> !edges.contains(e))) limits.add("DEPTH_LIMIT");
                continue;
            }
            for (var edge : candidates) {
                if (edges.contains(edge)) continue;
                if (edges.size() == 500) { limits.add("EDGE_LIMIT"); continue; }
                if (!distances.containsKey(edge.source())) {
                    if (distances.size() == 200) { limits.add("NODE_LIMIT"); continue; }
                    distances.put(edge.source(), distance + 1);
                    towardRoot.put(edge.source(), edge);
                    queue.addLast(edge.source());
                }
                edges.add(edge);
            }
        }
        var selected = graph.nodes().stream().filter(n -> distances.containsKey(n.id())).sorted(Comparator.comparing(Graph.Symbol::id)).toList();
        List<EntryPath> paths = new ArrayList<>();
        for (var node : selected) if (node.entryPoint()) {
            List<Graph.Edge> path = new ArrayList<>();
            String cursor = node.id();
            while (!cursor.equals(symbolKey)) {
                var edge = towardRoot.get(cursor);
                path.add(edge);
                cursor = edge.target();
            }
            paths.add(new EntryPath(node, List.copyOf(path)));
        }
        Set<String> repositoryTypes = new HashSet<>();
        edges.stream().map(Graph.Edge::dataAccess).filter(Objects::nonNull).forEach(a -> repositoryTypes.add(a.repositoryType()));
        List<String> diagnostics = new ArrayList<>(graph.diagnostics());
        diagnostics.add("CALLERS_STATIC_CANDIDATES: follow existing CALLS targets only; unresolved targets cannot be attributed; no runtime impact guarantee. One shortest evidence path per entry, not all paths.");
        if (invalidEdges) diagnostics.add("CALLERS_INVALID_OR_DUPLICATE_SYMBOL_EDGES_SKIPPED");
        limits.forEach(reason -> diagnostics.add("CALLERS_TRUNCATED: " + reason));
        var view = new Graph.View(graph.snapshotId(), graph.repositoryName(), graph.analyzerVersion(), selected, List.copyOf(edges),
            List.copyOf(diagnostics), graph.dependencies(), graph.repositories().stream().filter(r -> repositoryTypes.contains(r.repositoryType())).toList());
        return new CallersResult(root, depth, !limits.isEmpty(), List.copyOf(limits), List.copyOf(paths), view);
    }
}
