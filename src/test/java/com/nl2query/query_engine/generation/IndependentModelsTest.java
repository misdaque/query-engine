package com.nl2query.query_engine.generation;

import static org.assertj.core.api.Assertions.*;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.config.QueryEngineProperties.*;
import com.nl2query.query_engine.execution.*;
import com.nl2query.query_engine.model.*;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;
import com.nl2query.query_engine.usage.TokenUsageCollector;
import com.nl2query.query_engine.usage.TokenUsageSummary.*;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Exercise Spring binding, role isolation and wire contracts with local HTTP fixtures. */
@SpringBootTest(properties = {
        "nl2sql.embedding.provider=OLLAMA", "nl2sql.embedding.model=vector-model",
        "nl2sql.embedding.key=vector-only", "nl2sql.embedding.dimensions=2",
        "nl2sql.embedding.send-dimensions=false", "nl2sql.embedding.question-prefix=search/",
        "nl2sql.embedding.document-prefix=document/",
        "nl2sql.generation.profile=SQLCODER", "nl2sql.generation.model=custom-sql",
        "nl2sql.generation.key=sql-only", "nl2sql.generation.max-tokens=345",
        "nl2sql.explanation.mode=SEPARATE_MODEL", "nl2sql.explanation.generator.key=why-only",
        "nl2sql.explanation.generator.model=custom-why"
})
class IndependentModelsTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Map<String, JsonNode> bodies = new ConcurrentHashMap<>();
    private static final Map<String, String> credentials = new ConcurrentHashMap<>();
    private static HttpServer server;
    private static String url;
    @Autowired EmbeddingService embeddings;
    @Autowired SqlGenerator generator;
    @Autowired RationaleProvider rationales;
    @Autowired ModelConfiguration clients;
    @Autowired QueryEngineProperties settings;

    @DynamicPropertySource
    static void endpoints(DynamicPropertyRegistry registry) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            bodies.put(path, JSON.readTree(exchange.getRequestBody()));
            credentials.put(path, String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            Object response = switch (path) {
                case "/vectors/api/embed" -> Map.of("embeddings", List.of(List.of(0, 1)), "prompt_eval_count", 8);
                case "/sql/completions" -> Map.of("usage", Map.of("prompt_tokens", 101, "completion_tokens", 14),
                        "choices", List.of(Map.of("finish_reason", "stop",
                        "text", "SELECT name FROM sales.customer WHERE city = 'Bangalore'")));
                case "/why/chat/completions" -> Map.of("usage", Map.of("total_tokens", 39),
                        "choices", List.of(Map.of("finish_reason", "stop",
                        "message", Map.of("content", JSON.writeValueAsString(Map.of("approach", "FILTER",
                                "why", "The city determines which customers qualify."))))));
                case "/native/api/chat" -> Map.of("done", true, "done_reason", "stop",
                        "message", Map.of("content", "{}"));
                case "/native/api/generate" -> Map.of("done", true, "done_reason", "stop", "response", "SELECT");
                case "/generic/chat/completions" -> Map.of("choices", List.of(Map.of("finish_reason", "stop",
                        "message", Map.of("content", "SELECT"))));
                default -> Map.of("done", true, "done_reason", "length", "response", "partial",
                        "prompt_eval_count", 30, "eval_count", 12);
            };
            var bytes = JSON.writeValueAsBytes(response);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort();
        registry.add("nl2sql.embedding.url", () -> url + "/vectors");
        registry.add("nl2sql.generation.url", () -> url + "/sql");
        registry.add("nl2sql.explanation.generator.url", () -> url + "/why");
    }

    @AfterAll
    static void shutdown() {
        server.stop(0);
    }

    @Test
    void usesIndependentCredentialsAndParsesResponsesByProfile() {
        String question = "List customers in Bengaluru";
        var usage = new TokenUsageCollector();
        assertThat(embeddings.lookup(question, usage.recorder(Operation.QUESTION_EMBEDDING)).vector())
                .isEqualTo("[0.0, 1.0]");
        var vector = bodies.get("/vectors/api/embed");
        assertThat(vector.path("model").asString()).isEqualTo("vector-model");
        assertThat(vector.has("dimensions")).isFalse();
        assertThat(vector.path("input").get(0).asString()).isEqualTo("search/" + question);
        embeddings.batch(List.of("customer"));
        assertThat(bodies.get("/vectors/api/embed").path("input").get(0).asString()).isEqualTo("document/customer");

        var access = new Access(null, Map.of("sales.customer", Map.of("name", "text", "city", "text")),
                List.of(), Map.of());
        var candidate = generator.generate(question, new Context(access, List.of(), List.of()), null, Set.of(),
                usage.recorder(Operation.SQL_GENERATION));
        var sql = bodies.get("/sql/completions");
        assertThat(sql.path("model").asString()).isEqualTo("custom-sql");
        assertThat(sql.path("max_tokens").asInt()).isEqualTo(345);
        assertThat(sql.path("stop").toString()).contains("[/SQL]");
        assertThat(sql.has("response_format") || sql.has("messages")).isFalse();
        assertThat(sql.path("prompt").asString()).contains("CREATE TABLE sales.customer").endsWith("[SQL]");
        assertThat(candidate.query().values()).containsEntry("city", "Bangalore");
        var validated = new SqlValidator().validate(candidate.query(), access);
        var why = rationales.rationale(question, candidate.query(), candidate.rationale(),
                usage.recorder(Operation.QUERY_EXPLANATION));
        var summary = usage.snapshot();
        assertThat(summary.totalTokens()).isEqualTo(162);
        assertThat(summary.totalInputTokens()).isNull();
        assertThat(summary.generation()).isEqualTo(new Stage(1, 101L, 14L, 115L));
        assertThat(summary.calls()).extracting(Call::model).containsExactly("vector-model", "custom-sql", "custom-why");
        assertThat(QueryExplanationService.explain(validated, why, false, 1).rationale())
                .isEqualTo("The city determines which customers qualify.");
        var explanation = bodies.get("/why/chat/completions");
        assertThat(explanation.path("model").asString()).isEqualTo("custom-why");
        assertThat(explanation.toString()).contains(":city", question).doesNotContain("Bangalore");
        assertThat(credentials).containsEntry("/vectors/api/embed", "Bearer vector-only")
                .containsEntry("/sql/completions", "Bearer sql-only")
                .containsEntry("/why/chat/completions", "Bearer why-only");
    }

    @Test
    void omitsForcedJsonForPlainChatAndChecksCompletionStatus() {
        var generic = new Generation(Protocol.OPENAI_COMPATIBLE, url + "/generic", "key", "sql",
                Duration.ofSeconds(3), Profile.GENERIC_SQL, null, 100);
        assertThat(clients.textProvider(generic).generate("rules", "question")).isEqualTo("SELECT");
        assertThat(bodies.get("/generic/chat/completions").has("response_format")).isFalse();
        var nativeChat = new Generation(Protocol.OLLAMA, url + "/native", "", "any",
                Duration.ofSeconds(3), Profile.STRUCTURED_JSON, null, 100);
        var missing = new TokenUsageCollector();
        assertThat(clients.textProvider(nativeChat).generate("rules", "question", missing.recorder(Operation.SQL_GENERATION)))
                .isEqualTo("{}");
        assertThat(missing.snapshot().measurement()).isEqualTo(Measurement.UNAVAILABLE);
        assertThat(missing.snapshot().totalTokens()).isNull();
        assertThat(bodies.get("/native/api/chat").path("format").asString()).isEqualTo("json");
        var nativeSql = new Generation(Protocol.OLLAMA, url + "/native", "", "any",
                Duration.ofSeconds(3), Profile.SQLCODER, 0.1, 300);
        assertThat(clients.textProvider(nativeSql).generate("rules", "question")).isEqualTo("SELECT");
        var request = bodies.get("/native/api/generate");
        assertThat(request.path("options").path("stop").toString()).contains("[/SQL]");
        assertThat(request.path("raw").asBoolean()).isTrue();
        assertThat(request.path("options").get("num_predict").asInt()).isEqualTo(300);
        assertThat(credentials.get("/native/api/generate")).isEqualTo("null");
        var incomplete = new Generation(Protocol.OLLAMA, url + "/incomplete", "", "any",
                Duration.ofSeconds(3), Profile.SQLCODER, null, 100);
        var usage = new TokenUsageCollector();
        assertThatThrownBy(() -> clients.textProvider(incomplete).generate("rules", "question",
                usage.recorder(Operation.SQL_GENERATION)))
                .isInstanceOf(ApiException.class).hasMessageContaining("Incomplete");
        assertThat(usage.snapshot().generation()).isEqualTo(new Stage(1, 30L, 12L, 42L));
    }
}
