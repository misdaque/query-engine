package com.nl2query.query_engine.model;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties.Endpoint;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.*;

/** One HTTP connection pool per configured role. */
final class ModelHttpClient {
    private final Endpoint provider;
    private final HttpClient client;
    private final JsonMapper json;

    // Configures a pooled HTTP client for one model endpoint.
    ModelHttpClient(Endpoint provider, JsonMapper json) {
        this.provider = provider;
        this.json = json;
        client = HttpClient.newBuilder().connectTimeout(provider.timeout()).build();
    }

    // Sends a JSON request and maps provider or transport errors to API errors.
    JsonNode post(String path, Object body) {
        if (!provider.configured())
            throw ApiException.unavailable("Model configuration");
        try {
            var request = buildRequest(path, body);
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 429) throw limitError(path, response);
            if (response.statusCode() != 200)
                throw new ApiException(503, "UNAVAILABLE", "PROVIDER_HTTP_" + response.statusCode(),
                        "The model service returned HTTP " + response.statusCode() + ". Please retry or contact the service administrator.");
            return json.readTree(response.body());
        } catch (HttpTimeoutException e) {
            throw new ApiException(503, "UNAVAILABLE", "PROVIDER_TIMEOUT",
                    "The model service took too long to respond. Please try again or ask a shorter question.");
        } catch (tools.jackson.core.JacksonException e) {
            throw new ApiException(503, "UNAVAILABLE", "PROVIDER_INVALID_RESPONSE",
                    "The model service returned an unreadable response. Please try again.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(503, "UNAVAILABLE", "PROVIDER_INTERRUPTED",
                    "The request to the model service was interrupted. Please try again.");
        } catch (ApiException p) {
            throw p;
        } catch (Exception e) {
            throw new ApiException(503, "UNAVAILABLE", "PROVIDER_UNAVAILABLE",
                    "I couldn't reach the model service. Please try again when the service is available.");
        }
    }

    // Builds the provider's JSON POST request with a timeout and optional credentials.
    private HttpRequest buildRequest(String path, Object body) {
        var builder =
                HttpRequest.newBuilder(URI.create(provider.url().replaceFirst("/+$", "") + path))
                        .header("Content-Type", "application/json")
                        .timeout(provider.timeout())
                        .POST(
                                HttpRequest.BodyPublishers.ofString(
                                        json.writeValueAsString(body)));
        if (provider.key() != null && !provider.key().isBlank())
            builder.header("Authorization", "Bearer " + provider.key());
        return builder.build();
    }

    // Only expose known error categories. Upstream messages can contain request details.
    private ApiException limitError(String path, HttpResponse<String> response) {
        String operation = switch (path) {
            case "/decisions" -> "Intent classification";
            default -> path.endsWith("/embeddings") || path.endsWith("/embed") ? "Embedding" : "SQL generation";
        };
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
        String reason = quotaMessage(code);
        if (reason != null) return new ApiException(503, "PROVIDER_QUOTA", prefix + reason);
        if (type.equals("insufficient_quota")) {
            return new ApiException(503, "PROVIDER_QUOTA", prefix + "Insufficient API quota. Check API billing.");
        }
        if (code.equals("rate_limit_exceeded") || code.equals("slow_down") || type.equals("rate_limit_error")) {
            String retry = response.headers().firstValue("Retry-After")
                    .filter(seconds -> seconds.matches("[0-9]{1,8}"))
                    .map(seconds -> "Retry after " + seconds + " seconds.")
                    .orElse("Wait before retrying.");
            return new ApiException(503, "PROVIDER_RATE_LIMIT", prefix + "Rate limit reached. " + retry);
        }
        return new ApiException(503, "PROVIDER_LIMIT", prefix + "Check provider usage limits and API billing.");
    }


    // Maps recognized provider quota codes to safe user-facing messages.
    private String quotaMessage(String code) {
        return switch (code) {
            case "credit_balance_exhausted" -> "API credits exhausted. Check API billing.";
            case "organization_spend_limit_exceeded" -> "Organization spend limit reached.";
            case "project_spend_limit_exceeded" -> "Project spend limit reached.";
            case "api_key_spend_limit_exceeded" -> "API key spend limit reached.";
            case "organization_usage_limit_exceeded" -> "Organization usage limit reached.";
            case "insufficient_quota" -> "Insufficient API quota. Check billing and usage limits.";
            default -> null;
        };
    }

    // Converts a JSON embedding array to numeric vector values.
    float[] vector(JsonNode vector) {
        if (!vector.isArray()) throw ApiException.unavailable("Embedding response");
        float[] values = new float[vector.size()];
        for (int j = 0; j < vector.size(); j++) {
            if (!vector.get(j).isNumber()) throw ApiException.unavailable("Embedding value");
            values[j] = vector.get(j).floatValue();
        }
        return values;
    }
}
