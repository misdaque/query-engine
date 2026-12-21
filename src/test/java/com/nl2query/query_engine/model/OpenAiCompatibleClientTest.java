package com.nl2query.query_engine.model;

import static org.assertj.core.api.Assertions.*;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.usage.TokenUsageCollector;
import com.nl2query.query_engine.usage.TokenUsageSummary.*;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/**
 * Uses a local HTTP server to check model request formatting, embedding order, and provider error
 * handling without calling an external model.
 */
class OpenAiCompatibleClientTest {
    @Test
    void explainsTimeoutWithoutIncludingTheRequest() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> exchange.getRequestBody().readAllBytes());
        server.start();
        try {
            var config = new QueryEngineProperties.Generation(QueryEngineProperties.Protocol.OPENAI_COMPATIBLE,
                    "http://127.0.0.1:" + server.getAddress().getPort(), "test-only", "mock-chat",
                    Duration.ofMillis(200), QueryEngineProperties.Profile.STRUCTURED_JSON, 0.0, 1500);
            var provider = TestProviders.clients(new JsonMapper()).textProvider(config);
            assertThatThrownBy(() -> provider.generate("rules", "private question"))
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.reasonCode).isEqualTo("PROVIDER_TIMEOUT");
                        assertThat(e.getMessage()).contains("too long").doesNotContain("private");
                    });
        } finally {
            server.stop(0);
        }
    }

    @Test
    void sendsSeparateMessagesAndRestoresEmbeddingOrder() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var json = new JsonMapper();
        var requests = new java.util.concurrent.ConcurrentLinkedQueue<String>();
        server.createContext(
                "/",
                exchange -> {
                    var input = exchange.getRequestBody().readAllBytes();
                    requests.add(new String(input, StandardCharsets.UTF_8));
                    String path = exchange.getRequestURI().getPath();
                    var response =
                            switch (path) {
                                case "/error/quota/embeddings" ->
                                        Map.of("error", Map.of("code", "insufficient_quota", "message", "private"));
                                case "/error/rate/embeddings" ->
                                        Map.of("error", Map.of("code", "rate_limit_exceeded"));
                                case "/error/project/embeddings" ->
                                        Map.of("error", Map.of("code", "project_spend_limit_exceeded"));
                                case "/embeddings" ->
                                        Map.of(
                                                "usage", Map.of("prompt_tokens", 9, "total_tokens", 9),
                                                "data",
                                                List.of(
                                                        Map.of(
                                                                "index",
                                                                1,
                                                                "embedding",
                                                                List.of(1, 0)),
                                                        Map.of(
                                                                "index",
                                                                0,
                                                                "embedding",
                                                                List.of(0, 1))));
                                case "/refused/chat/completions" -> Map.of(
                                        "usage", Map.of("prompt_tokens", 22, "completion_tokens", 2), "choices", List.of(Map.of(
                                        "finish_reason", "stop", "message", Map.of("refusal", "private text"))));
                                case "/filtered/chat/completions" -> Map.of("choices", List.of(Map.of(
                                        "finish_reason", "content_filter")));
                                case "/chat/completions" ->
                                        Map.of(
                                                "choices",
                                                List.of(
                                                        Map.of(
                                                                "finish_reason",
                                                                "stop",
                                                                "message",
                                                                Map.of("content", "{}"))));
                                default -> Map.of("error", "private upstream data");
                            };
                    byte[] bytes = json.writeValueAsBytes(response);
                    if (path.startsWith("/error/rate")) exchange.getResponseHeaders().set("Retry-After", "12");
                    exchange.sendResponseHeaders(
                            path.startsWith("/error") ? 429 : 200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                    exchange.close();
                });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            var client = TestProviders.clients(json);
            var usage = new TokenUsageCollector();
            var batch = client.embeddingProvider(settings(url)).embed(List.of("first", "second"),
                    usage.recorder(Operation.QUESTION_EMBEDDING));
            assertThat(usage.snapshot().embedding()).isEqualTo(new Stage(1, 9L, 0L, 9L));
            assertThat(batch.getFirst()).containsExactly(0f, 1f);
            assertThat(client.sqlGenerationProvider(settings(url)).generate("rules", "question")).isEqualTo("{}");
            var embedding = json.readTree(requests.remove());
            assertThat(embedding.path("dimensions").asInt()).isEqualTo(2);
            assertThat(embedding.has("temperature")).isFalse();
            var generation = json.readTree(requests.remove());
            assertThat(generation.has("logprobs")).isFalse();
            var observed = TestProviders.openAi(json).create(settings(url).generation()).observe("rules", "question");
            var output = observed.decode().get();
            assertThat(output.content()).isEqualTo("{}");
            assertThat(output.confidence().reason()).isEqualTo("LOGPROBS_NOT_RETURNED");
            assertThat(json.readTree(requests.remove()).get("logprobs").asBoolean()).isTrue();
            assertThat(generation.get("temperature").isNumber()).isTrue();
            assertThat(generation.get("temperature").asDouble()).isZero();
            var messages = generation.path("messages");
            assertThat(messages.path(0).path("content").asString()).isEqualTo("rules");
            assertThat(messages.path(1).path("content").asString()).isEqualTo("question");
            client.sqlGenerationProvider(settings(url, 0.25)).generate("rules", "question");
            assertThat(json.readTree(requests.remove()).get("temperature").asDouble()).isEqualTo(0.25);
            client.sqlGenerationProvider(settings(url, null)).generate("rules", "question");
            assertThat(json.readTree(requests.remove()).has("temperature")).isFalse();
            for (String path : List.of("/refused", "/filtered")) {
                assertThatThrownBy(() -> client.sqlGenerationProvider(settings(url + path)).generate("rules", "question",
                        usage.recorder(Operation.SQL_GENERATION)))
                        .isInstanceOfSatisfying(ApiException.class, e -> {
                            assertThat(e.code).isEqualTo("REJECTED");
                            assertThat(e.getMessage()).contains("provider").doesNotContain("private");
                        });
            }
            assertThat(usage.snapshot().calls()).extracting(c -> c.usage().totalTokens())
                    .containsExactly(9L, 24L, null);
            assertThatThrownBy(
                            () ->
                                    client.sqlGenerationProvider(settings(url + "/error"))
                                            .generate("rules", "question"))
                    .isInstanceOf(ApiException.class)
                    .hasMessageContaining("429")
                    .hasMessageNotContaining("private");
            for (var entry : Map.of("quota", "Insufficient API quota", "rate", "Retry after 12 seconds",
                    "project", "Project spend limit reached").entrySet()) {
                var limited = client.embeddingProvider(settings(url + "/error/" + entry.getKey()));
                assertThatThrownBy(() -> limited.embed(List.of("test")))
                        .isInstanceOf(ApiException.class)
                        .hasMessageContaining("Embedding")
                        .hasMessageContaining(entry.getValue())
                        .hasMessageNotContaining("private");
            }
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(doubles = {-0.1, 2.1, Double.NaN, Double.POSITIVE_INFINITY})
    void rejectsInvalidTemperature(double value) {
        assertThatIllegalArgumentException().isThrownBy(() -> settings("unused", value))
                .withMessageContaining("temperature");
    }

    private QueryEngineProperties settings(String base) {
        return settings(base, 0.0);
    }

    private QueryEngineProperties settings(String base, Double temperature) {
        return new QueryEngineProperties(
                null,
                null,
                new QueryEngineProperties.Embedding(QueryEngineProperties.Protocol.OPENAI_COMPATIBLE,
                        base, "test-only", "mock-embeddings", Duration.ofSeconds(3), "1", 2, true, "", ""),
                new QueryEngineProperties.Generation(QueryEngineProperties.Protocol.OPENAI_COMPATIBLE,
                        base, "test-only", "mock-chat", Duration.ofSeconds(3),
                        QueryEngineProperties.Profile.STRUCTURED_JSON, temperature, 1500),
                null, null, null, null, null, new QueryEngineProperties.Confidence(QueryEngineProperties.ConfidenceMode.OFF));
    }
}
