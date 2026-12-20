package dev.codeatlas;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.codeatlas.config.AtlasProperties;
import dev.codeatlas.model.Graph;
import dev.codeatlas.parser.JavaAnalyzer;
import dev.codeatlas.store.SnapshotStore;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class RepositorySemanticsTest {
    @TempDir Path temp;
    Path jar;
    @BeforeEach void dependencies() throws Exception {
        Map<String, String> api = new TreeMap<>();
        api.put("org/springframework/data/repository/Repository.java",
            "package org.springframework.data.repository; public interface Repository<T, ID> {}");
        api.put("org/springframework/data/repository/CrudRepository.java",
            "package org.springframework.data.repository; public interface CrudRepository<T, ID> extends Repository<T, ID> {"
            + " <S extends T> S save(S value); java.util.Optional<T> findById(ID id); boolean existsById(ID id);"
            + " void deleteById(ID id); void delete(T value); java.util.List<T> findAll(); long count(); void deleteAll(); }");
        api.put("org/springframework/data/jpa/repository/JpaRepository.java",
            "package org.springframework.data.jpa.repository; public interface JpaRepository<T, ID> extends "
            + "org.springframework.data.repository.CrudRepository<T, ID> {}");
        api.put("org/springframework/data/jpa/repository/Query.java",
            "package org.springframework.data.jpa.repository; public @interface Query { String value() default \"\"; boolean nativeQuery() default false; }");
        api.put("org/springframework/data/jpa/repository/NativeQuery.java",
            "package org.springframework.data.jpa.repository; public @interface NativeQuery { String value() default \"\"; }");
        api.put("org/springframework/data/jpa/repository/Modifying.java",
            "package org.springframework.data.jpa.repository; public @interface Modifying {}");
        api.put("org/springframework/data/domain/Pageable.java",
            "package org.springframework.data.domain; public interface Pageable {}");
        api.put("jakarta/persistence/Transient.java", "package jakarta.persistence; public @interface Transient {}");
        jar = DependencyFixtures.jar(temp.resolve("deps/api-fixture.jar"),
            DependencyFixtures.compile(temp.resolve("compile"), api), false);
    }
    Graph analyze(String code) throws Exception {
        Path root = Files.createDirectories(temp.resolve("source"));
        Files.writeString(root.resolve("Example.java"), """
            import org.springframework.data.repository.*;
            import org.springframework.data.jpa.repository.*;
            import org.springframework.data.domain.Pageable;
            import java.util.*;
            """ + code);
        return store().analyze(root.toString(), List.of(jar.toString()));
    }
    SnapshotStore store() {
        return new SnapshotStore(new AtlasProperties(List.of(temp.resolve("source")), temp.resolve("data"),
            100, 1024 * 1024, List.of(temp.resolve("deps"))), new ObjectMapper(), new JavaAnalyzer());
    }
    Graph.DataAccess access(Graph graph, String expression) {
        var edge = graph.edges().stream().filter(e -> e.expression().equals(expression)).findFirst().orElseThrow();
        assertNotNull(edge.dataAccess(), expression + " / " + edge.reasonCode() + " / " + graph.repositories());
        return edge.dataAccess();
    }
    @Test void bindsMultipleGenericLevelsAndInheritedCrud() throws Exception {
        Graph graph = analyze("""
            class Item { String name; }
            interface Base<K, V> extends JpaRepository<V, K> {}
            interface Middle<T> extends Base<Long, T> {}
            interface Items extends Middle<Item> {}
            class Use { void run(Items items, Item item) { items.save(item); items.findById(1L); items.deleteById(1L); } }
            """);
        var repo = graph.repositories().stream().filter(r -> r.repositoryType().equals("Items")).findFirst().orElseThrow();
        assertEquals("Item", repo.entityType());
        assertEquals("java.lang.Long", repo.idType());
        assertEquals("WRITE", access(graph, "items.save(item)").operation());
        assertEquals("READ", access(graph, "items.findById(1L)").operation());
        assertEquals("DELETE", access(graph, "items.deleteById(1L)").operation());
        assertTrue(graph.edges().stream().filter(e -> e.expression().equals("items.save(item)"))
            .allMatch(e -> e.target() == null && e.reasonCode().equals("EXTERNAL_DECLARATION")));
        assertTrue(repo.evidence().stream().filter(e -> e.kind().equals("REPOSITORY")).count() >= 3);
        assertEquals(graph, store().get(graph.snapshotId()));
    }
    @Test void derivedQueryVerifiesInheritedPropertyAndSkipsPageable() throws Exception {
        var graph = analyze("""
            class Parent { String lastName; }
            class Item extends Parent { boolean active; }
            interface Items extends JpaRepository<Item, Long> {
              List<Item> findByLastNameStartingWithIgnoreCaseAndActiveTrue(String prefix, Pageable page);
            }
            class Use { void run(Items items, Pageable page) { items.findByLastNameStartingWithIgnoreCaseAndActiveTrue("A", page); } }
            """);
        var access = access(graph, "items.findByLastNameStartingWithIgnoreCaseAndActiveTrue(\"A\", page)");
        assertEquals("DERIVED_QUERY", access.kind());
        assertEquals("INFERRED", access.status());
        assertEquals(List.of(new Graph.Condition("lastName", "StartingWith", 0, true),
            new Graph.Condition("active", "True", -1, false)), access.conditions());
        assertEquals(2, access.evidence().stream().filter(e -> e.kind().equals("PROPERTY")).count());
    }
    @Test void declaredQueryWinsOverNameAndKeepsOriginalLanguage() throws Exception {
        var graph = analyze("""
            class Item { String name; }
            interface Items extends JpaRepository<Item, Long> {
              @Query("select i from Item i where i.name = ?1") List<Item> deleteByMissing(String name);
              @Modifying @Query(value="delete from item where name = ?1", nativeQuery=true) void erase(String name);
              @NativeQuery("select * from item") List<Item> list();
            }
            class Use { void run(Items items) { items.deleteByMissing("a"); items.erase("a"); items.list(); } }
            """);
        var query = access(graph, "items.deleteByMissing(\"a\")");
        assertEquals("DECLARED_QUERY", query.kind());
        assertEquals("DECLARED", query.status());
        assertEquals("JPQL", query.queryLanguage());
        assertEquals("UNKNOWN", query.operation());
        assertTrue(query.conditions().isEmpty());
        assertEquals("select i from Item i where i.name = ?1", query.queryText());
        assertEquals("SQL", access(graph, "items.erase(\"a\")").queryLanguage());
        assertEquals("WRITE", access(graph, "items.erase(\"a\")").operation());
        assertEquals("SQL", access(graph, "items.list()").queryLanguage());
    }
    @Test void queryConstantsDoNotFallBackToDerivedNames() throws Exception {
        var graph = analyze("""
            class Item { String name; }
            interface Items extends JpaRepository<Item, Long> {
              String SQL = "select i from Item i";
              @Query(SQL) List<Item> findByName(String value);
            }
            class Use { void run(Items items) { items.findByName("a"); } }
            """);
        var access = access(graph, "items.findByName(\"a\")");
        assertEquals("UNSUPPORTED", access.status());
        assertTrue(access.diagnostics().contains("NON_LITERAL_QUERY"));
        assertTrue(access.evidence().stream().anyMatch(e -> e.kind().equals("QUERY")));
    }
    @Test void rejectsUnknownNestedOrAmbiguousPropertiesAndParameterMismatch() throws Exception {
        var graph = analyze("""
            class Parent { String name; }
            class Item extends Parent { String name; String city; }
            interface Items extends JpaRepository<Item, Long> {
              List<Item> findByMissing(String v);
              List<Item> findByName(String v);
              List<Item> findByCityAndCity(String a);
              List<Item> findByCityOrName(String a, String b);
              List<Item> findByAddress_City(String v);
            }
            class Use { void run(Items i) { i.findByMissing("a"); i.findByName("a"); i.findByCityAndCity("a");
              i.findByCityOrName("a","b"); i.findByAddress_City("a"); } }
            """);
        assertTrue(access(graph, "i.findByMissing(\"a\")").diagnostics().contains("PROPERTY_NOT_VERIFIED"));
        assertTrue(access(graph, "i.findByName(\"a\")").diagnostics().contains("PROPERTY_NOT_VERIFIED"));
        assertTrue(access(graph, "i.findByCityAndCity(\"a\")").diagnostics().contains("QUERY_PARAMETER_MISMATCH"));
        assertTrue(access(graph, "i.findByCityOrName(\"a\", \"b\")").diagnostics().contains("UNSUPPORTED_QUERY_GRAMMAR"));
        assertTrue(access(graph, "i.findByAddress_City(\"a\")").diagnostics().contains("UNSUPPORTED_QUERY_GRAMMAR"));
    }
    @Test void customDefaultAndFragmentMethodsAreNotCrud() throws Exception {
        var graph = analyze("""
            class Item { String name; }
            interface Extra { Item save(String value); }
            interface Items extends JpaRepository<Item, Long>, Extra {
              default long count() { return 42; }
            }
            class Use { void run(Items i) { i.count(); i.save("a"); } }
            """);
        assertTrue(access(graph, "i.count()").diagnostics().contains("CUSTOM_METHOD"));
        assertTrue(access(graph, "i.save(\"a\")").diagnostics().contains("CUSTOM_FRAGMENT"));
    }
    @Test void fakeRepositoryNamesAreNotSpringData() throws Exception {
        var graph = analyze("""
            class Item {}
            interface Repository<T, ID> { T findById(ID id); }
            interface Items extends Repository<Item, Long> {}
            class Use { void run(Items i) { i.findById(1L); } }
            """);
        assertTrue(graph.repositories().isEmpty());
        assertTrue(graph.edges().stream().allMatch(e -> e.dataAccess() == null));
    }
    @Test void rawRepositoryDoesNotInventEntity() throws Exception {
        var graph = analyze("""
            interface Items extends JpaRepository {}
            class Use { void run(Items i) { i.count(); } }
            """);
        assertNull(graph.repositories().getFirst().entityType());
        assertEquals("UNSUPPORTED", access(graph, "i.count()").status());
    }
    @Test void ormXmlSuppressesDerivedQueryGuess() throws Exception {
        Files.createDirectories(temp.resolve("source/META-INF"));
        Files.writeString(temp.resolve("source/META-INF/orm.xml"), "<entity-mappings/>");
        var graph = analyze("""
            class Item { String name; }
            interface Items extends JpaRepository<Item, Long> { List<Item> findByName(String name); }
            class Use { void run(Items i) { i.findByName("a"); } }
            """);
        assertTrue(access(graph, "i.findByName(\"a\")").diagnostics().contains("NAMED_QUERY_OR_XML_PRESENT"));
    }
    @Test void oldSnapshotsDefaultNewFieldsAndEvidenceReferencesSnapshotSource() throws Exception {
        var graph = analyze("""
            class Item { String name; }
            interface Items extends JpaRepository<Item, Long> { List<Item> findByName(String name); }
            class Use { void run(Items i) { i.findByName("a"); } }
            """);
        for (var evidence : access(graph, "i.findByName(\"a\")").evidence()) {
            var source = store().source(graph.snapshotId(), evidence.filePath(), evidence.startLine(), evidence.endLine());
            assertFalse(source.content().isBlank());
        }
        var mapper = new ObjectMapper();
        var json = mapper.valueToTree(graph);
        ((com.fasterxml.jackson.databind.node.ObjectNode) json).remove("repositories");
        for (var edge : json.path("edges")) ((com.fasterxml.jackson.databind.node.ObjectNode) edge).remove("dataAccess");
        var old = mapper.treeToValue(json, Graph.class);
        assertTrue(old.repositories().isEmpty());
        assertTrue(old.edges().stream().allMatch(e -> e.dataAccess() == null));
    }

    @Test void rejectsCrudLookalikesWithIncompatibleReturnTypes() throws Exception {
        var graph = analyze("""
            class Item { String name; }
            interface Items extends Repository<Item, Long> {
              String findAll(); String findById(Long id); String save(Item item);
              List<Item> findAll(Pageable pageable);
            }
            class Use { void run(Items i, Item item, Pageable page) { i.findAll(); i.findById(1L); i.save(item); i.findAll(page); } }
            """);
        for (String call : List.of("i.findAll()", "i.findById(1L)", "i.save(item)", "i.findAll(page)"))
            assertEquals("UNSUPPORTED", access(graph, call).status(), call);
    }

    @Test void rejectsConflictingEntityInheritance() throws Exception {
        var graph = analyze("""
            class Item {} class Other {}
            interface First extends Repository<Item, Long> {}
            interface Second extends Repository<Other, Long> {}
            interface Items extends First, Second {}
            """);
        assertEquals("UNSUPPORTED", graph.repositories().stream().filter(r -> r.repositoryType().equals("Items"))
            .findFirst().orElseThrow().status());
    }

    @Test void rejectsPrimitiveNullAndMeaninglessIgnoreCase() throws Exception {
        var graph = analyze("""
            class Item { int age; String name; }
            interface Items extends JpaRepository<Item, Long> {
              List<Item> findByAgeIsNull(); List<Item> findByNameIsNullIgnoreCase();
            }
            class Use { void run(Items i) { i.findByAgeIsNull(); i.findByNameIsNullIgnoreCase(); } }
            """);
        assertEquals("UNSUPPORTED", access(graph, "i.findByAgeIsNull()").status());
        assertEquals("UNSUPPORTED", access(graph, "i.findByNameIsNullIgnoreCase()").status());
    }

    @Test void excludesTransientPropertiesAndIncompatibleParameterTypes() throws Exception {
        var graph = analyze("""
            class Item {
              @jakarta.persistence.Transient String temporary;
              public String getTemporary() { return temporary; }
              String name;
            }
            interface Items extends JpaRepository<Item, Long> {
              List<Item> findByTemporary(String value);
              List<Item> findByName(int value);
            }
            class Use { void run(Items i) { i.findByTemporary("a"); i.findByName(1); } }
            """);
        assertTrue(access(graph, "i.findByTemporary(\"a\")").diagnostics().contains("PROPERTY_NOT_VERIFIED"));
        assertTrue(access(graph, "i.findByName(1)").diagnostics().contains("QUERY_PARAMETER_TYPE_UNSUPPORTED"));
    }
}
