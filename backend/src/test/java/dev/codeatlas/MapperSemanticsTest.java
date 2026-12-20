package dev.codeatlas;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.codeatlas.config.AtlasProperties;
import dev.codeatlas.model.Graph;
import dev.codeatlas.parser.JavaAnalyzer;
import dev.codeatlas.store.SnapshotStore;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class MapperSemanticsTest {
    @TempDir Path temp;
    private static final String SOURCE = """
        package demo;
        import org.apache.ibatis.annotations.Mapper;
        @Mapper interface Items { int find(long id); }
        class Use { int run(Items items) { return items.find(1L); } }
        """;
    private SnapshotStore store() {
        return new SnapshotStore(new AtlasProperties(List.of(temp.resolve("repo")), temp.resolve("data"), 100, 1024 * 1024, List.of()),
            new ObjectMapper(), new JavaAnalyzer());
    }
    private Graph analyze(String java, Map<String, String> xml) throws Exception {
        Path root = Files.createDirectories(temp.resolve("repo"));
        Files.writeString(root.resolve("Example.java"), java);
        for (var file : xml.entrySet()) Files.writeString(root.resolve(file.getKey()), file.getValue());
        return store().analyze(root.toString());
    }
    private Graph analyze(String xml) throws Exception { return analyze(SOURCE, Map.of("Items.xml", xml)); }
    private String xml(String body) { return "<mapper namespace=\"demo.Items\">" + body + "</mapper>"; }
    private Graph.MapperAccess access(Graph graph, String expression) {
        var edge = graph.edges().stream().filter(e -> e.expression().equals(expression) && e.mapperAccess() != null).findFirst();
        assertTrue(edge.isPresent(), graph.toString());
        return edge.get().mapperAccess();
    }
    private Graph.MapperAccess access(Graph graph) { return access(graph, "items.find(1L)"); }
    private void unsupported(Graph graph, String code) {
        var value = access(graph);
        assertEquals("UNSUPPORTED", value.status());
        assertNull(value.sqlText());
        assertTrue(value.diagnostics().contains(code), value.toString());
    }

    @Test void associatesAllFourOperationTagsWithoutChangingCallEvidence() throws Exception {
        var graph = analyze("""
            package demo;
            interface Items { int find(long id); int add(long id); int change(long id); int remove(long id); }
            class Use { void run(Items i) { i.find(1L); i.add(1L); i.change(1L); i.remove(1L); } }
            """, Map.of("Items.xml", xml("""
            <select id="find">SELECT id FROM item WHERE id = #{id}</select>
            <insert id="add">INSERT INTO item VALUES (#{id})</insert>
            <update id="change">UPDATE item SET flag = 1 WHERE id = #{id}</update>
            <delete id="remove">DELETE FROM item WHERE id = #{id}</delete>
            """)));
        assertEquals(List.of("READ", "WRITE", "WRITE", "DELETE"), graph.edges().stream().map(e -> e.mapperAccess().operation()).toList());
        assertEquals(4, graph.edges().size());
        for (var edge : graph.edges()) {
            assertEquals("DECLARED", edge.mapperAccess().status());
            assertEquals("JAVA_DECLARATION", edge.reasonCode());
            assertEquals("RESOLVED", edge.resolution());
            assertNotNull(edge.target());
            assertEquals(3, edge.mapperAccess().evidence().size());
        }
    }

    @Test void preservesMultilineCdataCommentsEscapesAndExactXmlRange() throws Exception {
        String statement = "<select\r\n id=\"find\" resultType=\"int\">\r\n"
            + " SELECT <![CDATA[1 < 2]]> &amp; 3 <!-- fake <select id='x'> -->\r\n</select>";
        var graph = analyze("<?xml version=\"1.0\"?>\r\n<mapper namespace=\"demo.Items\">\r\n" + statement + "\r\n</mapper>");
        var value = access(graph);
        assertEquals(statement, value.xmlText());
        assertTrue(value.sqlText().contains("1 < 2 & 3"));
        assertFalse(value.sqlText().contains("fake"));
        var evidence = value.evidence().stream().filter(e -> e.kind().equals("MAPPER_XML")).findFirst().orElseThrow();
        assertEquals(3, evidence.startLine());
        assertEquals(6, evidence.endLine());
        assertEquals(statement.replace("\r\n", "\n"), store().source(graph.snapshotId(), evidence.filePath(), 3, 6).content());
    }

    @Test void standardExternalDoctypeIsAcceptedWithoutResolvingIt() throws Exception {
        var graph = analyze("<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" \"https://mybatis.org/dtd/mybatis-3-mapper.dtd\">"
            + xml("<select id='find'>SELECT 1</select>"));
        assertEquals("SELECT 1", access(graph).sqlText());
    }

    @Test void dynamicTagsAndIncludesKeepRawXmlWithoutFlatteningToSql() throws Exception {
        for (String nested : List.of("<if test='id != null'>WHERE id = #{id}</if>", "<include refid='fields'/>",
            "<choose><when test='true'>a</when><otherwise>b</otherwise></choose>", "<foreach collection='list' item='x'>#{x}</foreach>",
            "<bind name='a' value='1'/>", "<selectKey keyProperty='id'>SELECT 2</selectKey>")) {
            var graph = analyze(xml("<select id='find'>SELECT 1 " + nested + "</select>"));
            assertEquals("UNSUPPORTED", access(graph).status());
            assertNull(access(graph).sqlText());
            assertTrue(access(graph).xmlText().contains(nested));
        }
    }

    @Test void substitutionIncludingCdataAndXmlAttributesIsNotEvaluated() throws Exception {
        unsupported(analyze(xml("<select id='find'>SELECT ${column}</select>")), "SQL_SUBSTITUTION_NOT_EVALUATED");
        unsupported(analyze(xml("<select id='find'><![CDATA[SELECT ${column}]]></select>")), "SQL_SUBSTITUTION_NOT_EVALUATED");
        unsupported(analyze(xml("<select id='find' resultType='${type}'>SELECT 1</select>")), "XML_SUBSTITUTION_NOT_EVALUATED");
    }

    @Test void duplicateIdsAndDatabaseVariantsDoNotChooseAWinner() throws Exception {
        unsupported(analyze(xml("<select id='find'>SELECT 1</select><select id='find' databaseId='pg'>SELECT 2</select>")), "MAPPER_DUPLICATE_STATEMENT");
        var graph = analyze(SOURCE, Map.of("Items.xml", xml("<select id='find'>SELECT 1</select>"),
            "Other.xml", xml("<select id='find'>SELECT 2</select>")));
        unsupported(graph, "MAPPER_DUPLICATE_STATEMENT");
        assertEquals(2, access(graph).evidence().stream().filter(e -> e.kind().equals("MAPPER_XML")).count());
        assertTrue(graph.diagnostics().stream().anyMatch(s -> s.startsWith("MAPPER_DUPLICATE_STATEMENT")));
    }

    @Test void databaseLanguageCallableAndDataAffectingSelectAreExplicitlyUnsupported() throws Exception {
        for (var entry : Map.of("databaseId='pg'", "DATABASE_ID_NOT_EVALUATED", "lang='Custom'", "CUSTOM_LANGUAGE_NOT_EVALUATED",
            "statementType='CALLABLE'", "STATEMENT_TYPE_NOT_EVALUATED", "affectData='true'", "AFFECT_DATA_NOT_EVALUATED").entrySet())
            unsupported(analyze(xml("<select id='find' " + entry.getKey() + ">SELECT 1</select>")), entry.getValue());
    }

    @Test void missingStatementAndWrongNamespaceHaveNoInventedSql() throws Exception {
        unsupported(analyze(xml("<select id='other'>SELECT 1</select>")), "MAPPER_STATEMENT_MISSING");
        unsupported(analyze("<mapper namespace='other.Items'><select id='find'>SELECT 1</select></mapper>"), "MAPPER_STATEMENT_MISSING");
        unsupported(analyze(SOURCE, Map.of()), "MAPPER_STATEMENT_MISSING");
    }

    @Test void overloadedNamesAreUnsupportedEvenWhenJavaResolvesTheCall() throws Exception {
        var graph = analyze(SOURCE.replace("int find(long id);", "int find(long id); int find(String name);"),
            Map.of("Items.xml", xml("<select id='find'>SELECT 1</select>")));
        unsupported(graph, "MAPPER_METHOD_NOT_UNIQUE");
        assertEquals("RESOLVED", graph.edges().getFirst().resolution());
    }

    @Test void inheritedNamespacesAreNotGuessed() throws Exception {
        var graph = analyze("""
            package demo;
            interface Base { int find(long id); }
            interface Items extends Base {}
            class Use { int run(Items items) { return items.find(1L); } }
            """, Map.of("Items.xml", xml("<select id='find'>SELECT 1</select>")));
        unsupported(graph, "MAPPER_INHERITANCE_UNSUPPORTED");
    }

    @Test void customMethodsAndAnnotationSqlAreNotInterpretedAsXmlExecution() throws Exception {
        var graph = analyze(SOURCE.replace("int find(long id);", "default int find(long id) { return 1; }"),
            Map.of("Items.xml", xml("<select id='find'>SELECT 1</select>")));
        unsupported(graph, "MAPPER_CUSTOM_METHOD");
        graph = analyze(SOURCE.replace("int find(long id);", "@org.apache.ibatis.annotations.Select(\"SELECT 2\") int find(long id);"),
            Map.of("Items.xml", xml("<select id='find'>SELECT 1</select>")));
        unsupported(graph, "MAPPER_METHOD_ANNOTATION_UNSUPPORTED");
    }

    @Test void concreteReceiversAndUnrelatedMapperShortNamesAreIgnored() throws Exception {
        var graph = analyze("""
            package demo;
            @interface Mapper {}
            @Mapper interface Items { int find(long id); }
            class Concrete implements Items { public int find(long id) { return 1; } }
            class Use { void run(Items items, Concrete concrete) { items.find(1L); concrete.find(1L); } }
            """, Map.of());
        assertTrue(graph.edges().stream().allMatch(e -> e.mapperAccess() == null));
    }

    @Test void invalidXmlDoesNotCrashAnalysisOrLeavePartialDeclarations() throws Exception {
        var graph = analyze(xml("<select id='find'>SELECT 1</select><select>broken"));
        unsupported(graph, "MAPPER_XML_INDEX_INCOMPLETE");
        assertTrue(graph.diagnostics().stream().anyMatch(s -> s.startsWith("MAPPER_XML_REJECTED")));
        assertFalse(graph.nodes().isEmpty());
        graph = analyze(xml("<select id='find'/><select id='find'>SELECT 1</select>"));
        unsupported(graph, "MAPPER_DUPLICATE_STATEMENT");
    }

    @Test void entityDeclarationsCannotReadFilesAndUnknownDtdCannotBeFetched() throws Exception {
        Path secret = temp.resolve("private.txt");
        Files.writeString(secret, "SHOULD_NOT_APPEAR");
        for (String dtd : List.of("<!DOCTYPE mapper [<!ENTITY leak SYSTEM '" + secret.toUri() + "'>]>",
            "<!DOCTYPE mapper SYSTEM 'http://127.0.0.1:1/blocked.dtd'>", "<!DOCTYPE mapper [<!ENTITY x 'expanded'>]>")) {
            var graph = analyze(dtd + xml("<select id='find'>SELECT &leak;</select>"));
            unsupported(graph, "MAPPER_XML_INDEX_INCOMPLETE");
            assertFalse(new ObjectMapper().writeValueAsString(graph.view()).contains("SHOULD_NOT_APPEAR"));
        }
    }

    @Test void excessiveDepthAndNamespacedXmlAreRejected() throws Exception {
        unsupported(analyze(xml("<select id='find'>" + "<if>".repeat(130) + "SELECT 1" + "</if>".repeat(130) + "</select>")), "MAPPER_XML_INDEX_INCOMPLETE");
        unsupported(analyze("<mapper xmlns='urn:custom' namespace='demo.Items'><select id='find'>SELECT 1</select></mapper>"), "MAPPER_XML_INDEX_INCOMPLETE");
    }

    @Test void evidenceSurvivesOriginalFileRemovalAndOldJsonHasNoMapperData() throws Exception {
        var graph = analyze(xml("<select id='find'>SELECT 1</select>"));
        Files.delete(temp.resolve("repo/Items.xml"));
        assertEquals(graph, store().get(graph.snapshotId()));
        for (var ev : access(graph).evidence())
            assertFalse(store().source(graph.snapshotId(), ev.filePath(), ev.startLine(), ev.endLine()).content().isBlank());
        var mapper = new ObjectMapper();
        var json = mapper.valueToTree(graph);
        for (var edge : json.path("edges")) ((ObjectNode) edge).remove("mapperAccess");
        var old = mapper.treeToValue(json, Graph.class);
        assertTrue(old.edges().stream().allMatch(e -> e.mapperAccess() == null));
    }

    @Test void longStatementsHaveBoundedPreviewsAndEvidenceRanges() throws Exception {
        var graph = analyze(xml("<select id='find'>SELECT 1 " + " ".repeat(66000) + "</select>"));
        unsupported(graph, "XML_STATEMENT_PREVIEW_TRUNCATED");
        assertEquals(65536, access(graph).xmlText().length());
        graph = analyze(xml("<select id='find'>SELECT\n" + "\n".repeat(510) + "1</select>"));
        var value = access(graph);
        assertTrue(value.diagnostics().contains("XML_EVIDENCE_RANGE_TRUNCATED"));
        var ev = value.evidence().stream().filter(e -> e.kind().equals("MAPPER_XML")).findFirst().orElseThrow();
        assertEquals(499, ev.endLine() - ev.startLine());
        assertFalse(store().source(graph.snapshotId(), ev.filePath(), ev.startLine(), ev.endLine()).content().isBlank());
    }

    @Test void incompleteOtherMapperFileBlocksOtherwiseMatchingDeclarations() throws Exception {
        var graph = analyze(SOURCE, Map.of("Items.xml", xml("<select id='find'>SELECT 1</select>"),
            "Broken.xml", "<mapper namespace='demo.Other'><select>"));
        unsupported(graph, "MAPPER_XML_INDEX_INCOMPLETE");
    }

    @Test void xmlEmptyStatementsAndInvalidIdsDoNotProduceExecutableText() throws Exception {
        unsupported(analyze(xml("<select id='find'/>")), "EMPTY_SQL");
        unsupported(analyze(xml("<select id='demo.Items.find'>SELECT 1</select>")), "MAPPER_XML_INDEX_INCOMPLETE");
    }
}
