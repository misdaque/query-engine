package com.nl2query.query_engine.model;

import com.nl2query.query_engine.config.QueryEngineProperties.*;

import java.util.*;

/** Protocol adapters handle wire format only. Each instance belongs to one endpoint. */
interface ModelClient {
    List<float[]> embed(Embedding config, List<String> inputs);

    String generate(Generation config, String instructions, String input);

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
