package com.nl2query.query_engine.model;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties.*;

import java.util.*;

/** Protocol adapters handle wire format only. Each instance belongs to one endpoint. */
interface ModelClient {
    List<float[]> embed(Embedding config, List<String> inputs);

    String generate(Generation config, String instructions, String input);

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

    default Map<String, Object> embeddingBody(Embedding config, List<String> inputs) {
        var body = new LinkedHashMap<String, Object>();
        body.put("model", config.model());
        body.put("input", inputs);
        if (config.sendDimensions()) body.put("dimensions", config.dimensions());
        return body;
    }

    default List<Map<String, String>> messages(String instructions, String input) {
        return List.of(Map.of("role", "system", "content", instructions),
                Map.of("role", "user", "content", input));
    }
}
