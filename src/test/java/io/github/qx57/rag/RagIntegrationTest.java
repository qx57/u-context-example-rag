package io.github.qx57.rag;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RagIntegrationTest {
    private static final String TEST_TOKEN = "local-test-token";
    private static final OllamaStub OLLAMA = new OllamaStub();

    @Container
    private static final PostgreSQLContainer DATABASE = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:0.8.1-pg17").asCompatibleSubstituteFor("postgres"));

    @Autowired private JdbcTemplate jdbc;
    @Autowired private DocumentStore store;
    @Autowired private KnowledgeBase knowledgeBase;
    @Autowired private JsonMapper json;
    @LocalServerPort private int port;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", DATABASE::getJdbcUrl);
        properties.add("spring.datasource.username", DATABASE::getUsername);
        properties.add("spring.datasource.password", DATABASE::getPassword);
        properties.add("rag.mcp.token", () -> TEST_TOKEN);
        properties.add("rag.embeddings.url", OLLAMA::url);
        properties.add("rag.embeddings.model", () -> "bge-m3:latest");
    }

    @BeforeEach
    void reset() {
        jdbc.update("DELETE FROM documents");
    }

    @AfterAll
    static void stopStub() {
        OLLAMA.close();
    }

    @Test
    void rejectsUnauthorizedRequestsBeforeMcpNegotiation() throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        URI endpoint = URI.create(baseUrl() + "/mcp");

        var anonymous = http.send(HttpRequest.newBuilder(endpoint).GET().build(),
                HttpResponse.BodyHandlers.discarding());
        assertThat(anonymous.statusCode()).isEqualTo(401);
        assertThat(anonymous.headers().firstValue("WWW-Authenticate")).contains("Bearer realm=\"rag\"");

        var wrongToken = http.send(HttpRequest.newBuilder(endpoint).header("Authorization", "Bearer wrong").GET().build(),
                HttpResponse.BodyHandlers.discarding());
        assertThat(wrongToken.statusCode()).isEqualTo(401);

        var untrustedOrigin = http.send(HttpRequest.newBuilder(endpoint).header("Authorization", "Bearer " + TEST_TOKEN)
                .header("Origin", "https://outside.example").GET().build(), HttpResponse.BodyHandlers.discarding());
        assertThat(untrustedOrigin.statusCode()).isEqualTo(403);
    }

    @Test
    void exposesToolsAndCompletesDocumentLifecycleOverStreamableHttp() {
        try (McpSyncClient client = connect()) {
            assertThat(client.getServerInfo().name()).isEqualTo("rest-api-testing-rag");
            var tools = client.listTools().tools();
            assertThat(tools).extracting(Tool::name).containsExactlyInAnyOrder(
                    "create_document", "get_document", "update_document", "delete_document", "search_documents");
            Tool search = tools.stream().filter(tool -> tool.name().equals("search_documents")).findFirst().orElseThrow();
            assertThat(search.inputSchema()).containsEntry("required", List.of("query"));
            assertThat(search.annotations().readOnlyHint()).isTrue();

            String id = UUID.randomUUID().toString();
            Map<String, Object> original = Map.of("id", id, "title", "Invoice",
                    "markdown", "## Success\nFetch an invoice by number.",
                    "source", "docs/invoices.md", "httpMethod", "get", "apiPath", "/api/invoices/{id}",
                    "tags", List.of("BILLING", "smoke"));
            JsonNode created = call(client, "create_document", original);
            assertThat(created.path("id").asString()).isEqualTo(id);
            assertThat(created.path("version").asLong()).isEqualTo(1);
            assertThat(created.path("updatedAt").asString()).contains("T");
            assertThat(call(client, "create_document", original)).isEqualTo(created);
            assertThat(call(client, "get_document", Map.of("id", id))).isEqualTo(created);

            call(client, "create_document", Map.of("title", "Shipment", "markdown", "Shipment tracking.",
                    "source", "docs/shipments.md", "httpMethod", "POST", "apiPath", "/api/shipments",
                    "tags", List.of("smoke")));

            JsonNode match = call(client, "search_documents", Map.of("query", "Проверить GET /api/invoices/{id}",
                    "httpMethod", "get", "apiPath", "/api/invoices/{id}", "tags", List.of("BILLING", "smoke"),
                    "limit", 5)).path("hits");
            assertThat(match).hasSize(1);
            assertThat(match.get(0).path("exactPath").asBoolean()).isTrue();
            assertThat(match.get(0).path("section").asString()).isEqualTo("Success");
            assertThat(match.get(0).path("source").asString()).isEqualTo("docs/invoices.md");
            assertThat(call(client, "search_documents", Map.of("query", "Как посмотреть счёт?", "limit", 1))
                    .path("hits").get(0).path("documentId").asString()).isEqualTo(id);
            assertThat(call(client, "search_documents", Map.of("query", "invoice", "tags", List.of("missing")))
                    .path("hits")).isEmpty();

            JsonNode updated = call(client, "update_document", Map.of("id", id, "version", 1, "title", "Refund",
                    "markdown", "## Updated\nVerify refund eligibility.", "source", "docs/refunds.md"));
            assertThat(updated.path("version").asLong()).isEqualTo(2);
            assertThat(updated.has("apiPath")).isFalse();
            assertThat(jdbc.queryForList("SELECT section FROM document_chunks WHERE document_id = ?", String.class,
                    UUID.fromString(id))).containsExactly("Updated");
            assertThat(call(client, "search_documents", Map.of("query", "refund", "limit", 1))
                    .path("hits").get(0).path("section").asString()).isEqualTo("Updated");
            error(client, "delete_document", Map.of("id", id, "version", 1), "version_conflict");

            assertThat(call(client, "delete_document", Map.of("id", id, "version", 2)).path("deleted").asBoolean())
                    .isTrue();
            error(client, "get_document", Map.of("id", id), "not_found");
            assertThat(call(client, "search_documents", Map.of("query", "refund")).path("hits"))
                    .noneSatisfy(hit -> assertThat(hit.path("documentId").asString()).isEqualTo(id));
        }
    }

    @Test
    void invalidInputAndEmbeddingFailuresLeaveIndexAndVersionsUnchanged() {
        try (McpSyncClient client = connect()) {
            error(client, "get_document", Map.of("id", "1-2-3-4-5"), "invalid_input");
            error(client, "search_documents", Map.of("query", "refund", "limit", 21), "invalid_input");
            error(client, "create_document", Map.of("title", "Broken", "markdown", "fixture-bad-dimensions",
                    "source", "fake.md"), "embedding_unavailable");
            error(client, "create_document", Map.of("title", "Too many headings",
                    "markdown", "## Heading\nExample text.\n".repeat(257), "source", "fake.md"), "invalid_input");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM documents", Integer.class)).isZero();

            JsonNode original = call(client, "create_document", Map.of("title", "Invoice", "markdown",
                    "## Original\nInvoice payment.", "source", "docs/original.md"));
            String id = original.path("id").asString();
            error(client, "update_document", Map.of("id", id, "version", 1, "title", "Refund", "markdown",
                    "## New\nfixture-embedding-error", "source", "docs/new.md"), "embedding_unavailable");
            assertThat(call(client, "get_document", Map.of("id", id))).isEqualTo(original);
            assertThat(call(client, "search_documents", Map.of("query", "invoice")).path("hits").get(0)
                    .path("section").asString()).isEqualTo("Original");
        }
    }

    @Test
    void rollsBackReplacedDocumentAndDeletedChunksWhenAnInsertFails() {
        Document original = knowledgeBase.create(null, new Document.Content("Title", "## Original\nInvoice",
                "original.md", null, null, List.of()));
        Document.Content replacement = new Document.Content("Updated", "## New\nRefund",
                "updated.md", null, null, List.of());
        float[] validVector = new float[Embeddings.DIMENSIONS];
        validVector[0] = 1;
        var valid = new DocumentStore.IndexedChunk("New", "Refund", "refund", validVector);
        var invalid = new DocumentStore.IndexedChunk("Broken", "Refund", "refund", new float[]{1});

        assertThatThrownBy(() -> store.update(original.id(), 1, replacement, "bge-m3:latest", List.of(valid, invalid)))
                .isInstanceOf(DataAccessException.class);
        assertThat(store.get(original.id())).isEqualTo(original);
        assertThat(jdbc.queryForList("SELECT section FROM document_chunks WHERE document_id = ?", String.class,
                original.id())).containsExactly("Original");
    }

    @Test
    void concurrentUpdatesUsingTheSameVersionHaveOnlyOneWinner() throws Exception {
        var initial = new Document.Content("Initial", "Invoice", "original.md", null, null, null);
        Document created = knowledgeBase.create(null, initial);
        var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(competingUpdate(created.id(), "First", barrier));
            var second = executor.submit(competingUpdate(created.id(), "Second", barrier));
            List<String> outcomes = List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
            assertThat(outcomes).contains("version_conflict");
            Document current = store.get(created.id());
            assertThat(current.version()).isEqualTo(2);
            assertThat(outcomes).contains(current.title());
            assertThat(jdbc.queryForList("SELECT section FROM document_chunks WHERE document_id = ?", String.class,
                    created.id())).containsExactly(current.title());
        }
    }

    @Test
    void oldModelRemainsSearchableByExactPathWithoutMixingSemanticVectors() {
        var original = new Document.Content("Webhook", "Archive acknowledgement.", "archive.md", "GET",
                "/v1/hooks/archive", List.of());
        Document current = knowledgeBase.create(null, original);
        var old = new Document.Content("Webhook validation", "Challenge handshake.", "handshake.md", "GET",
                "/v1/hooks", List.of());
        float[] vector = new float[Embeddings.DIMENSIONS];
        vector[0] = 1;
        var chunk = new DocumentStore.IndexedChunk(old.title(), old.markdown(), "Challenge handshake.", vector);
        Document saved = store.create(UUID.randomUUID(), old, "old-model", List.of(chunk));

        var exact = new Search.Query("Check GET /v1/hooks.", null, null, null, 5);
        assertThat(knowledgeBase.search(exact)).hasSize(2);
        assertThat(knowledgeBase.search(exact).getFirst().documentId()).isEqualTo(saved.id());
        assertThat(knowledgeBase.search(exact).getFirst().exactPath()).isTrue();
        assertThat(knowledgeBase.search(exact).get(1).exactPath()).isFalse();

        var semantic = new Search.Query("invoice", null, null, null, 5);
        assertThat(knowledgeBase.search(semantic)).extracting(Search.Hit::documentId).containsExactly(current.id());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RAG_TEST_OLLAMA_URL", matches = ".+")
    void ranksALexicallyDifferentRussianQueryWithRealOllamaEmbeddings() {
        String model = System.getenv().getOrDefault("RAG_TEST_OLLAMA_MODEL", "bge-m3:latest");
        var embeddings = new OllamaEmbeddings(new OllamaEmbeddings.Settings(System.getenv("RAG_TEST_OLLAMA_URL"), model));
        var real = new KnowledgeBase(new MarkdownChunker(), embeddings, store);
        Document invoice = real.create(null, new Document.Content("Customer billing invoice", """
                ## Invoice retrieval
                Fetch a billing invoice by customer identifier. Verify the unpaid balance and payment deadline.
                """, "invoices.md", "GET", "/v1/accounts/{id}/invoice", List.of("billing")));
        Document shipment = real.create(null, new Document.Content("Parcel delivery status", """
                ## Tracking
                Use the shipment tracking number to confirm that the package was delivered to the recipient.
                """, "shipments.md", "GET", "/v1/shipments/{id}", List.of("shipping")));
        real.create(null, new Document.Content("User session expiration", """
                ## Token renewal
                Reject expired authentication credentials and issue a fresh access token after login.
                """, "sessions.md", "POST", "/v1/sessions", List.of("access")));

        var semantic = new Search.Query("Как получить счёт на оплату и проверить срок платежа?", null, null, null, 1);
        var exact = new Search.Query("GET /v1/shipments/{id}", null, null, null, 1);
        Search.Hit semanticHit = real.search(semantic).getFirst();
        Search.Hit exactHit = real.search(exact).getFirst();
        assertThat(semanticHit.documentId()).isEqualTo(invoice.id());
        assertThat(semanticHit.exactPath()).isFalse();
        assertThat(exactHit.documentId()).isEqualTo(shipment.id());
        assertThat(exactHit.exactPath()).isTrue();
    }

    private Callable<String> competingUpdate(UUID id, String title, CyclicBarrier barrier) {
        return () -> {
            var change = new Document.Content(title, "Invoice updated", "update.md", null, null, null);
            barrier.await(10, TimeUnit.SECONDS);
            try {
                return knowledgeBase.update(id, 1, change).title();
            } catch (RagException exception) {
                return exception.code();
            }
        };
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + port;
    }

    private McpSyncClient connect() {
        var transport = HttpClientStreamableHttpTransport.builder(baseUrl()).endpoint("/mcp")
                .requestBuilder(HttpRequest.newBuilder().header("Authorization", "Bearer " + TEST_TOKEN)).build();
        McpSyncClient client = McpClient.sync(transport).requestTimeout(Duration.ofSeconds(20)).build();
        client.initialize();
        return client;
    }

    private JsonNode call(McpSyncClient client, String tool, Map<String, Object> args) {
        var result = client.callTool(new CallToolRequest(tool, args));
        assertThat(result.isError()).as("%s result %s", tool, result.structuredContent()).isFalse();
        assertThat(result.content()).hasSize(1);
        return json.valueToTree(result.structuredContent());
    }

    private void error(McpSyncClient client, String tool, Map<String, Object> args, String code) {
        var result = client.callTool(new CallToolRequest(tool, args));
        assertThat(result.isError()).isTrue();
        assertThat(json.valueToTree(result.structuredContent()).path("code").asString()).isEqualTo(code);
    }
}
