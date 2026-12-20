package dev.codeatlas.parser;

import com.github.javaparser.ast.*;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.model.typesystem.ReferenceTypeImpl;
import com.github.javaparser.resolution.types.*;
import dev.codeatlas.model.Graph.*;
import java.util.*;
import java.util.regex.Pattern;

/** Adds evidence alongside call edges. Never changes resolution or invents proxy implementation targets. */
final class RepositoryAnalyzer {
    private static final String ROOT = "org.springframework.data.repository.Repository";
    private static final String QUERY = "org.springframework.data.jpa.repository.Query";
    private static final String NATIVE = "org.springframework.data.jpa.repository.NativeQuery";
    private static final String MODIFYING = "org.springframework.data.jpa.repository.Modifying";
    private static final Set<String> CRUD = Set.of("org.springframework.data.repository.CrudRepository",
        "org.springframework.data.repository.ListCrudRepository", "org.springframework.data.repository.PagingAndSortingRepository",
        "org.springframework.data.repository.ListPagingAndSortingRepository", "org.springframework.data.jpa.repository.JpaRepository");
    private static final Set<String> SPECIAL = Set.of("org.springframework.data.domain.Pageable", "org.springframework.data.domain.Sort");
    private static final Pattern SUBJECT = Pattern.compile("^(find|read|get|query|search|stream|count|exists|delete|remove)By(.+)$");
    private static final List<String> OPERATORS = List.of("IsNotNull", "StartingWith", "EndingWith", "Containing",
        "GreaterThan", "LessThan", "IsNull", "Equals", "True", "False", "Is");
    private final Map<String, LocatedType> types = new TreeMap<>();
    private final Map<String, List<LocatedMethod>> methods = new HashMap<>();
    private final Map<String, MethodCallExpr> calls = new HashMap<>();
    private final Map<String, RepositoryInfo> repositories = new TreeMap<>();
    private final Map<String, List<ResolvedReferenceType>> ancestry = new HashMap<>();
    private final boolean namedQueries;
    private record LocatedType(String path, ClassOrInterfaceDeclaration node) {}
    private record LocatedMethod(String path, MethodDeclaration node) {}
    private record Property(String type, String owner, Evidence evidence) {}
    private record Binding(RepositoryInfo info, ResolvedReferenceType entity, List<ResolvedReferenceType> chain) {}

    RepositoryAnalyzer(Map<String, CompilationUnit> units, Map<String, String> files) {
        boolean named = files.keySet().stream().anyMatch(p -> p.endsWith("/orm.xml") || p.equals("orm.xml"));
        for (var entry : units.entrySet()) {
            String path = entry.getKey();
            for (var node : entry.getValue().findAll(ClassOrInterfaceDeclaration.class)) {
                node.getFullyQualifiedName().ifPresent(name -> {
                    // Duplicate source types are not a reliable semantic anchor.
                    if (types.containsKey(name)) types.put(name, null);
                    else types.put(name, new LocatedType(path, node));
                });
                for (var method : node.getMethods()) {
                    try { methods.computeIfAbsent(method.resolve().getQualifiedSignature(), k -> new ArrayList<>())
                        .add(new LocatedMethod(path, method)); }
                    catch (RuntimeException ignored) { /* The original graph retains signature diagnostics. */ }
                }
            }
            for (var annotation : entry.getValue().findAll(AnnotationExpr.class)) {
                String name = annotation.getName().getIdentifier();
                if (Set.of("NamedQuery", "NamedQueries", "NamedNativeQuery", "NamedNativeQueries").contains(name)) named = true;
            }
            for (var call : entry.getValue().findAll(MethodCallExpr.class))
                calls.put(key(path, call.getBegin().orElseThrow().line, call.getBegin().orElseThrow().column, call.toString()), call);
        }
        namedQueries = named;
        for (var entry : types.entrySet()) {
            var type = entry.getValue();
            if (type == null || !type.node().isInterface()) continue;
            try {
                Binding binding = bind(new ReferenceTypeImpl(type.node().resolve()));
                if (binding != null) repositories.put(entry.getKey(), binding.info());
            } catch (RuntimeException error) {
                if (type.node().getExtendedTypes().stream().anyMatch(t -> t.getNameAsString().endsWith("Repository")))
                    repositories.put(entry.getKey(), new RepositoryInfo(entry.getKey(), null, null, "UNSUPPORTED",
                        List.of(evidence("REPOSITORY", type.path(), type.node(), entry.getKey())),
                        List.of("REPOSITORY_TYPE_UNRESOLVED: 无法确认完整继承关系，请提供匹配版本的依赖；未推断实体。")));
            }
        }
    }

    List<RepositoryInfo> repositories() { return List.copyOf(repositories.values()); }

    List<Edge> enrich(List<Edge> edges) {
        Map<String, DataAccess> cache = new HashMap<>();
        Set<String> seen = new HashSet<>();
        List<Edge> result = new ArrayList<>();
        for (var edge : edges) {
            if (!edge.kind().equals("CALLS") || Set.of("INFERRED", "AMBIGUOUS").contains(edge.resolution())
                || Set.of("NO_IMPLEMENTATION_CANDIDATE", "UNSUPPORTED_INJECTION", "UNSUPPORTED_IMPLEMENTATION").contains(edge.reasonCode())) {
                result.add(edge); continue;
            }
            String key = key(edge.filePath(), edge.callLine(), edge.callColumn(), edge.expression());
            if (seen.add(key)) {
                var call = calls.get(key);
                if (call != null) {
                    var access = analyze(call);
                    if (access != null) cache.put(key, access);
                }
            }
            result.add(cache.containsKey(key) ? edge.withDataAccess(cache.get(key)) : edge);
        }
        return result;
    }

    private DataAccess analyze(MethodCallExpr call) {
        Binding binding;
        try {
            if (call.getScope().isEmpty()) return null;
            ResolvedType receiver = call.getScope().get().calculateResolvedType();
            if (!receiver.isReferenceType()) return null;
            // Concrete custom implementations have arbitrary behavior.
            if (!receiver.asReferenceType().getTypeDeclaration().orElseThrow().isInterface()) return null;
            binding = bind(receiver.asReferenceType());
        } catch (RuntimeException error) { return null; }
        if (binding == null) return null;
        List<Evidence> evidence = new ArrayList<>(binding.info().evidence());
        if (!binding.info().status().equals("BOUND"))
            return unsupported(binding, evidence, "REPOSITORY_TYPE_UNBOUND", "实体或主键泛型尚未确定。");
        try {
            ResolvedMethodDeclaration resolved = call.resolve();
            if (resolved.isDefaultMethod() || resolved.isStatic())
                return unsupported(binding, evidence, "CUSTOM_METHOD", "默认方法或静态方法不按数据操作推断。");
            String signature = resolved.getQualifiedSignature();
            var declarations = methods.getOrDefault(signature, List.of());
            if (declarations.size() > 1)
                return unsupported(binding, evidence, "AMBIGUOUS_DECLARATION", "存在多个源码声明。");
            LocatedMethod source = declarations.isEmpty() ? null : declarations.getFirst();
            if (source != null) {
                evidence.add(evidence("METHOD", source.path(), source.node(), signature));
                if (source.node().getBody().isPresent())
                    return unsupported(binding, evidence, "CUSTOM_METHOD", "具有方法体的声明不按数据操作推断。");
                var query = annotation(source.node(), QUERY);
                var nativeQuery = annotation(source.node(), NATIVE);
                if (query != null && nativeQuery != null)
                    return unsupported(binding, evidence, "CONFLICTING_QUERY", "同时声明 Query 与 NativeQuery。");
                if (query != null || nativeQuery != null)
                    return declaredQuery(binding, source, query != null ? query : nativeQuery, nativeQuery != null, evidence);
                if (!source.node().getAnnotations().isEmpty() && source.node().getAnnotations().stream()
                    .anyMatch(a -> !Set.of("org.springframework.data.repository.query.Param", "java.lang.Override",
                        "org.springframework.transaction.annotation.Transactional", "org.springframework.cache.annotation.Cacheable")
                        .contains(annotationName(a))))
                    return unsupported(binding, evidence, "UNSUPPORTED_METHOD_ANNOTATION", "方法注解可能改变执行语义，未按名称推断。");
            }
            String declaring = resolved.declaringType().getQualifiedName();
            if (!CRUD.contains(declaring) && bind(new ReferenceTypeImpl(resolved.declaringType())) == null)
                return unsupported(binding, evidence, "CUSTOM_FRAGMENT", "方法声明来自自定义扩展接口。");
            String operation = crud(resolved, binding, CRUD.contains(declaring));
            if (operation != null) return access(binding, "CRUD", operation, "INFERRED",
                "根据 Repository 标准签名标注操作类别；未确认代理实现或运行时 SQL。", null, null, List.of(), evidence,
                List.of("RUNTIME_IMPLEMENTATION_NOT_EVALUATED"));
            if (source == null)
                return unsupported(binding, evidence, "EXTERNAL_METHOD_METADATA_ONLY", "外部自定义方法缺少可核查的源码注解。");
            if (namedQueries)
                return unsupported(binding, evidence, "NAMED_QUERY_OR_XML_PRESENT", "项目包含命名查询或 orm.xml，名称推导可能被覆盖。");
            return derived(binding, resolved, evidence);
        } catch (RuntimeException error) {
            return unsupported(binding, evidence, "REPOSITORY_METHOD_UNRESOLVED", "未能唯一解析方法或其参数类型。");
        }
    }

    private Binding bind(ResolvedReferenceType receiver) {
        List<ResolvedReferenceType> chain = hierarchy(receiver);
        var roots = chain.stream().filter(t -> t.getQualifiedName().equals(ROOT)).toList();
        if (roots.isEmpty()) return null;
        List<Evidence> evidence = new ArrayList<>();
        for (var type : chain) {
            var located = types.get(type.getQualifiedName());
            if (located != null && located.node().isInterface())
                evidence.add(evidence("REPOSITORY", located.path(), located.node(), type.describe()));
        }
        Set<String> pairs = new HashSet<>();
        boolean unbound = false;
        ResolvedType entity = null, id = null;
        for (var root : roots) {
            var values = root.typeParametersValues();
            if (values.size() != 2 || !concrete(values.get(0)) || !concrete(values.get(1))) {
                unbound = true;
                continue;
            }
            pairs.add(values.get(0).describe() + "|" + values.get(1).describe());
            entity = values.get(0); id = values.get(1);
        }
        if (unbound || pairs.size() != 1 || entity == null || !entity.isReferenceType())
            return new Binding(new RepositoryInfo(receiver.getQualifiedName(), null, null, "UNSUPPORTED",
                List.copyOf(evidence), List.of("REPOSITORY_TYPE_UNBOUND: 泛型未确定、原始类型或存在冲突。")), null, chain);
        var locatedEntity = types.get(entity.asReferenceType().getQualifiedName());
        if (locatedEntity != null) evidence.add(evidence("ENTITY", locatedEntity.path(), locatedEntity.node(), entity.describe()));
        return new Binding(new RepositoryInfo(receiver.getQualifiedName(), entity.describe(), id.describe(), "BOUND",
            List.copyOf(evidence), locatedEntity == null ? List.of("ENTITY_SOURCE_UNAVAILABLE") : List.of()),
            entity.asReferenceType(), chain);
    }

    private boolean concrete(ResolvedType type) {
        if (type.isTypeVariable() || type.isWildcard()) return false;
        return !type.isReferenceType() || type.asReferenceType().typeParametersValues().stream().allMatch(this::concrete);
    }

    private List<ResolvedReferenceType> hierarchy(ResolvedReferenceType start) {
        if (ancestry.containsKey(start.describe())) return ancestry.get(start.describe());
        List<ResolvedReferenceType> result = new ArrayList<>();
        Deque<ResolvedReferenceType> pending = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        pending.add(start);
        while (!pending.isEmpty()) {
            var type = pending.removeFirst();
            if (!visited.add(type.describe())) continue;
            if (visited.size() > 128) throw new IllegalArgumentException("Inheritance limit");
            result.add(type);
            pending.addAll(type.getDirectAncestors());
        }
        ancestry.put(start.describe(), List.copyOf(result));
        return result;
    }

    private String crud(ResolvedMethodDeclaration method, Binding binding, boolean frameworkOwner) {
        String name = method.getName();
        int count = method.getNumberOfParams();
        String returned = method.getReturnType().describe();
        if (!frameworkOwner) {
            String entity = binding.info().entityType();
            if (name.equals("findById") && !returned.equals("java.util.Optional<" + entity + ">")) return null;
            if (name.equals("save") && !returned.equals(entity)) return null;
            if (name.equals("findAll")) {
                String container = count == 1 && method.getParam(0).getType().describe().equals("org.springframework.data.domain.Pageable")
                    ? "org.springframework.data.domain.Page" : null;
                if (container != null ? !returned.equals(container + "<" + entity + ">")
                    : !Set.of("java.lang.Iterable<" + entity + ">", "java.util.List<" + entity + ">",
                        "java.util.Collection<" + entity + ">", "java.util.Set<" + entity + ">").contains(returned)) return null;
            }
        }
        if (name.equals("count") && !Set.of("long", "java.lang.Long").contains(returned)) return null;
        if (name.equals("existsById") && !Set.of("boolean", "java.lang.Boolean").contains(returned)) return null;
        if (Set.of("delete", "deleteById", "deleteAll", "deleteAllById").contains(name) && !returned.equals("void")) return null;
        if (count == 0) return switch (name) {
            case "findAll" -> "READ"; case "count" -> "COUNT"; case "deleteAll" -> "DELETE"; default -> null;
        };
        if (count != 1) return null;
        String parameter = method.getParam(0).getType().describe();
        if (name.equals("findAll") && SPECIAL.contains(parameter)) return "READ";
        if (Set.of("findById", "existsById", "deleteById").contains(name)
            && (frameworkOwner || parameter.equals(binding.info().idType())))
            return name.equals("findById") ? "READ" : name.equals("existsById") ? "EXISTS" : "DELETE";
        if (Set.of("save", "delete").contains(name) && (frameworkOwner || parameter.equals(binding.info().entityType())))
            return name.equals("save") ? "WRITE" : "DELETE";
        if (frameworkOwner) return switch (name) {
            case "saveAll", "saveAndFlush", "saveAllAndFlush" -> "WRITE";
            case "findAllById", "getReferenceById", "getById" -> "READ";
            case "deleteAll", "deleteAllById", "deleteAllInBatch", "deleteAllByIdInBatch" -> "DELETE";
            default -> null;
        };
        return null;
    }

    private DataAccess declaredQuery(Binding binding, LocatedMethod source, AnnotationExpr annotation,
                                    boolean nativeAnnotation, List<Evidence> evidence) {
        evidence.add(evidence("QUERY", source.path(), annotation, annotation.getNameAsString()));
        String query = literal(attribute(annotation, "value"));
        Expression nativeFlag = attribute(annotation, "nativeQuery");
        if (nativeFlag != null && !nativeFlag.isBooleanLiteralExpr())
            return unsupported(binding, evidence, "NON_LITERAL_QUERY_MODE", "nativeQuery 使用常量或表达式，未推断查询语言。");
        boolean sql = nativeAnnotation || (nativeFlag != null && nativeFlag.asBooleanLiteralExpr().getValue());
        if (query == null || query.isBlank())
            return unsupported(binding, evidence, "NON_LITERAL_QUERY", "查询值缺失或使用常量/表达式；请通过注解源码查看原声明。");
        boolean modifying = annotation(source.node(), MODIFYING) != null;
        return access(binding, "DECLARED_QUERY", modifying ? "WRITE" : "UNKNOWN", "DECLARED",
            "源码注解中的查询原文；不解析 SQL、不确认涉及的表或实际运行结果。",
            sql ? "SQL" : "JPQL", query, List.of(), evidence, List.of("QUERY_TEXT_NOT_VALIDATED", "RUNTIME_IMPLEMENTATION_NOT_EVALUATED"));
    }

    private DataAccess derived(Binding binding, ResolvedMethodDeclaration method, List<Evidence> evidence) {
        var matcher = SUBJECT.matcher(method.getName());
        if (!matcher.matches())
            return unsupported(binding, evidence, "UNSUPPORTED_QUERY_NAME", "查询名称不在当前支持的语法范围。");
        String predicate = matcher.group(2);
        if (predicate.contains("_") || predicate.contains("OrderBy") || predicate.contains("AllIgnoreCase")
            || Pattern.compile("Or(?=[A-Z])").matcher(predicate).find())
            return unsupported(binding, evidence, "UNSUPPORTED_QUERY_GRAMMAR", "当前不解释嵌套属性、Or、排序或全局忽略大小写。");
        Map<String, Property> properties = properties(binding.entity());
        List<Condition> conditions = new ArrayList<>();
        int parameterIndex = 0;
        var parameters = new ArrayList<Integer>();
        for (int i = 0; i < method.getNumberOfParams(); i++)
            if (!SPECIAL.contains(method.getParam(i).getType().describe())) parameters.add(i);
        for (String part : predicate.split("And(?=[A-Z])", -1)) {
            boolean ignoreCase = part.endsWith("IgnoreCase");
            if (ignoreCase) part = part.substring(0, part.length() - 10);
            String operator = "Equals";
            for (String suffix : OPERATORS) {
                if (part.endsWith(suffix)) { operator = suffix; part = part.substring(0, part.length() - suffix.length()); break; }
            }
            if (part.isEmpty()) return unsupported(binding, evidence, "UNSUPPORTED_PROPERTY", "条件缺少实体属性。");
            String property = Character.toLowerCase(part.charAt(0)) + part.substring(1);
            Property found = properties.get(property);
            if (found == null) return unsupported(binding, evidence, "PROPERTY_NOT_VERIFIED",
                "无法唯一核对实体的直接属性 " + property + "；可能缺少源码、属性有歧义或属于嵌套路径。");
            if ((ignoreCase || Set.of("StartingWith", "EndingWith", "Containing").contains(operator))
                && !found.type().equals("java.lang.String"))
                return unsupported(binding, evidence, "UNSUPPORTED_PROPERTY_TYPE", "字符串操作的属性类型未确认。");
            if (Set.of("True", "False").contains(operator) && !Set.of("boolean", "java.lang.Boolean").contains(found.type()))
                return unsupported(binding, evidence, "UNSUPPORTED_PROPERTY_TYPE", "布尔条件的属性类型未确认。");
            boolean takesArgument = !Set.of("IsNull", "IsNotNull", "True", "False").contains(operator);
            if ((!takesArgument && ignoreCase)
                || (Set.of("IsNull", "IsNotNull").contains(operator) && !boxed(found.type()).equals(found.type())))
                return unsupported(binding, evidence, "UNSUPPORTED_PROPERTY_TYPE", "该属性类型或忽略大小写修饰不适用于当前条件。");
            int index = -1;
            if (takesArgument) {
                if (parameterIndex >= parameters.size())
                    return unsupported(binding, evidence, "QUERY_PARAMETER_MISMATCH", "条件与绑定参数数量不匹配。");
                index = parameters.get(parameterIndex++);
                if (!boxed(found.type()).equals(boxed(method.getParam(index).getType().describe())))
                    return unsupported(binding, evidence, "QUERY_PARAMETER_TYPE_UNSUPPORTED", "属性与参数类型不一致或需要额外的泛型/转换规则。");
            }
            evidence.add(found.evidence());
            conditions.add(new Condition(property, operator.equals("Is") ? "Equals" : operator, index, ignoreCase));
        }
        if (parameterIndex != parameters.size())
            return unsupported(binding, evidence, "QUERY_PARAMETER_MISMATCH", "条件与绑定参数数量不匹配。");
        String operation = switch (matcher.group(1)) {
            case "delete", "remove" -> "DELETE"; case "count" -> "COUNT"; case "exists" -> "EXISTS"; default -> "READ";
        };
        return access(binding, "DERIVED_QUERY", operation, "INFERRED",
            "根据方法名与实体属性推断的查询候选；多个条件以 AND 连接，未确认查询查找策略或自定义实现。",
            null, null, conditions, evidence, List.of("QUERY_LOOKUP_STRATEGY_NOT_EVALUATED", "RUNTIME_IMPLEMENTATION_NOT_EVALUATED"));
    }

    private Map<String, Property> properties(ResolvedReferenceType entity) {
        Map<String, Property> result = new HashMap<>();
        Set<String> blocked = new HashSet<>();
        for (var parent : hierarchy(entity)) {
            var source = types.get(parent.getQualifiedName());
            if (source == null) continue;
            for (var field : source.node().getFields()) {
                if (field.isStatic() || field.isTransient() || hasTransient(field)) {
                    field.getVariables().forEach(v -> blocked.add(v.getNameAsString()));
                    continue;
                }
                for (var variable : field.getVariables()) {
                    try { addProperty(result, blocked, variable.getNameAsString(), new Property(variable.getType().resolve().describe(),
                        parent.getQualifiedName(), evidence("PROPERTY", source.path(), field, variable.getNameAsString()))); }
                    catch (RuntimeException ignored) { blocked.add(variable.getNameAsString()); }
                }
            }
            for (var method : source.node().getMethods()) {
                if (method.isStatic() || !method.isPublic() || !method.getParameters().isEmpty() || method.getType().isVoidType()) continue;
                String name = method.getNameAsString();
                String tail = name.startsWith("get") ? name.substring(3) : name.startsWith("is") ? name.substring(2) : "";
                if (tail.isEmpty() || !Character.isUpperCase(tail.charAt(0))) continue;
                String property = Character.toLowerCase(tail.charAt(0)) + tail.substring(1);
                if (hasTransient(method)) { blocked.add(property); continue; }
                try {
                    String type = method.getType().resolve().describe();
                    if (name.startsWith("is") && !type.equals("boolean")) continue;
                    addProperty(result, blocked, property, new Property(type, parent.getQualifiedName(),
                        evidence("PROPERTY", source.path(), method, property)));
                } catch (RuntimeException ignored) { blocked.add(property); }
            }
        }
        blocked.forEach(result::remove);
        return result;
    }

    private String boxed(String type) {
        return switch (type) {
            case "int" -> "java.lang.Integer"; case "long" -> "java.lang.Long"; case "boolean" -> "java.lang.Boolean";
            case "short" -> "java.lang.Short"; case "byte" -> "java.lang.Byte"; case "char" -> "java.lang.Character";
            case "float" -> "java.lang.Float"; case "double" -> "java.lang.Double"; default -> type;
        };
    }

    private void addProperty(Map<String, Property> properties, Set<String> blocked, String name, Property value) {
        var old = properties.putIfAbsent(name, value);
        if (old != null && (!old.owner().equals(value.owner()) || !old.type().equals(value.type()))) blocked.add(name);
    }
    private boolean hasTransient(NodeWithAnnotations<?> node) {
        return annotation(node, "jakarta.persistence.Transient") != null || annotation(node, "javax.persistence.Transient") != null;
    }
    private AnnotationExpr annotation(NodeWithAnnotations<?> node, String qualified) {
        return node.getAnnotations().stream().filter(a -> annotationName(a).equals(qualified)).findFirst().orElse(null);
    }
    private String annotationName(AnnotationExpr annotation) {
        try { return annotation.resolve().getQualifiedName(); }
        catch (RuntimeException error) { return ""; }
    }
    private Expression attribute(AnnotationExpr annotation, String name) {
        if (annotation.isSingleMemberAnnotationExpr() && name.equals("value")) return annotation.asSingleMemberAnnotationExpr().getMemberValue();
        if (annotation.isNormalAnnotationExpr()) return annotation.asNormalAnnotationExpr().getPairs().stream()
            .filter(p -> p.getNameAsString().equals(name)).map(p -> p.getValue()).findFirst().orElse(null);
        return null;
    }
    private String literal(Expression value) {
        if (value == null) return null;
        if (value.isStringLiteralExpr()) return value.asStringLiteralExpr().asString();
        if (value.isTextBlockLiteralExpr()) return value.asTextBlockLiteralExpr().asString();
        return null;
    }
    private DataAccess unsupported(Binding binding, List<Evidence> evidence, String code, String reason) {
        return access(binding, "UNSUPPORTED", "UNKNOWN", "UNSUPPORTED", reason, null, null, List.of(), evidence, List.of(code));
    }
    private DataAccess access(Binding binding, String kind, String operation, String status, String summary,
                              String language, String query, List<Condition> conditions, List<Evidence> evidence,
                              List<String> diagnostics) {
        return new DataAccess(binding.info().repositoryType(), binding.info().entityType(), binding.info().idType(), kind,
            operation, status, summary, language, query, List.copyOf(conditions), evidence.stream().distinct().toList(), diagnostics);
    }
    private Evidence evidence(String kind, String path, Node node, String label) {
        int start = node.getBegin().orElseThrow().line;
        return new Evidence(kind, label, path, start, Math.min(start + 499, node.getEnd().orElseThrow().line));
    }
    private String key(String path, int line, int column, String expression) {
        return path + "\0" + line + "\0" + column + "\0" + expression;
    }
}
