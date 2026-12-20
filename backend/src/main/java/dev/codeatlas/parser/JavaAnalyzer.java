package dev.codeatlas.parser;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.resolution.MethodAmbiguityException;
import com.github.javaparser.resolution.UnsolvedSymbolException;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.*;
import dev.codeatlas.model.Graph;
import dev.codeatlas.dependency.DependencyLoader;
import dev.codeatlas.dependency.DependencyException;
import java.io.IOException;
import dev.codeatlas.model.Graph.Edge;
import dev.codeatlas.model.Graph.Symbol;
import java.nio.file.Path;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
public class JavaAnalyzer {
    public static final String VERSION = "0.7.0";
    private record TypeInfo(String qualifiedName, String id, String path, NodeWithAnnotations<?> declaration,
                            boolean interfaceType, boolean abstractType, String simpleName) {}
    // declaration is a MethodDeclaration or ConstructorDeclaration; constructors
    // are indexed as METHOD-kind symbols so search/callers/compare reuse holds.
    private record MethodInfo(String qualifiedSignature, String id, TypeInfo owner, Node declaration) {}
    private record Injection(String qualifier, String evidence, boolean supported) {}

    public Graph analyze(Path root, String snapshot, String name, Map<String, String> files, List<String> warnings,
                         DependencyLoader.Loaded dependencies) {
        List<String> diagnostics = new ArrayList<>(warnings);
        var config = new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21);
        var parser = new JavaParser(config);
        Map<String, CompilationUnit> units = new TreeMap<>();
        Set<Path> sourceRoots = new TreeSet<>();
        files.forEach((path, content) -> {
            if (!path.endsWith(".java")) return;
            var parsed = parser.parse(content);
            if (!parsed.isSuccessful()) {
                diagnostics.add("PARSE_FAILED " + path + ": " + parsed.getProblems());
                return;
            }
            CompilationUnit unit = parsed.getResult().orElseThrow();
            Path sourceRoot = root.resolve(path).getParent();
            if (unit.getPackageDeclaration().isPresent()) {
                String[] parts = unit.getPackageDeclaration().get().getNameAsString().split("\\.");
                for (int i = parts.length - 1; i >= 0; i--) {
                    if (sourceRoot != null && sourceRoot.getFileName().toString().equals(parts[i])) sourceRoot = sourceRoot.getParent();
                    else { sourceRoot = root; break; }
                }
            }
            sourceRoots.add(sourceRoot);
        });
        CombinedTypeSolver solver = new CombinedTypeSolver(new ReflectionTypeSolver(true));
        sourceRoots.forEach(p -> solver.add(new JavaParserTypeSolver(p, new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21))));
        for (int i = 0; i < dependencies.classRoots().size(); i++) {
            try { solver.add(new JarTypeSolver(dependencies.classRoots().get(i))); }
            catch (IOException | RuntimeException e) {
                throw new DependencyException("DEPENDENCY_SOLVER_FAILED", dependencies.metadata().get(i).name(), "无法建立依赖类型索引");
            }
        }
        diagnostics.add("DEPENDENCIES_LOADED " + dependencies.metadata().size() + " JAR(s); Java 21 metadata only");
        config.setSymbolResolver(new JavaSymbolSolver(solver));
        files.forEach((path, content) -> {
            if (!path.endsWith(".java")) return;
            var parsed = parser.parse(content);
            if (parsed.isSuccessful()) {
                var unit = parsed.getResult().orElseThrow();
                unit.setStorage(root.resolve(path));
                units.put(path, unit);
            }
        });
        List<Symbol> nodes = new ArrayList<>();
        List<Edge> edges = new ArrayList<>();
        List<TypeInfo> types = new ArrayList<>();
        List<MethodInfo> methods = new ArrayList<>();
        units.forEach((path, unit) -> {
            for (var declaration : unit.findAll(ClassOrInterfaceDeclaration.class)) {
                var qualified = declaration.getFullyQualifiedName();
                if (qualified.isEmpty()) { diagnostics.add("UNSUPPORTED_LOCAL_CLASS " + path); continue; }
                String id = path + "::" + qualified.get();
                var type = new TypeInfo(qualified.get(), id, path, declaration, declaration.isInterface(), declaration.isAbstract(), declaration.getNameAsString());
                types.add(type);
                nodes.add(symbol(id, id, declaration.getNameAsString(), declaration.isInterface() ? "INTERFACE" : "CLASS", layer(declaration), path, declaration, false));
                for (var method : declaration.getMethods()) {
                    String signature;
                    try { signature = method.resolve().getQualifiedSignature(); }
                    catch (RuntimeException e) {
                        signature = qualified.get() + "." + method.getSignature().asString();
                        diagnostics.add("UNRESOLVED_SIGNATURE " + path + ":" + line(method));
                    }
                    String methodId = path + "::" + signature;
                    methods.add(new MethodInfo(signature, methodId, type, method));
                    boolean entry = annotation(method, "RequestMapping", "GetMapping", "PostMapping", "PutMapping", "DeleteMapping", "PatchMapping") && annotation(declaration, "RestController", "Controller");
                    nodes.add(symbol(methodId, id, method.getSignature().asString(), "METHOD", layer(declaration), path, method, entry));
                }
                for (var constructor : declaration.getConstructors()) {
                    String signature;
                    try { signature = constructor.resolve().getQualifiedSignature(); }
                    catch (RuntimeException e) {
                        signature = qualified.get() + "." + constructor.getSignature().asString();
                        diagnostics.add("UNRESOLVED_SIGNATURE " + path + ":" + line(constructor));
                    }
                    String constructorId = path + "::" + signature;
                    methods.add(new MethodInfo(signature, constructorId, type, constructor));
                    nodes.add(symbol(constructorId, id, constructor.getSignature().asString(), "METHOD", layer(declaration), path, constructor, false));
                }
            }
            for (var declaration : unit.findAll(RecordDeclaration.class)) {
                var qualified = declaration.getFullyQualifiedName();
                if (qualified.isEmpty()) { diagnostics.add("UNSUPPORTED_LOCAL_CLASS " + path); continue; }
                String id = path + "::" + qualified.get();
                var type = new TypeInfo(qualified.get(), id, path, declaration, false, false, declaration.getNameAsString());
                types.add(type);
                nodes.add(symbol(id, id, declaration.getNameAsString(), "RECORD", layer(declaration), path, declaration, false));
                addExplicitCallables(nodes, methods, diagnostics, path, type, qualified.get(), layer(declaration),
                    declaration.getMethods(), declaration.getConstructors());
            }
            for (var declaration : unit.findAll(EnumDeclaration.class)) {
                var qualified = declaration.getFullyQualifiedName();
                if (qualified.isEmpty()) { diagnostics.add("UNSUPPORTED_LOCAL_CLASS " + path); continue; }
                String id = path + "::" + qualified.get();
                boolean abstractType = declaration.getMethods().stream().anyMatch(MethodDeclaration::isAbstract);
                var type = new TypeInfo(qualified.get(), id, path, declaration, false, abstractType, declaration.getNameAsString());
                types.add(type);
                nodes.add(symbol(id, id, declaration.getNameAsString(), "ENUM", layer(declaration), path, declaration, false));
                addExplicitCallables(nodes, methods, diagnostics, path, type, qualified.get(), layer(declaration),
                    declaration.getMethods(), declaration.getConstructors());
            }
            if (!unit.findAll(RecordDeclaration.class).isEmpty() || !unit.findAll(EnumDeclaration.class).isEmpty())
                diagnostics.add("RECORD_ENUM_SCOPE implicit record accessors/canonical constructors, compact constructors, and enum constant bodies are not modeled " + path);
        });
        for (var type : types) {
            for (var implemented : implementedTypes(type)) {
                try {
                    String qualified = implemented.resolve().asReferenceType().getQualifiedName();
                    var matches = types.stream().filter(t -> t.qualifiedName().equals(qualified)).toList();
                    for (var target : matches) edges.add(new Edge(type.id(), target.id(), "IMPLEMENTS", matches.size() == 1 ? "RESOLVED" : "AMBIGUOUS", "Declared interface", type.path(), line(implemented), implemented.toString(),
                        matches.size() == 1 ? "DECLARED_INTERFACE" : "DUPLICATE_DECLARATION", qualified, column(implemented), endLine(implemented)));
                } catch (RuntimeException e) { diagnostics.add("UNRESOLVED_INTERFACE " + type.path() + ":" + line(implemented)); }
            }
        }
        Map<String, List<MethodInfo>> bySignature = new HashMap<>();
        for (var method : methods) bySignature.computeIfAbsent(method.qualifiedSignature(), key -> new ArrayList<>()).add(method);
        Set<String> projectTypes = new HashSet<>();
        units.values().forEach(unit -> {
            unit.findAll(ClassOrInterfaceDeclaration.class).forEach(type -> type.getFullyQualifiedName().ifPresent(projectTypes::add));
            unit.findAll(RecordDeclaration.class).forEach(type -> type.getFullyQualifiedName().ifPresent(projectTypes::add));
            unit.findAll(EnumDeclaration.class).forEach(type -> type.getFullyQualifiedName().ifPresent(projectTypes::add));
            unit.findAll(AnnotationDeclaration.class).forEach(type -> type.getFullyQualifiedName().ifPresent(projectTypes::add));
        });
        for (String type : projectTypes) {
            if (dependencies.origins().containsKey(type)) diagnostics.add("SOURCE_SHADOWS_DEPENDENCY " + type);
        }
        for (var method : methods) {
            for (var call : method.declaration().findAll(MethodCallExpr.class)) {
                // Calls inside nested/local classes belong to their own callables, not this one.
                if (nearestCallable(call) != method.declaration()) continue;
                if (nearestTypeDeclaration(call) != method.owner().declaration()) continue;
                String signature;
                String declaringType;
                try {
                    var resolved = call.resolve();
                    signature = resolved.getQualifiedSignature();
                    declaringType = resolved.declaringType().getQualifiedName();
                } catch (RuntimeException e) {
                    edges.add(failedCall(method, call, e));
                    continue;
                }
                var targets = bySignature.getOrDefault(signature, List.of());
                if (targets.isEmpty()) {
                    boolean inProject = projectTypes.contains(declaringType);
                    edges.add(callEdge(method, null, "UNRESOLVED", inProject ? "UNSUPPORTED_DECLARATION" : "EXTERNAL_DECLARATION",
                        inProject ? "声明位于项目内，但该方法尚未被索引（例如 record、enum 或隐式方法）。"
                            : "已识别声明，但源码不在当前快照中，无法继续追踪。",
                        signature, call).withDeclarationOrigin(inProject ? "PROJECT" : dependencies.origins().getOrDefault(declaringType,
                            declaringType.startsWith("java.") || declaringType.startsWith("javax.") ? "JDK" : "UNKNOWN")));
                    continue;
                }
                for (var target : targets) edges.add(callEdge(method, target.id(), targets.size() == 1 ? "RESOLVED" : "AMBIGUOUS",
                    targets.size() == 1 ? "JAVA_DECLARATION" : "DUPLICATE_DECLARATION",
                    targets.size() == 1 ? "根据 Java 方法签名定位声明；不保证运行时分派到该方法。" : "快照中存在同签名声明，保留全部目标。",
                    signature, call));
                if (targets.size() != 1 || !targets.getFirst().owner().interfaceType()) continue;
                dispatch(method, call, targets.getFirst(), methods, types, edges);
            }
            for (var creation : method.declaration().findAll(ObjectCreationExpr.class)) {
                if (nearestCallable(creation) != method.declaration()) continue;
                if (nearestTypeDeclaration(creation) != method.owner().declaration()) continue;
                try {
                    var resolved = creation.resolve();
                    addConstructorCallEdges(edges, method, creation, resolved.getQualifiedSignature(),
                        resolved.declaringType().getQualifiedName(), bySignature, projectTypes, dependencies.origins());
                } catch (RuntimeException e) { edges.add(failedCall(method, creation, e)); }
            }
            for (var invocation : method.declaration().findAll(ExplicitConstructorInvocationStmt.class)) {
                if (nearestCallable(invocation) != method.declaration()) continue;
                if (nearestTypeDeclaration(invocation) != method.owner().declaration()) continue;
                try {
                    var resolved = invocation.resolve();
                    addConstructorCallEdges(edges, method, invocation, resolved.getQualifiedSignature(),
                        resolved.declaringType().getQualifiedName(), bySignature, projectTypes, dependencies.origins());
                } catch (RuntimeException e) { edges.add(failedCall(method, invocation, e)); }
            }
        }
        diagnostics.add("Scope: UTF-8 Java 21; no build execution or dependency download. Method references, reflection, AOP, inherited bean resolution, @Bean factories and active profiles are not fully modeled.");
        var repositoryAnalyzer = new RepositoryAnalyzer(units, files);
        var enrichedEdges = repositoryAnalyzer.enrich(edges);
        var mapperAnalyzer = new MapperAnalyzer(units, files);
        enrichedEdges = mapperAnalyzer.enrich(enrichedEdges);
        diagnostics.addAll(mapperAnalyzer.diagnostics());
        diagnostics.add("REPOSITORY_SEMANTICS: declaration evidence and static candidates only; query lookup strategy, custom implementations and runtime SQL are not evaluated.");
        return new Graph(snapshot, name, VERSION, List.copyOf(nodes), List.copyOf(enrichedEdges), List.copyOf(diagnostics),
            Map.copyOf(files), dependencies.metadata(), repositoryAnalyzer.repositories());
    }

    private void addConstructorCallEdges(List<Edge> edges, MethodInfo caller, Node creation, String signature, String declaringType,
                                         Map<String, List<MethodInfo>> bySignature, Set<String> projectTypes, Map<String, String> origins) {
        var targets = bySignature.getOrDefault(signature, List.of());
        if (targets.isEmpty()) {
            boolean inProject = projectTypes.contains(declaringType);
            edges.add(callEdge(caller, null, "UNRESOLVED", inProject ? "UNSUPPORTED_DECLARATION" : "EXTERNAL_DECLARATION",
                inProject ? "声明位于项目内，但该构造器尚未被索引（例如 record、enum 或没有显式声明的隐式默认构造器）。"
                    : "已识别声明，但源码不在当前快照中，无法继续追踪。",
                signature, creation).withDeclarationOrigin(inProject ? "PROJECT" : origins.getOrDefault(declaringType,
                    declaringType.startsWith("java.") || declaringType.startsWith("javax.") ? "JDK" : "UNKNOWN")));
            return;
        }
        for (var target : targets) edges.add(callEdge(caller, target.id(), targets.size() == 1 ? "RESOLVED" : "AMBIGUOUS",
            targets.size() == 1 ? "JAVA_DECLARATION" : "DUPLICATE_DECLARATION",
            targets.size() == 1 ? "根据 Java 构造器签名定位声明；不保证运行时实际执行该构造器。" : "快照中存在同签名构造器，保留全部目标。",
            signature, creation));
    }

    private static Node nearestCallable(Node node) {
        Node current = node.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof MethodDeclaration || current instanceof ConstructorDeclaration) return current;
            current = current.getParentNode().orElse(null);
        }
        return null;
    }

    private void addExplicitCallables(List<Symbol> nodes, List<MethodInfo> methods, List<String> diagnostics, String path,
                                      TypeInfo type, String qualifiedName, String layer,
                                      List<MethodDeclaration> methodDeclarations, List<ConstructorDeclaration> constructorDeclarations) {
        for (var method : methodDeclarations) {
            String signature = resolveMethodSignature(method, qualifiedName, path, diagnostics);
            String methodId = path + "::" + signature;
            methods.add(new MethodInfo(signature, methodId, type, method));
            nodes.add(symbol(methodId, type.id(), method.getSignature().asString(), "METHOD", layer, path, method, false));
        }
        for (var constructor : constructorDeclarations) {
            String signature = resolveConstructorSignature(constructor, qualifiedName, path, diagnostics);
            String constructorId = path + "::" + signature;
            methods.add(new MethodInfo(signature, constructorId, type, constructor));
            nodes.add(symbol(constructorId, type.id(), constructor.getSignature().asString(), "METHOD", layer, path, constructor, false));
        }
    }

    private String resolveMethodSignature(MethodDeclaration method, String qualifiedName, String path, List<String> diagnostics) {
        try { return method.resolve().getQualifiedSignature(); }
        catch (RuntimeException e) {
            diagnostics.add("UNRESOLVED_SIGNATURE " + path + ":" + line(method));
            return qualifiedName + "." + method.getSignature().asString();
        }
    }

    private String resolveConstructorSignature(ConstructorDeclaration constructor, String qualifiedName, String path, List<String> diagnostics) {
        try { return constructor.resolve().getQualifiedSignature(); }
        catch (RuntimeException e) {
            diagnostics.add("UNRESOLVED_SIGNATURE " + path + ":" + line(constructor));
            return qualifiedName + "." + constructor.getSignature().asString();
        }
    }

    private static List<ClassOrInterfaceType> implementedTypes(TypeInfo type) {
        if (type.declaration() instanceof ClassOrInterfaceDeclaration declaration) return declaration.getImplementedTypes();
        if (type.declaration() instanceof RecordDeclaration declaration) return declaration.getImplementedTypes();
        if (type.declaration() instanceof EnumDeclaration declaration) return declaration.getImplementedTypes();
        return List.of();
    }

    private static Node nearestTypeDeclaration(Node node) {
        Node current = node.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof ClassOrInterfaceDeclaration || current instanceof RecordDeclaration || current instanceof EnumDeclaration) return current;
            current = current.getParentNode().orElse(null);
        }
        return null;
    }

    private void dispatch(MethodInfo caller, MethodCallExpr call, MethodInfo declared, List<MethodInfo> methods, List<TypeInfo> types, List<Edge> edges) {
        Injection injection = caller.owner().declaration() instanceof ClassOrInterfaceDeclaration ownerClass
            ? injectedField(ownerClass, call) : null;
        if (injection == null) return;
        if (!injection.supported()) {
            edges.add(callEdge(caller, null, "UNRESOLVED", "UNSUPPORTED_INJECTION", injection.evidence(), declared.qualifiedSignature(), call));
            return;
        }
        final String requested = injection.qualifier();
        List<TypeInfo> candidates = types.stream().filter(t -> !t.interfaceType() && !t.abstractType())
            .filter(t -> annotation(t.declaration(), "Service", "Component", "Repository", "Controller", "RestController"))
            .filter(t -> implementsDirectly(t, declared.owner().qualifiedName()))
            .filter(t -> requested.isEmpty() || beanName(t).equals(requested) || stringValue(t.declaration(), "Qualifier").equals(requested)).toList();
        boolean selectedPrimary = false;
        if (requested.isEmpty()) {
            var primary = candidates.stream().filter(t -> annotation(t.declaration(), "Primary")).toList();
            if (primary.size() == 1) { candidates = primary; selectedPrimary = true; }
        }
        if (candidates.isEmpty()) {
            edges.add(callEdge(caller, null, "UNRESOLVED", "NO_IMPLEMENTATION_CANDIDATE",
                injection.evidence() + "；当前规则未找到直接实现的组件候选，不代表运行时不存在 Bean。",
                declared.qualifiedSignature(), call));
            return;
        }
        String localSignature = declared.qualifiedSignature().substring(declared.owner().qualifiedName().length());
        for (var candidate : candidates) {
            var implementations = methods.stream().filter(m -> m.owner().id().equals(candidate.id()) && m.qualifiedSignature().equals(candidate.qualifiedName() + localSignature)).toList();
            String evidence = injection.evidence() + "；候选组件 " + candidate.qualifiedName()
                + (selectedPrimary ? "；通过 @Primary 筛选" : "")
                + "；未评估条件配置、活动 profile 或运行时代理。";
            if (implementations.isEmpty()) {
                edges.add(callEdge(caller, null, "UNRESOLVED", "UNSUPPORTED_IMPLEMENTATION",
                    evidence + " 当前未索引到实现方法（继承实现、默认方法或泛型签名可能需要额外处理）。", declared.qualifiedSignature(), call));
            }
            for (var implementation : implementations) edges.add(callEdge(caller, implementation.id(), candidates.size() == 1 ? "INFERRED" : "AMBIGUOUS",
                candidates.size() == 1 ? "SPRING_CANDIDATE" : "MULTIPLE_BEAN_CANDIDATES", evidence, declared.qualifiedSignature(), call));
        }
    }

    private boolean implementsDirectly(TypeInfo type, String interfaceName) {
        return implementedTypes(type).stream().anyMatch(t -> {
            try { return t.resolve().asReferenceType().getQualifiedName().equals(interfaceName); }
            catch (RuntimeException e) { return false; }
        });
    }

    private Injection injectedField(ClassOrInterfaceDeclaration owner, MethodCallExpr call) {
        if (call.getScope().isEmpty()) return null;
        Expression scope = call.getScope().get();
        String name;
        try {
            if (scope.isNameExpr()) {
                if (!scope.asNameExpr().resolve().isField()) return null;
                name = scope.asNameExpr().getNameAsString();
            } else if (scope.isFieldAccessExpr() && scope.asFieldAccessExpr().getScope().isThisExpr()) name = scope.asFieldAccessExpr().getNameAsString();
            else return null;
        } catch (RuntimeException e) { return null; }
        var field = owner.getFieldByName(name).orElse(null);
        if (field == null) return null;
        if (annotation(field, "Autowired", "Inject", "Resource")) return injection(field, "字段注入 " + name);
        var constructors = owner.getConstructors().stream()
            .filter(c -> owner.getConstructors().size() == 1 || annotation(c, "Autowired", "Inject")).toList();
        if (constructors.size() > 1) return new Injection("", "存在多个注入构造器，暂不推断容器选择。", false);
        for (var constructor : constructors) {
            for (var assignment : constructor.findAll(AssignExpr.class)) {
                if (!assignment.getTarget().toString().equals("this." + name) || !assignment.getValue().isNameExpr()) continue;
                String param = assignment.getValue().asNameExpr().getNameAsString();
                var parameter = constructor.getParameters().stream().filter(p -> p.getNameAsString().equals(param)).findFirst();
                var variable = field.getVariables().stream().filter(v -> v.getNameAsString().equals(name)).findFirst().orElseThrow();
                if (parameter.isPresent() && parameter.get().getType().asString().equals(variable.getType().asString())) {
                    // Only a direct constructor assignment is evidence of wiring.
                    if (!constructor.getBody().getStatements().stream()
                        .anyMatch(statement -> statement.toString().equals(assignment + ";"))) {
                        return new Injection("", "构造器中的字段赋值不是直接语句，暂不推断条件或嵌套赋值。", false);
                    }
                    long assignments = constructor.findAll(AssignExpr.class).stream()
                        .filter(a -> a.getTarget().toString().equals("this." + name)).count();
                    if (assignments != 1) return new Injection("", "构造器多次赋值该字段，无法确定注入来源。", false);
                    return injection(parameter.get(), "构造器参数 " + param + " → this." + name);
                }
            }
        }
        return null;
    }

    private Injection injection(NodeWithAnnotations<?> node, String evidence) {
        String qualifier = stringValue(node, "Qualifier");
        if (annotation(node, "Qualifier") && qualifier.isEmpty()) {
            return new Injection("", evidence + "；仅支持非空字符串字面量 @Qualifier，暂不求值常量或自定义限定符。", false);
        }
        if (annotation(node, "Resource")) {
            // @Resource defaults to name-based lookup and can specify a different type.
            return new Injection("", evidence + "；@Resource 的名称/类型查找规则尚未建模。", false);
        }
        return new Injection(qualifier, evidence + (qualifier.isEmpty() ? "" : "；@Qualifier(\"" + qualifier + "\")"), true);
    }

    private Edge failedCall(MethodInfo method, Node call, RuntimeException error) {
        String code = "RESOLUTION_ERROR";
        String status = "UNRESOLVED";
        String reason = "解析器无法完成该调用分析，保留调用位置，不猜测目标。";
        if (error instanceof MethodAmbiguityException) {
            code = "AMBIGUOUS_OVERLOAD"; status = "AMBIGUOUS";
            reason = "重载方法无法唯一确定；不猜测目标，需结合源码核对参数类型。";
        } else if (error instanceof UnsolvedSymbolException) {
            code = "SYMBOL_NOT_FOUND";
            reason = "解析所需的类型、变量或方法符号不可用；可能涉及缺少依赖、生成代码或不完整源码。";
        } else if (error instanceof UnsupportedOperationException) {
            code = "UNSUPPORTED_SYNTAX";
            reason = "解析器暂不支持该表达式或类型的解析。";
        }
        return callEdge(method, null, status, code, reason + " [" + error.getClass().getSimpleName() + "]", null, call);
    }

    private String beanName(TypeInfo type) {
        for (String annotation : List.of("Service", "Component", "Repository", "Controller", "RestController")) {
            String value = stringValue(type.declaration(), annotation);
            if (!value.isEmpty()) return value;
        }
        String name = type.simpleName();
        return Character.toLowerCase(name.charAt(0)) + name.substring(1);
    }

    private String stringValue(NodeWithAnnotations<?> node, String name) {
        var a = node.getAnnotations().stream().filter(x -> x.getName().getIdentifier().equals(name)).findFirst();
        if (a.isEmpty()) return "";
        Expression value = null;
        if (a.get().isSingleMemberAnnotationExpr()) value = a.get().asSingleMemberAnnotationExpr().getMemberValue();
        if (a.get().isNormalAnnotationExpr()) value = a.get().asNormalAnnotationExpr().getPairs().stream().filter(p -> p.getNameAsString().equals("value") || p.getNameAsString().equals("name")).map(MemberValuePair::getValue).findFirst().orElse(null);
        return value != null && value.isStringLiteralExpr() ? value.asStringLiteralExpr().asString() : "";
    }

    private static boolean annotation(NodeWithAnnotations<?> node, String... names) {
        Set<String> accepted = Set.of(names);
        return node.getAnnotations().stream().anyMatch(a -> accepted.contains(a.getName().getIdentifier()));
    }
    private String layer(NodeWithAnnotations<?> type) {
        if (annotation(type, "RestController", "Controller")) return "API";
        if (annotation(type, "Service")) return "SERVICE";
        if (annotation(type, "Repository", "Mapper")) return "DATA";
        if (annotation(type, "Configuration")) return "CONFIG";
        return "OTHER";
    }
    private static int line(Node node) { return node.getRange().map(r -> r.begin.line).orElse(1); }
    private static int column(Node node) { return node.getRange().map(r -> r.begin.column).orElse(1); }
    private static int endLine(Node node) { return node.getRange().map(r -> r.end.line).orElse(line(node)); }
    private Symbol symbol(String id, String owner, String name, String kind, String layer, String path, Node node, boolean entry) {
        return new Symbol(id, owner, name, kind, layer, path, line(node), node.getRange().map(r -> r.end.line).orElse(1), entry);
    }
    private Edge callEdge(MethodInfo caller, String target, String status, String code, String reason, String signature, Node call) {
        return new Edge(caller.id(), target, "CALLS", status, reason, caller.owner().path(), line(call), call.toString(),
            code, signature, column(call), endLine(call));
    }
}
