package com.nl2query.query_engine.model;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties.*;

import tools.jackson.databind.JsonNode;

import java.util.*;

/** Wire helpers shared by the two built-in HTTP adapters. */
final class ModelProtocol {
    // Keeps shared provider protocol operations static.
    private ModelProtocol() {}

    // Reads a valid token count from provider metadata when present.
    static Long count(JsonNode node, String field) {
        var value = node.path(field);
        return value.isIntegralNumber() && value.canConvertToLong() && value.asLong() >= 0
                ? value.asLong() : null;
    }

    // Creates an error for a model response that stopped before completing.
    static ApiException incomplete(String reason) {
        return switch (reason) {
            case "length" -> new ApiException(503, "UNAVAILABLE", "MODEL_OUTPUT_LIMIT",
                    "Incomplete answer. The model reached its output limit. Try asking for fewer fields or one calculation at a time.");
            case "content_filter" -> new ApiException(422, "REJECTED", "PROVIDER_FILTER",
                    "The model provider's content filter blocked the response. Try rephrasing your business question.");
            default -> new ApiException(503, "UNAVAILABLE", "MODEL_INCOMPLETE",
                    "The model stopped before completing its answer. Please try again.");
        };
    }

    // Builds the request body shared by embedding providers.
    static Map<String, Object> embeddingBody(Embedding config, List<String> inputs) {
        var body = new LinkedHashMap<String, Object>();
        body.put("model", config.model());
        body.put("input", inputs);
        if (config.sendDimensions()) body.put("dimensions", config.dimensions());
        return body;
    }

    // Builds the system and user messages for a chat generation request.
    static List<Map<String, String>> messages(String instructions, String input) {
        return List.of(Map.of("role", "system", "content", instructions),
                Map.of("role", "user", "content", input));
    }
}
