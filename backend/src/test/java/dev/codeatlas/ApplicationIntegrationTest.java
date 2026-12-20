package dev.codeatlas;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.codeatlas.config.AtlasProperties;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Starts the real servlet application using application.yml. In particular, the
 * relative allowed-roots value must bind correctly in a real web environment.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "codeatlas.data-dir=./target/integration-snapshots")
class ApplicationIntegrationTest {
    @LocalServerPort int port;
    @Autowired AtlasProperties properties;
    @Autowired ObjectMapper mapper;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Test void bindsRelativeFilesystemPathsAndServesTheWorkbench() throws Exception {
        assertEquals(Path.of("../samples").normalize(), properties.allowedRoots().getFirst());
        assertEquals(Path.of("./target/integration-snapshots").normalize(), properties.dataDir());
        assertEquals(Path.of("../dependencies").normalize(), properties.allowedDependencyRoots().getFirst());
        var home = get("/");
        assertEquals(200, home.statusCode());
        assertTrue(home.body().contains("CodeAtlas"));
        assertEquals(200, get("/app.js").statusCode());
        assertEquals(200, get("/trace-model.js").statusCode());
        assertEquals(200, get("/style.css").statusCode());
        assertEquals(200, get("/favicon.svg").statusCode());
    }

    @Test void acceptsDependencyMetadataAndReturnsStructuredErrorsOverHttp() throws Exception {
        Path work = java.nio.file.Files.createTempDirectory(Path.of("target"), "fixture-");
        Path jar = DependencyFixtures.library(work, Path.of("../dependencies/integration/fixture-library.jar"), "hello");
        JsonNode result = json(post("/api/v1/repositories/analyze", Map.of(
            "sourcePath", "../samples/dependency-demo", "dependencyPaths", java.util.List.of(jar.toString()))));
        JsonNode graph = json(get("/api/v1/repositories/" + result.path("snapshotId").asText() + "/graph"));
        assertEquals(1, graph.path("dependencies").size());
        JsonNode edge = graph.path("edges").get(0);
        assertEquals("EXTERNAL_DECLARATION", edge.path("reasonCode").asText());
        assertEquals("fixture.Library.hello()", edge.path("declaredSignature").asText());
        assertTrue(edge.path("declarationOrigin").asText().startsWith("fixture-library.jar@"));
        JsonNode trace = json(get("/api/v1/repositories/" + result.path("snapshotId").asText()
            + "/trace?symbolKey=" + encode(edge.path("source").asText()) + "&depth=1"));
        assertEquals(graph.path("dependencies"), trace.path("dependencies"));
        var failure = post("/api/v1/repositories/analyze", Map.of("sourcePath", "../samples/dependency-demo",
            "dependencyPaths", java.util.List.of("../dependencies/integration/missing.jar")));
        assertEquals(400, failure.statusCode());
        assertEquals("DEPENDENCY_NOT_FOUND", mapper.readTree(failure.body()).path("code").asText());
        assertTrue(get("/").body().contains("dependency-paths"));
    }

    @Test void submitsDurableAsyncTasksAndAllowsRetryAfterFailure() throws Exception {
        var accepted = post("/api/v1/repositories/tasks", Map.of("sourcePath", "../samples/shop", "dependencyPaths", java.util.List.of()));
        assertEquals(202, accepted.statusCode(), accepted.body());
        JsonNode submitted = mapper.readTree(accepted.body());
        String taskId = submitted.path("id").asText();
        assertTrue(taskId.matches("[a-f0-9-]{36}"));
        JsonNode terminal = awaitTask(taskId);
        assertEquals("SUCCEEDED", terminal.path("status").asText(), terminal.toString());
        assertTrue(terminal.path("snapshotId").asText().matches("[a-f0-9]{64}"));
        assertEquals("COMPLETED", terminal.path("stage").asText());
        assertEquals(200, get("/api/v1/repositories/tasks/" + taskId).statusCode());

        var failedResponse = post("/api/v1/repositories/tasks", Map.of("sourcePath", "..", "dependencyPaths", java.util.List.of()));
        assertEquals(202, failedResponse.statusCode(), failedResponse.body());
        String failedId = mapper.readTree(failedResponse.body()).path("id").asText();
        JsonNode failed = awaitTask(failedId);
        assertEquals("FAILED", failed.path("status").asText());
        assertEquals("INVALID_INPUT", failed.path("errorCode").asText());
        var retryResponse = post("/api/v1/repositories/tasks/" + failedId + "/retry", Map.of());
        assertEquals(202, retryResponse.statusCode(), retryResponse.body());
        JsonNode retry = mapper.readTree(retryResponse.body());
        assertEquals(failedId, retry.path("retryOf").asText());
        assertEquals("FAILED", awaitTask(retry.path("id").asText()).path("status").asText());
        assertTrue(json(get("/api/v1/repositories/tasks?offset=0&limit=100")).path("tasks").size() >= 3);
        assertEquals(400, get("/api/v1/repositories/tasks?limit=101").statusCode());
        assertEquals(400, get("/api/v1/repositories/tasks/not-a-uuid").statusCode());
        assertEquals(404, get("/api/v1/repositories/tasks/00000000-0000-0000-0000-000000000000").statusCode());
    }

    private JsonNode awaitTask(String id) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        JsonNode result;
        do {
            result = mapper.readTree(get("/api/v1/repositories/tasks/" + id).body());
            if (result.path("status").asText().equals("SUCCEEDED") || result.path("status").asText().equals("FAILED")) return result;
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        fail("Task did not reach a terminal state: " + result);
        return result;
    }

    @Test void indexesTracesAndReadsEvidenceOverRealHttp() throws Exception {
        JsonNode analysis = analyze();
        String prefix = "/api/v1/repositories/" + analysis.path("snapshotId").asText();
        JsonNode graph = json(get(prefix + "/graph"));
        assertEquals(10, graph.path("nodes").size()); // 4 types + 4 methods + 2 explicit constructors
        JsonNode entry = null;
        for (JsonNode node : graph.path("nodes")) if (node.path("entryPoint").asBoolean()) entry = node;
        assertNotNull(entry);
        JsonNode trace = json(get(prefix + "/trace?symbolKey=" + encode(entry.path("id").asText()) + "&depth=4"));
        assertEquals(4, trace.path("nodes").size());
        assertEquals(4, trace.path("edges").size());
        int inferred = 0;
        for (JsonNode edge : trace.path("edges")) {
            assertFalse(edge.path("reasonCode").asText().isBlank());
            assertTrue(edge.path("callColumn").asInt() >= 1);
            assertTrue(edge.path("callEndLine").asInt() >= edge.path("callLine").asInt());
            if (edge.path("resolution").asText().equals("INFERRED")) {
                inferred++;
                assertTrue(edge.path("target").asText().contains("DefaultOrderService.place"));
            }
        }
        assertEquals(1, inferred);
        JsonNode source = json(get(prefix + "/source?filePath=" + encode(entry.path("filePath").asText())
            + "&startLine=" + entry.path("startLine").asInt() + "&endLine=" + entry.path("endLine").asInt()));
        assertTrue(source.path("content").asText().contains("return orderService.place(sku, quantity);"));
        JsonNode files = json(get(prefix + "/files"));
        assertEquals(5, files.size());
        JsonNode sql = json(get(prefix + "/source?filePath=src/main/resources/StockMapper.xml&startLine=1&endLine=7"));
        assertTrue(sql.path("content").asText().contains("quantity &gt;= #{quantity}"));
        assertEquals(analysis.path("snapshotId"), analyze().path("snapshotId"));
    }

    @Test void rejectsInvalidPathsRangesAndTraceDepthOverHttp() throws Exception {
        String prefix = "/api/v1/repositories/" + analyze().path("snapshotId").asText();
        assertEquals(400, post("/api/v1/repositories/analyze", Map.of("sourcePath", "..")).statusCode());
        assertEquals(400, post("/api/v1/repositories/analyze", Map.of("sourcePath", "")).statusCode());
        assertEquals(400, get(prefix + "/source?filePath=src/main/java/demo/OrderController.java&startLine=0&endLine=1").statusCode());
        assertEquals(404, get(prefix + "/source?filePath=" + encode("../../pom.xml") + "&startLine=1&endLine=1").statusCode());
        assertEquals(400, get(prefix + "/trace?symbolKey=missing&depth=9").statusCode());
        assertEquals(404, get(prefix + "/trace?symbolKey=missing&depth=1").statusCode());
        assertEquals(400, get("/api/v1/repositories/not-a-snapshot/graph").statusCode());
        assertEquals(404, get("/api/v1/repositories/" + "0".repeat(64) + "/graph").statusCode());
    }

    @Test void exposesClassifiedDiagnosticsAndCallEvidenceThroughGraphAndTrace() throws Exception {
        JsonNode analysis = json(post("/api/v1/repositories/analyze", Map.of("sourcePath", "../samples/resolution")));
        String prefix = "/api/v1/repositories/" + analysis.path("snapshotId").asText();
        JsonNode graph = json(get(prefix + "/graph"));
        assertEquals("0.7.0", graph.path("analyzerVersion").asText());
        JsonNode entry = null;
        for (JsonNode node : graph.path("nodes")) if (node.path("entryPoint").asBoolean()) entry = node;
        assertNotNull(entry);
        JsonNode trace = json(get(prefix + "/trace?symbolKey=" + encode(entry.path("id").asText()) + "&depth=4"));
        var codes = new java.util.HashSet<String>();
        for (JsonNode edge : trace.path("edges")) {
            codes.add(edge.path("reasonCode").asText());
            assertTrue(edge.path("callColumn").asInt() > 0);
            JsonNode evidence = json(get(prefix + "/source?filePath=" + encode(edge.path("filePath").asText())
                + "&startLine=" + edge.path("callLine").asInt() + "&endLine=" + edge.path("callEndLine").asInt()));
            assertTrue(evidence.path("content").asText().contains(edge.path("expression").asText()));
        }
        assertEquals(java.util.Set.of("JAVA_DECLARATION", "SPRING_CANDIDATE", "EXTERNAL_DECLARATION",
            "SYMBOL_NOT_FOUND", "AMBIGUOUS_OVERLOAD"), codes);
        assertEquals(8, trace.path("edges").size());
        assertTrue(get("/").body().contains("reason-filter"));
        assertTrue(get("/app.js").body().contains("trace-model.js"));
    }

    private JsonNode analyze() throws Exception {
        return json(post("/api/v1/repositories/analyze", Map.of("sourcePath", "../samples/shop")));
    }

    @Test void searchesSymbolsAndTracesStaticEntryCandidatesThroughHttp() throws Exception {
        String prefix = "/api/v1/repositories/" + analyze().path("snapshotId").asText();
        var search = json(get(prefix + "/symbols?query=StockMapper.decrease&kind=METHOD"));
        assertEquals(1, search.path("total").asInt());
        var symbol = search.path("symbols").get(0);
        var result = json(get(prefix + "/callers?symbolKey=" + encode(symbol.path("id").asText()) + "&depth=4"));
        assertEquals(3, result.path("graph").path("nodes").size());
        assertEquals(2, result.path("graph").path("edges").size());
        assertFalse(result.path("truncated").asBoolean());
        assertEquals(1, result.path("entryPaths").size());
        var path = result.path("entryPaths").get(0);
        assertTrue(path.path("entry").path("id").asText().contains("OrderController.create"));
        assertEquals("INFERRED", path.path("edges").get(0).path("resolution").asText());
        assertEquals("demo.StockMapper.decrease", path.path("edges").get(1).path("mapperAccess").path("statementId").asText());
        for (var edge : path.path("edges")) {
            var source = json(get(prefix + "/source?filePath=" + encode(edge.path("filePath").asText())
                + "&startLine=" + edge.path("callLine").asInt() + "&endLine=" + edge.path("callEndLine").asInt()));
            assertTrue(source.path("content").asText().contains(edge.path("expression").asText()));
        }
        var shallow = json(get(prefix + "/callers?symbolKey=" + encode(symbol.path("id").asText()) + "&depth=1"));
        assertTrue(shallow.path("truncated").asBoolean());
        assertEquals(0, shallow.path("entryPaths").size());
        assertEquals(400, get(prefix + "/symbols?query=").statusCode());
        assertEquals(400, get(prefix + "/symbols?query=a&limit=101").statusCode());
        assertEquals(400, get(prefix + "/symbols?query=a&kind=bad").statusCode());
        assertEquals(400, get(prefix + "/callers?symbolKey=" + encode(symbol.path("id").asText()) + "&depth=9").statusCode());
        assertEquals(404, get(prefix + "/callers?symbolKey=missing").statusCode());
    }

    @Test void exposesHistoryAndStructuredCorruptionErrorsOverHttp() throws Exception {
        var id = analyze().path("snapshotId").asText();
        var page = json(get("/api/v1/repositories/snapshots?limit=100"));
        boolean found = false;
        for (var item : page.path("snapshots")) if (id.equals(item.path("snapshotId").asText())) {
            found = true; assertEquals("shop", item.path("repositoryName").asText());
            assertTrue(item.path("fileCount").asInt() > 0);
        }
        assertTrue(found);
        assertEquals(400, get("/api/v1/repositories/snapshots?offset=-1").statusCode());
        assertEquals(400, get("/api/v1/repositories/snapshots?limit=101").statusCode());
        String corruptId = "f".repeat(64);
        Path corrupt = properties.dataDir().resolve(corruptId + ".json");
        java.nio.file.Files.writeString(corrupt, "{broken", java.nio.file.StandardOpenOption.CREATE_NEW);
        try {
            var response = get("/api/v1/repositories/" + corruptId + "/graph");
            assertEquals(422, response.statusCode());
            assertEquals("SNAPSHOT_UNREADABLE", mapper.readTree(response.body()).path("code").asText());
            assertEquals(200, get("/api/v1/repositories/snapshots").statusCode());
        } finally { java.nio.file.Files.delete(corrupt); }
    }

    @Test void comparesSnapshotsOverHttpAndReportsStructuredErrors() throws Exception {
        var shop = analyze().path("snapshotId").asText();
        var same = json(get("/api/v1/repositories/compare?base=" + shop + "&target=" + shop));
        assertTrue(same.path("sameSnapshot").asBoolean());
        assertEquals(0, same.path("fileChanges").size());
        assertEquals(0, same.path("symbolChanges").size());

        var other = json(post("/api/v1/repositories/analyze", Map.of("sourcePath", "../samples/resolution")))
            .path("snapshotId").asText();
        var compared = json(get("/api/v1/repositories/compare?base=" + shop + "&target=" + other));
        assertFalse(compared.path("sameSnapshot").asBoolean());
        assertTrue(compared.path("comparable").asBoolean());
        assertEquals(shop, compared.path("base").path("snapshotId").asText());
        assertEquals(other, compared.path("target").path("snapshotId").asText());
        assertTrue(compared.path("files").path("added").asInt() > 0);
        assertTrue(compared.path("files").path("removed").asInt() > 0);
        assertTrue(compared.path("diagnostics").toString().contains("REPOSITORY_NAME_DIFFERS"));

        assertEquals(400, get("/api/v1/repositories/compare?base=not-valid&target=" + shop).statusCode());
        assertEquals(404, get("/api/v1/repositories/compare?base=" + "0".repeat(64) + "&target=" + shop).statusCode());
        assertEquals(400, get("/api/v1/repositories/compare?base=" + shop + "&target=" + shop + "&depth=9").statusCode());
        String corruptId = "e".repeat(64);
        Path corrupt = properties.dataDir().resolve(corruptId + ".json");
        java.nio.file.Files.writeString(corrupt, "{broken", java.nio.file.StandardOpenOption.CREATE_NEW);
        try {
            var response = get("/api/v1/repositories/compare?base=" + corruptId + "&target=" + shop);
            assertEquals(422, response.statusCode());
            assertEquals("SNAPSHOT_UNREADABLE", mapper.readTree(response.body()).path("code").asText());
        } finally { java.nio.file.Files.delete(corrupt); }
    }

    @Test void archivesTaskHistoryOverHttp() throws Exception {
        var keepAll = json(post("/api/v1/repositories/tasks/archive", Map.of("keepRecent", 1000)));
        assertEquals(0, keepAll.path("archivedTasks").asInt());
        assertEquals(1000, keepAll.path("keepRecent").asInt());
        var invalid = post("/api/v1/repositories/tasks/archive", Map.of("keepRecent", -1));
        assertEquals(400, invalid.statusCode(), invalid.body());
        var defaulted = post("/api/v1/repositories/tasks/archive", Map.of());
        assertEquals(200, defaulted.statusCode(), defaulted.body());
        assertEquals(100, mapper.readTree(defaulted.body()).path("keepRecent").asInt());
    }

    @Test void archivesSnapshotsOverHttp() throws Exception {
        var id = analyze().path("snapshotId").asText();
        var archived = json(post("/api/v1/repositories/snapshots/" + id + "/archive", Map.of()));
        assertEquals(id, archived.path("snapshotId").asText());
        assertTrue(archived.path("snapshotReadable").asBoolean());
        assertTrue(archived.path("archiveDirectory").asText().startsWith("archive/"));
        assertEquals(404, get("/api/v1/repositories/" + id + "/graph").statusCode());
        assertEquals(404, post("/api/v1/repositories/snapshots/" + id + "/archive", Map.of()).statusCode());
        assertEquals(404, get("/api/v1/repositories/compare?base=" + id + "&target=" + id).statusCode());
        assertEquals(400, post("/api/v1/repositories/snapshots/not-valid/archive", Map.of()).statusCode());
        String corruptId = "d".repeat(64);
        Path corrupt = properties.dataDir().resolve(corruptId + ".json");
        java.nio.file.Files.writeString(corrupt, "{broken", java.nio.file.StandardOpenOption.CREATE_NEW);
        try {
            var cleaned = json(post("/api/v1/repositories/snapshots/" + corruptId + "/archive", Map.of()));
            assertFalse(cleaned.path("snapshotReadable").asBoolean());
            assertEquals(404, get("/api/v1/repositories/" + corruptId + "/graph").statusCode());
        } finally { java.nio.file.Files.deleteIfExists(corrupt); }
        // Re-analyzing the same source recreates the snapshot for later tests sharing this data directory.
        assertEquals(id, analyze().path("snapshotId").asText());
    }

    @Test void tracesShopMapperToItsXmlDeclarationOverHttp() throws Exception {
        String prefix = "/api/v1/repositories/" + analyze().path("snapshotId").asText();
        JsonNode graph = json(get(prefix + "/graph"));
        JsonNode entry = null;
        for (var node : graph.path("nodes")) if (node.path("entryPoint").asBoolean()) entry = node;
        assertNotNull(entry);
        var trace = json(get(prefix + "/trace?symbolKey=" + encode(entry.path("id").asText()) + "&depth=4"));
        JsonNode mapped = null;
        int count = 0;
        for (var edge : trace.path("edges")) if (!edge.path("mapperAccess").isNull() && !edge.path("mapperAccess").isMissingNode()) {
            mapped = edge; count++;
        }
        assertEquals(1, count);
        assertEquals("JAVA_DECLARATION", mapped.path("reasonCode").asText());
        assertEquals("DECLARED", mapped.path("mapperAccess").path("status").asText());
        assertTrue(mapped.path("mapperAccess").path("sqlText").asText().contains("quantity >= #{quantity}"));
        assertEquals(4, trace.path("edges").size());
        for (var ev : mapped.path("mapperAccess").path("evidence")) {
            var source = json(get(prefix + "/source?filePath=" + encode(ev.path("filePath").asText())
                + "&startLine=" + ev.path("startLine").asInt() + "&endLine=" + ev.path("endLine").asInt()));
            assertFalse(source.path("content").asText().isBlank());
            if (ev.path("kind").asText().equals("MAPPER_XML")) {
                assertEquals(3, ev.path("startLine").asInt());
                assertEquals(6, ev.path("endLine").asInt());
                assertTrue(source.path("content").asText().contains("quantity &gt;="));
            }
        }
    }

    @Test void servesRepositorySemanticsAndSnapshotEvidenceThroughHttp() throws Exception {
        Path work = java.nio.file.Files.createTempDirectory(Path.of("target"), "repository-fixture-");
        var fixture = new RepositorySemanticsTest();
        fixture.temp = work;
        fixture.dependencies();
        Path dependency = Path.of("../dependencies/integration/repository-api.jar");
        java.nio.file.Files.copy(fixture.jar, dependency, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        JsonNode analysis = json(post("/api/v1/repositories/analyze", Map.of("sourcePath", "../samples/repository-demo",
            "dependencyPaths", java.util.List.of(dependency.toString()))));
        String prefix = "/api/v1/repositories/" + analysis.path("snapshotId").asText();
        JsonNode graph = json(get(prefix + "/graph"));
        assertEquals(2, graph.path("repositories").size());
        JsonNode derived = null;
        for (var edge : graph.path("edges"))
            if (edge.path("dataAccess").path("kind").asText().equals("DERIVED_QUERY")) derived = edge;
        assertNotNull(derived, graph.toString());
        assertEquals("demo.Customer", derived.path("dataAccess").path("entityType").asText());
        for (var evidence : derived.path("dataAccess").path("evidence")) {
            var content = json(get(prefix + "/source?filePath=" + encode(evidence.path("filePath").asText())
                + "&startLine=" + evidence.path("startLine").asInt() + "&endLine=" + evidence.path("endLine").asInt()));
            assertFalse(content.path("content").asText().isBlank());
        }
        JsonNode trace = json(get(prefix + "/trace?symbolKey=" + encode(derived.path("source").asText()) + "&depth=4"));
        assertTrue(trace.path("repositories").size() >= 1);
        assertTrue(trace.toString().contains("DECLARED_QUERY"));
        assertTrue(trace.toString().contains("UNSUPPORTED_QUERY_GRAMMAR"));
    }
    private JsonNode json(HttpResponse<String> response) throws Exception {
        assertEquals(200, response.statusCode(), response.body());
        return mapper.readTree(response.body());
    }
    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(30)).GET().build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
    private HttpResponse<String> post(String path, Object body) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
    private URI uri(String path) { return URI.create("http://127.0.0.1:" + port + path); }
    private String encode(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }
}
