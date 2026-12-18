package com.nl2query.query_engine.model;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties.*;

import tools.jackson.databind.json.JsonMapper;

import java.util.*;

/** Native Ollama endpoints use a server root URL and non-streaming responses. */
final class OllamaClient implements ModelClient {
    private final ModelHttpClient http;

    OllamaClient(Endpoint endpoint, JsonMapper json) {
        http = new ModelHttpClient(endpoint, json);
    }

    public List<float[]> embed(Embedding config, List<String> inputs) {
        var body = embeddingBody(config, inputs);
        body.put("truncate", false);
        var vectors = http.post("/api/embed", body).path("embeddings");
        if (!vectors.isArray() || vectors.size() != inputs.size())
            throw ApiException.unavailable("Embedding batch");
        var result = new ArrayList<float[]>();
        for (var vector : vectors) result.add(http.vector(vector));
        return result;
    }

    public String generate(Generation config, String instructions, String input) {
        var body = new LinkedHashMap<String, Object>();
        body.put("model", config.model());
        body.put("stream", false);
        var options = new LinkedHashMap<String, Object>();
        options.put("num_predict", config.maxTokens());
        if (config.temperature() != null) options.put("temperature", config.temperature());
        body.put("options", options);
        if (!config.profile().stopSequences().isEmpty())
            options.put("stop", config.profile().stopSequences());
        boolean completion = config.profile().textCompletion;
        if (completion) {
            body.put("raw", true);
            body.put("prompt", instructions + "\n\n" + input);
        } else {
            body.put("messages", messages(instructions, input));
            if (config.profile().jsonResponse) body.put("format", "json");
        }
        var result = http.post(completion ? "/api/generate" : "/api/chat", body);
        String reason = result.path("done_reason").asString("");
        if (!result.path("done").asBoolean(false) || !"stop".equals(reason))
            throw ModelClient.incomplete(reason);
        return (completion ? result.path("response") : result.path("message").path("content")).asString("");
    }
}
