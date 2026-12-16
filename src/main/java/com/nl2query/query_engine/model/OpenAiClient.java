package com.nl2query.query_engine.model;

import com.nl2query.query_engine.common.Problem;
import com.nl2query.query_engine.config.Settings;

import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.*;
import java.util.*;

/**
 * Calls an OpenAI-compatible HTTP server for embeddings and SQL generation. It restores batch
 * embedding order, sends separate system and user messages, and translates provider failures into
 * application errors.
 */
@Component
public class OpenAiClient implements EmbeddingProvider, SqlGenerationProvider {
    private final Settings.Provider provider;
    private final HttpClient client;
    private final JsonMapper json;

    public OpenAiClient(Settings settings, JsonMapper json) {
        provider = settings.provider();
        this.json = json;
        client = HttpClient.newBuilder().connectTimeout(provider.timeout()).build();
    }

    private JsonNode post(String path, Object body) {
        if (!provider.configured())
            throw Problem.unavailable("Model configuration (check OPENAI_API_KEY)");
        try {
            var request =
                    HttpRequest.newBuilder(URI.create(provider.url() + path))
                            .header("Authorization", "Bearer " + provider.key())
                            .header("Content-Type", "application/json")
                            .timeout(provider.timeout())
                            .POST(
                                    HttpRequest.BodyPublishers.ofString(
                                            json.writeValueAsString(body)))
                            .build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 429) throw limitError(path, response);
            if (response.statusCode() != 200)
                throw Problem.unavailable("Model provider (HTTP " + response.statusCode() + ")");
            return json.readTree(response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw Problem.unavailable("Model provider");
        } catch (Problem p) {
            throw p;
        } catch (Exception e) {
            throw Problem.unavailable("Model provider");
        }
    }

    // Only expose known error categories. Upstream messages can contain request details.
    private Problem limitError(String path, HttpResponse<String> response) {
        String operation = path.equals("/embeddings") ? "Embedding" : "SQL generation";
        String prefix = operation + " provider (HTTP 429). ";
        String code = "";
        String type = "";
        try {
            var error = json.readTree(response.body()).path("error");
            code = error.path("code").asString("");
            type = error.path("type").asString("");
        } catch (tools.jackson.core.JacksonException ignored) {
            // A gateway can return a non-JSON response.
        }
        String reason = switch (code) {
            case "credit_balance_exhausted" -> "API credits exhausted. Check API billing.";
            case "organization_spend_limit_exceeded" -> "Organization spend limit reached.";
            case "project_spend_limit_exceeded" -> "Project spend limit reached.";
            case "api_key_spend_limit_exceeded" -> "API key spend limit reached.";
            case "organization_usage_limit_exceeded" -> "Organization usage limit reached.";
            case "insufficient_quota" -> "Insufficient API quota. Check billing and usage limits.";
            default -> null;
        };
        if (reason != null) return new Problem(503, "PROVIDER_QUOTA", prefix + reason);
        if (type.equals("insufficient_quota")) {
            return new Problem(503, "PROVIDER_QUOTA", prefix + "Insufficient API quota. Check API billing.");
        }
        if (code.equals("rate_limit_exceeded") || code.equals("slow_down") || type.equals("rate_limit_error")) {
            String retry = response.headers().firstValue("Retry-After")
                    .filter(seconds -> seconds.matches("[0-9]{1,8}"))
                    .map(seconds -> "Retry after " + seconds + " seconds.")
                    .orElse("Wait before retrying.");
            return new Problem(503, "PROVIDER_RATE_LIMIT", prefix + "Rate limit reached. " + retry);
        }
        return new Problem(503, "PROVIDER_LIMIT", prefix + "Check provider usage limits and API billing.");
    }

    public List<float[]> embed(List<String> inputs) {
        var data =
                post(
                                "/embeddings",
                                Map.of(
                                        "input",
                                        inputs,
                                        "model",
                                        provider.embedding(),
                                        "dimensions",
                                        provider.dimensions()))
                        .path("data");
        float[][] batch = new float[inputs.size()][];
        if (!data.isArray() || data.size() != batch.length)
            throw Problem.unavailable("Embedding batch");
        for (var item : data) {
            int i = item.path("index").asInt(-1);
            var vector = item.path("embedding");
            if (i < 0 || i >= batch.length || batch[i] != null || !vector.isArray())
                throw Problem.unavailable("Embedding response");
            batch[i] = new float[vector.size()];
            for (int j = 0; j < vector.size(); j++) {
                if (!vector.get(j).isNumber()) throw Problem.unavailable("Embedding value");
                batch[i][j] = vector.get(j).floatValue();
            }
        }
        return Arrays.asList(batch);
    }

    public String generate(String instructions, String input) {
        var messages =
                List.of(
                        Map.of("role", "system", "content", instructions),
                        Map.of("role", "user", "content", input));
        var response =
                post(
                        "/chat/completions",
                        Map.of(
                                "model",
                                provider.model(),
                                "messages",
                                messages,
                                "response_format",
                                Map.of("type", "json_object"),
                                "max_completion_tokens",
                                1500));
        var choice = response.path("choices").path(0);
        if (!"stop".equals(choice.path("finish_reason").asString("")))
            throw Problem.unavailable("Incomplete generation");
        return choice.path("message").path("content").asString("");
    }
}
