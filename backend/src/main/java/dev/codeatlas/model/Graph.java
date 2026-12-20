package dev.codeatlas.model;

import java.util.List;
import java.util.Map;

public record Graph(String snapshotId, String repositoryName, String analyzerVersion,
                    List<Symbol> nodes, List<Edge> edges, List<String> diagnostics,
                    Map<String, String> files, List<Dependency> dependencies, List<RepositoryInfo> repositories) {
    public Graph {
        dependencies = dependencies == null ? List.of() : List.copyOf(dependencies);
        repositories = repositories == null ? List.of() : List.copyOf(repositories);
    }
    public record Evidence(String kind, String label, String filePath, int startLine, int endLine) {}
    public record RepositoryInfo(String repositoryType, String entityType, String idType, String status,
                                 List<Evidence> evidence, List<String> diagnostics) {}
    public record Condition(String property, String operator, int parameterIndex, boolean ignoreCase) {}
    public record DataAccess(String repositoryType, String entityType, String idType, String kind,
                             String operation, String status, String summary, String queryLanguage,
                             String queryText, List<Condition> conditions, List<Evidence> evidence,
                             List<String> diagnostics) {}
    public record Dependency(String name, String sha256, long sizeBytes, int classCount, boolean multiRelease) {}
    public record MapperAccess(String mapperType, String statementId, String status, String operation,
                               String statementType, String summary, String sqlText, String xmlText,
                               List<Evidence> evidence, List<String> diagnostics) {}
    public record Symbol(String id, String owner, String name, String kind, String layer,
                         String filePath, int startLine, int endLine, boolean entryPoint) {}
    public record Edge(String source, String target, String kind, String resolution,
                       String reason, String filePath, int callLine, String expression,
                       String reasonCode, String declaredSignature, int callColumn, int callEndLine,
                       String declarationOrigin, DataAccess dataAccess, MapperAccess mapperAccess) {
        public Edge(String source, String target, String kind, String resolution, String reason, String filePath,
                    int callLine, String expression, String reasonCode, String declaredSignature, int callColumn, int callEndLine) {
            this(source, target, kind, resolution, reason, filePath, callLine, expression,
                reasonCode, declaredSignature, callColumn, callEndLine, null, null, null);
        }
        public Edge withDeclarationOrigin(String origin) {
            return new Edge(source, target, kind, resolution, reason, filePath, callLine, expression,
                reasonCode, declaredSignature, callColumn, callEndLine, origin, dataAccess, mapperAccess);
        }
        public Edge withDataAccess(DataAccess access) {
            return new Edge(source, target, kind, resolution, reason, filePath, callLine, expression,
                reasonCode, declaredSignature, callColumn, callEndLine, declarationOrigin, access, mapperAccess);
        }
        public Edge withMapperAccess(MapperAccess access) {
            return new Edge(source, target, kind, resolution, reason, filePath, callLine, expression,
                reasonCode, declaredSignature, callColumn, callEndLine, declarationOrigin, dataAccess, access);
        }
        // Old immutable snapshots have none of the four new evidence fields.
        public Edge {
            if (reasonCode == null) reasonCode = "LEGACY_UNCLASSIFIED";
            if (callColumn < 1) callColumn = 1;
            if (callEndLine < callLine) callEndLine = callLine;
        }
    }
    public record Source(String snapshotId, String filePath, int startLine, int endLine,
                         String content) {}
    public record View(String snapshotId, String repositoryName, String analyzerVersion,
                       List<Symbol> nodes, List<Edge> edges, List<String> diagnostics, List<Dependency> dependencies,
                       List<RepositoryInfo> repositories) {}
    public View view() { return new View(snapshotId, repositoryName, analyzerVersion, nodes, edges, diagnostics, dependencies, repositories); }
}
