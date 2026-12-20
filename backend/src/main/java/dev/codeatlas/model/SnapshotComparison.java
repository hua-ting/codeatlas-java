package dev.codeatlas.model;

import dev.codeatlas.store.SnapshotStore;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * Compares two immutable snapshots without re-reading the original source
 * directories. File changes are content based. Symbol identity is the
 * owning type's qualified name plus the signature text recorded on the
 * symbol (for methods), never the snapshot-local symbol id (which embeds
 * the file path). Symbols that cannot be matched reliably are reported as
 * uncertain instead of being guessed.
 */
public record SnapshotComparison(
        SnapshotRef base,
        SnapshotRef target,
        boolean sameSnapshot,
        boolean comparable,
        int depth,
        List<String> diagnostics,
        FileSummary files,
        List<FileChange> fileChanges,
        SymbolSummary symbols,
        List<SymbolChange> symbolChanges,
        List<String> uncertain) {

    /** Maximum number of per-method caller impacts computed for one comparison. */
    static final int IMPACT_LIMIT = 200;

    public record SnapshotRef(String snapshotId, String repositoryName, String analyzerVersion,
                              String createdAt, String sourcePath, List<Graph.Dependency> dependencies) {}
    public record FileSummary(int added, int removed, int modified, int unchanged, int baseTotal, int targetTotal) {}
    public record FileChange(String path, String change, Integer baseLineCount, Integer targetLineCount,
                             String baseSha256, String targetSha256) {}
    public record SymbolSummary(int typesAdded, int typesRemoved, int typesChanged, int typesUnchanged,
                                int methodsAdded, int methodsRemoved, int methodsChanged, int methodsUnchanged) {}
    public record Impact(boolean available, boolean truncated, List<String> limits,
                         List<GraphQueries.EntryPath> entryPaths, String unavailableReason) {}
    public record SymbolChange(String kind, String change, String key, String name, String owner,
                               String baseSymbolId, String targetSymbolId,
                               String baseFilePath, String targetFilePath,
                               Integer baseStartLine, Integer baseEndLine,
                               Integer targetStartLine, Integer targetEndLine,
                               Impact baseImpact, Impact targetImpact) {}

    private record SideIndex(Map<String, List<Graph.Symbol>> types, Map<String, List<Graph.Symbol>> methods,
                             Map<String, String> qualifiedTypeById) {}

    public static SnapshotComparison compare(Graph baseGraph, Graph targetGraph,
                                             SnapshotStore.SnapshotMetadata baseMetadata,
                                             SnapshotStore.SnapshotMetadata targetMetadata,
                                             List<String> loadDiagnostics, int depth) {
        if (depth < 0 || depth > 8) throw new IllegalArgumentException("depth must be between 0 and 8");
        var base = reference(baseGraph, baseMetadata);
        var target = reference(targetGraph, targetMetadata);
        boolean same = baseGraph.snapshotId().equals(targetGraph.snapshotId());
        boolean comparable = baseGraph.analyzerVersion().equals(targetGraph.analyzerVersion());

        var diagnostics = new ArrayList<>(loadDiagnostics == null ? List.of() : loadDiagnostics);
        if (same) diagnostics.add("SAME_SNAPSHOT: base and target are the same snapshot; every change list is empty.");
        if (!comparable) diagnostics.add("ANALYZER_VERSION_DIFFERS: base " + baseGraph.analyzerVersion()
            + " vs target " + targetGraph.analyzerVersion() + "; symbol matching may be unreliable.");
        if (!baseGraph.repositoryName().equals(targetGraph.repositoryName()))
            diagnostics.add("REPOSITORY_NAME_DIFFERS: base " + baseGraph.repositoryName()
                + " vs target " + targetGraph.repositoryName() + ".");
        if (baseMetadata != null && targetMetadata != null && !same
                && !Objects.equals(baseMetadata.sourcePath(), targetMetadata.sourcePath()))
            diagnostics.add("SOURCE_PATH_DIFFERS: snapshots were frozen from different source paths.");
        var dependencyNote = dependencyDifference(baseGraph.dependencies(), targetGraph.dependencies());
        if (dependencyNote != null) diagnostics.add(dependencyNote);
        diagnostics.add("SYMBOL_MATCH_KEY: owning type qualified name plus recorded signature text; "
            + "snapshot-local symbol ids and line numbers are not compared directly.");
        diagnostics.add("RENAMES_NOT_GUESSED: a rename, a signature change, or a different written "
            + "parameter-type form appears as one removal plus one addition instead of a change.");
        diagnostics.add("CALLERS_STATIC_CANDIDATES: impact lists follow existing CALLS edges only "
            + "and are not a runtime impact guarantee.");

        // ---- files (content based) ----
        var fileChanges = new ArrayList<FileChange>();
        int filesAdded = 0, filesRemoved = 0, filesModified = 0, filesUnchanged = 0;
        var paths = new TreeSet<>(baseGraph.files().keySet());
        paths.addAll(targetGraph.files().keySet());
        for (String path : paths) {
            String before = baseGraph.files().get(path);
            String after = targetGraph.files().get(path);
            if (before == null) {
                filesAdded++;
                fileChanges.add(new FileChange(path, "ADDED", null, lineCount(after), null, sha256(after)));
            } else if (after == null) {
                filesRemoved++;
                fileChanges.add(new FileChange(path, "REMOVED", lineCount(before), null, sha256(before), null));
            } else if (!before.equals(after)) {
                filesModified++;
                fileChanges.add(new FileChange(path, "MODIFIED", lineCount(before), lineCount(after), sha256(before), sha256(after)));
            } else {
                filesUnchanged++;
            }
        }
        var fileSummary = new FileSummary(filesAdded, filesRemoved, filesModified, filesUnchanged,
            baseGraph.files().size(), targetGraph.files().size());

        // ---- symbols (types and methods) ----
        var uncertain = new ArrayList<String>();
        var symbolChanges = new ArrayList<SymbolChange>();
        var baseIndex = index(baseGraph, uncertain, "base");
        var targetIndex = index(targetGraph, uncertain, "target");
        int[] counts = new int[8]; // typesAdded, typesRemoved, typesChanged, typesUnchanged, methods*, ...
        int[] impactBudget = {IMPACT_LIMIT};
        compareKind(true, baseIndex, targetIndex, baseGraph, targetGraph, depth, counts, impactBudget, symbolChanges, uncertain);
        compareKind(false, baseIndex, targetIndex, baseGraph, targetGraph, depth, counts, impactBudget, symbolChanges, uncertain);
        symbolChanges.sort(Comparator.comparing(SymbolChange::kind).thenComparing(SymbolChange::key).thenComparing(SymbolChange::change));
        var symbolSummary = new SymbolSummary(counts[0], counts[1], counts[2], counts[3], counts[4], counts[5], counts[6], counts[7]);

        return new SnapshotComparison(base, target, same, comparable, depth,
            List.copyOf(diagnostics), fileSummary, List.copyOf(fileChanges),
            symbolSummary, List.copyOf(symbolChanges), List.copyOf(uncertain));
    }

    private static SnapshotRef reference(Graph graph, SnapshotStore.SnapshotMetadata metadata) {
        return new SnapshotRef(graph.snapshotId(), graph.repositoryName(), graph.analyzerVersion(),
            metadata == null ? null : metadata.createdAt(),
            metadata == null ? null : metadata.sourcePath(),
            graph.dependencies() == null ? List.of() : graph.dependencies());
    }

    private static String dependencyDifference(List<Graph.Dependency> base, List<Graph.Dependency> target) {
        var before = new HashSet<String>();
        var after = new HashSet<String>();
        if (base != null) for (var d : base) before.add(d.name() + "@" + d.sha256());
        if (target != null) for (var d : target) after.add(d.name() + "@" + d.sha256());
        if (before.equals(after)) return null;
        var added = new TreeSet<>(after); added.removeAll(before);
        var removed = new TreeSet<>(before); removed.removeAll(after);
        return "DEPENDENCY_SET_DIFFERS: added " + added + "; removed " + removed + ".";
    }

    private static SideIndex index(Graph graph, List<String> uncertain, String side) {
        var qualifiedTypeById = new HashMap<String, String>();
        var types = new LinkedHashMap<String, List<Graph.Symbol>>();
        var methods = new LinkedHashMap<String, List<Graph.Symbol>>();
        for (var node : graph.nodes()) {
            if (node == null || node.kind() == null) continue;
            if (!node.kind().equals("METHOD")) {
                String qualified = qualifiedName(node.id());
                qualifiedTypeById.put(node.id(), qualified);
                types.computeIfAbsent(qualified, k -> new ArrayList<>()).add(node);
            }
        }
        for (var node : graph.nodes()) {
            if (node == null || !"METHOD".equals(node.kind())) continue;
            if (node.name() == null || node.name().isBlank()) {
                uncertain.add("SYMBOL_WITHOUT_SIGNATURE " + side + " " + node.id());
                continue;
            }
            String owner = node.owner() == null ? "" : node.owner();
            String ownerQualified = qualifiedTypeById.getOrDefault(owner, qualifiedName(owner));
            if (ownerQualified.isBlank()) {
                uncertain.add("METHOD_WITHOUT_OWNER " + side + " " + node.id());
                continue;
            }
            methods.computeIfAbsent(ownerQualified + "." + node.name(), k -> new ArrayList<>()).add(node);
        }
        return new SideIndex(types, methods, qualifiedTypeById);
    }

    private static void compareKind(boolean typeKind, SideIndex baseIndex, SideIndex targetIndex,
                                    Graph baseGraph, Graph targetGraph, int depth, int[] counts,
                                    int[] impactBudget, List<SymbolChange> out, List<String> uncertain) {
        var baseMap = typeKind ? baseIndex.types() : baseIndex.methods();
        var targetMap = typeKind ? targetIndex.types() : targetIndex.methods();
        int offset = typeKind ? 0 : 4;
        var keys = new TreeSet<>(baseMap.keySet());
        keys.addAll(targetMap.keySet());
        for (String key : keys) {
            var before = baseMap.getOrDefault(key, List.of());
            var after = targetMap.getOrDefault(key, List.of());
            if (before.size() > 1 || after.size() > 1) {
                for (var s : before) uncertain.add("DUPLICATE_SYMBOL_KEY base " + key + " " + s.id() + " " + s.filePath() + ":" + s.startLine());
                for (var s : after) uncertain.add("DUPLICATE_SYMBOL_KEY target " + key + " " + s.id() + " " + s.filePath() + ":" + s.startLine());
                continue;
            }
            Graph.Symbol b = before.isEmpty() ? null : before.get(0);
            Graph.Symbol t = after.isEmpty() ? null : after.get(0);
            if (b != null && t != null) {
                String beforeText = segment(baseGraph, b);
                String afterText = segment(targetGraph, t);
                if (beforeText == null || afterText == null) {
                    uncertain.add("SYMBOL_RANGE_UNREADABLE " + key + " base=" + b.filePath() + ":" + b.startLine() + "-" + b.endLine()
                        + " target=" + t.filePath() + ":" + t.startLine() + "-" + t.endLine());
                    continue;
                }
                if (beforeText.equals(afterText)) { counts[offset + 3]++; continue; }
                counts[offset + 2]++;
                out.add(change(b, t, "CHANGED", key,
                    typeKind ? null : impact(baseGraph, b, depth, impactBudget),
                    typeKind ? null : impact(targetGraph, t, depth, impactBudget)));
            } else if (t != null) {
                counts[offset]++;
                out.add(change(null, t, "ADDED", key, null,
                    typeKind ? null : impact(targetGraph, t, depth, impactBudget)));
            } else {
                counts[offset + 1]++;
                out.add(change(b, null, "REMOVED", key,
                    typeKind ? null : impact(baseGraph, b, depth, impactBudget), null));
            }
        }
    }

    private static SymbolChange change(Graph.Symbol b, Graph.Symbol t, String change, String key, Impact baseImpact, Impact targetImpact) {
        var present = t != null ? t : b;
        String name = present.name();
        String owner;
        if ("METHOD".equals(present.kind())) {
            owner = key.substring(0, Math.max(0, key.length() - name.length() - 1));
        } else {
            owner = null;
        }
        return new SymbolChange(present.kind(), change, key, name, owner,
            b == null ? null : b.id(), t == null ? null : t.id(),
            b == null ? null : b.filePath(), t == null ? null : t.filePath(),
            b == null ? null : b.startLine(), b == null ? null : b.endLine(),
            t == null ? null : t.startLine(), t == null ? null : t.endLine(),
            baseImpact, targetImpact);
    }

    private static Impact impact(Graph graph, Graph.Symbol symbol, int depth, int[] budget) {
        if (budget[0] <= 0) return new Impact(false, false, List.of(), List.of(), "IMPACT_LIMIT_EXCEEDED");
        budget[0]--;
        try {
            var result = GraphQueries.callers(graph, symbol.id(), depth);
            return new Impact(true, result.truncated(), result.limits(), result.entryPaths(), null);
        } catch (Exception error) {
            String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
            return new Impact(false, false, List.of(), List.of(), "CALLERS_UNAVAILABLE: " + message);
        }
    }

    private static String segment(Graph graph, Graph.Symbol symbol) {
        String content = graph.files() == null ? null : graph.files().get(symbol.filePath());
        if (content == null || symbol.startLine() < 1 || symbol.endLine() < symbol.startLine()) return null;
        String[] lines = content.split("\\R", -1);
        if (symbol.endLine() > lines.length) return null;
        return String.join("\n", Arrays.copyOfRange(lines, symbol.startLine() - 1, symbol.endLine()));
    }

    private static String qualifiedName(String id) {
        if (id == null) return "";
        int separator = id.indexOf("::");
        return separator < 0 ? id : id.substring(separator + 2);
    }

    private static int lineCount(String content) {
        return content.split("\\R", -1).length;
    }

    private static String sha256(String content) {
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
