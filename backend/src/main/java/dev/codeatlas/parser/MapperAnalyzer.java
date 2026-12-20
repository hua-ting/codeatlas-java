package dev.codeatlas.parser;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import dev.codeatlas.model.Graph.*;
import java.util.*;
import java.util.regex.Pattern;
import javax.xml.stream.XMLStreamException;

/** XML declarations are separate evidence; never changes call targets or proxy confidence. */
final class MapperAnalyzer {
    private record LocatedType(String path, ClassOrInterfaceDeclaration node) {}
    private final Map<String, List<LocatedType>> types = new TreeMap<>();
    private final Map<String, MethodCallExpr> calls = new HashMap<>();
    private final Map<String, List<MapperXml.Statement>> statements = new TreeMap<>();
    private final Set<String> namespaces = new HashSet<>();
    private final Set<String> sourceAnnotations = new HashSet<>();
    private final List<String> diagnostics = new ArrayList<>();
    private boolean incomplete;

    MapperAnalyzer(Map<String, CompilationUnit> units, Map<String, String> files) {
        units.forEach((path, unit) -> {
            for (var annotation : unit.findAll(com.github.javaparser.ast.body.AnnotationDeclaration.class))
                annotation.getFullyQualifiedName().ifPresent(sourceAnnotations::add);
            for (var type : unit.findAll(ClassOrInterfaceDeclaration.class))
                type.getFullyQualifiedName().ifPresent(name -> types.computeIfAbsent(name, k -> new ArrayList<>()).add(new LocatedType(path, type)));
            for (var call : unit.findAll(MethodCallExpr.class))
                calls.put(key(path, call.getBegin().orElseThrow().line, call.getBegin().orElseThrow().column, call.toString()), call);
        });
        for (var file : new TreeMap<>(files).entrySet()) {
            if (!file.getKey().endsWith(".xml") || !Pattern.compile("<mapper(?:\\s|>)").matcher(file.getValue()).find()) continue;
            try {
                var document = MapperXml.parse(file.getKey(), file.getValue());
                if (document == null) continue;
                namespaces.add(document.namespace());
                for (var statement : document.statements())
                    statements.computeIfAbsent(statement.namespace() + "." + statement.id(), k -> new ArrayList<>()).add(statement);
                if (!types.containsKey(document.namespace())) diagnostics.add("MAPPER_INTERFACE_SOURCE_MISSING " + file.getKey() + ": " + document.namespace());
            } catch (XMLStreamException | RuntimeException error) {
                incomplete = true;
                // Do not expose parser internals or attempt a partially parsed association.
                diagnostics.add("MAPPER_XML_REJECTED " + file.getKey() + ": XML 无效、超限或包含不支持的声明；Mapper 索引不完整，停止确定关联。");
            }
        }
        statements.forEach((id, matches) -> {
            if (matches.size() > 1) diagnostics.add("MAPPER_DUPLICATE_STATEMENT " + id + ": " + matches.size());
        });
    }

    List<String> diagnostics() { return List.copyOf(diagnostics); }

    List<Edge> enrich(List<Edge> edges) {
        Map<String, MapperAccess> cache = new HashMap<>();
        List<Edge> result = new ArrayList<>();
        for (var edge : edges) {
            if (!edge.kind().equals("CALLS") || !Set.of("JAVA_DECLARATION", "EXTERNAL_DECLARATION").contains(edge.reasonCode())) {
                result.add(edge); continue;
            }
            String key = key(edge.filePath(), edge.callLine(), edge.callColumn(), edge.expression());
            if (!cache.containsKey(key)) cache.put(key, analyze(calls.get(key)));
            var access = cache.get(key);
            result.add(access == null ? edge : edge.withMapperAccess(access));
        }
        return result;
    }

    private MapperAccess analyze(MethodCallExpr call) {
        if (call == null || call.getScope().isEmpty()) return null;
        String receiver;
        String declaring;
        try {
            var type = call.getScope().get().calculateResolvedType();
            if (!type.isReferenceType() || !type.asReferenceType().getTypeDeclaration().orElseThrow().isInterface()) return null;
            receiver = type.asReferenceType().getQualifiedName();
            declaring = call.resolve().declaringType().getQualifiedName();
        } catch (RuntimeException error) { return null; }
        var located = types.getOrDefault(receiver, List.of());
        boolean candidate = namespaces.contains(receiver) || namespaces.contains(declaring)
            || located.stream().anyMatch(t -> t.node().getAnnotations().stream().anyMatch(this::mapperAnnotation));
        if (!candidate) return null;
        String id = receiver + "." + call.getNameAsString();
        List<Evidence> evidence = new ArrayList<>();
        for (var source : located) evidence.add(evidence("MAPPER_INTERFACE", source.path(), source.node(), receiver));
        var matches = statements.getOrDefault(id, List.of());
        matches.forEach(s -> evidence.add(s.evidence()));
        if (incomplete) return unsupported(receiver, id, evidence, "MAPPER_XML_INDEX_INCOMPLETE", "部分 Mapper XML 无法完整索引，未选择 SQL。");
        if (located.size() != 1) return unsupported(receiver, id, evidence, "MAPPER_INTERFACE_NOT_UNIQUE", "接口源码缺失或存在重复声明。");
        var source = located.getFirst();
        if (!declaring.equals(receiver) || !source.node().getExtendedTypes().isEmpty())
            return unsupported(receiver, id, evidence, "MAPPER_INHERITANCE_UNSUPPORTED", "首版不选择继承接口中的 XML 命名空间。");
        var methods = source.node().getMethodsByName(call.getNameAsString());
        for (var method : methods) evidence.add(evidence("MAPPER_METHOD", source.path(), method, method.getSignature().asString()));
        if (methods.size() != 1) return unsupported(receiver, id, evidence, "MAPPER_METHOD_NOT_UNIQUE", "XML id 不区分重载参数；当前方法名不唯一。");
        MethodDeclaration method = methods.getFirst();
        if (method.isStatic() || method.isDefault() || method.getBody().isPresent())
            return unsupported(receiver, id, evidence, "MAPPER_CUSTOM_METHOD", "默认、静态或带方法体的方法不关联为 XML 执行。");
        if (method.getAnnotations().stream().anyMatch(a -> !a.getNameAsString().equals("Override") && !a.getNameAsString().equals("java.lang.Override")))
            return unsupported(receiver, id, evidence, "MAPPER_METHOD_ANNOTATION_UNSUPPORTED", "方法注解可能声明 SQL 或改变映射，本轮不选择 XML 执行。");
        if (matches.isEmpty()) return unsupported(receiver, id, evidence, "MAPPER_STATEMENT_MISSING", "快照中没有匹配的 XML 语句；未确认外部资源或注解配置。");
        if (matches.size() != 1) return unsupported(receiver, id, evidence, "MAPPER_DUPLICATE_STATEMENT", "存在同 namespace/id 的多个语句，未选择数据库分支或资源。");
        var match = matches.getFirst();
        boolean supported = match.sql() != null;
        List<String> reasons = new ArrayList<>(match.diagnostics());
        reasons.add("MAPPER_REGISTRATION_NOT_EVALUATED");
        reasons.add("PARAMETER_BINDING_AND_RESULT_MAPPING_NOT_EVALUATED");
        reasons.add("RUNTIME_SQL_NOT_EVALUATED");
        return new MapperAccess(receiver, id, supported ? "DECLARED" : "UNSUPPORTED",
            supported ? switch (match.type()) { case "select" -> "READ"; case "delete" -> "DELETE"; default -> "WRITE"; } : "UNKNOWN",
            match.type().toUpperCase(Locale.ROOT), supported
                ? "接口方法与 XML namespace/id 对应；操作类别来自 XML 标签，SQL 为声明文本，未确认运行时执行。"
                : "已定位 XML 声明，但含未解释的配置或动态内容；仅展示原文，不生成最终 SQL。",
            match.sql(), match.xml(), List.copyOf(evidence), List.copyOf(reasons));
    }

    private boolean mapperAnnotation(AnnotationExpr annotation) {
        String name = annotation.getNameAsString();
        if (name.equals("org.apache.ibatis.annotations.Mapper")) return true;
        if (!name.equals("Mapper")) return false;
        try { return annotation.resolve().getQualifiedName().equals("org.apache.ibatis.annotations.Mapper"); }
        catch (RuntimeException unresolved) {
            // Explicit import is source evidence even without the annotation JAR. Never guess from a short name.
            var unit = annotation.findCompilationUnit().orElseThrow();
            String local = unit.getPackageDeclaration().map(p -> p.getNameAsString() + ".").orElse("") + "Mapper";
            return !types.containsKey(local) && !sourceAnnotations.contains(local) && unit.findAll(com.github.javaparser.ast.body.AnnotationDeclaration.class).stream()
                .noneMatch(a -> a.getNameAsString().equals("Mapper"))
                && unit.getImports().stream().filter(i -> !i.isAsterisk() && i.getNameAsString().endsWith(".Mapper")).count() == 1
                && unit.getImports().stream().anyMatch(i -> !i.isStatic() && i.getNameAsString().equals("org.apache.ibatis.annotations.Mapper"));
        }
    }

    private MapperAccess unsupported(String receiver, String id, List<Evidence> evidence, String code, String summary) {
        return new MapperAccess(receiver, id, "UNSUPPORTED", "UNKNOWN", null, summary, null, null, List.copyOf(evidence), List.of(code));
    }
    private Evidence evidence(String kind, String path, com.github.javaparser.ast.Node node, String label) {
        int start = node.getBegin().orElseThrow().line;
        return new Evidence(kind, label, path, start, Math.min(start + 499, node.getEnd().orElseThrow().line));
    }
    private String key(String path, int line, int column, String expression) {
        return path + "\0" + line + "\0" + column + "\0" + expression;
    }
}
