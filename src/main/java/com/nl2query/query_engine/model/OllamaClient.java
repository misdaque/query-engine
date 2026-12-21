package com.nl2query.query_engine.model;

import static com.nl2query.query_engine.model.ModelProtocol.*;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties.*;
import com.nl2query.query_engine.usage.TokenUsage;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;

/** Native Ollama endpoints use a server root URL and non-streaming responses. */
final class OllamaClient {
    private final ModelHttpClient http;

    // Configures the Ollama client's shared HTTP transport.
    OllamaClient(Endpoint endpoint, JsonMapper json) {
        http = new ModelHttpClient(endpoint, json);
    }

    // Requests Ollama embeddings and returns vectors and usage.
    ModelResponse<List<float[]>> embed(Embedding config, List<String> inputs) {
        var body = embeddingBody(config, inputs);
        body.put("truncate", false);
        var response = http.post("/api/embed", body);
        Long input = count(response, "prompt_eval_count");
        var tokens = input == null ? TokenUsage.UNKNOWN : TokenUsage.reported(input, 0L, input);
        return new ModelResponse<>(tokens, () -> vectors(response.path("embeddings"), inputs.size()));
    }

    // Checks the embedding count and reads each Ollama vector.
    private List<float[]> vectors(JsonNode vectors, int size) {
        if (!vectors.isArray() || vectors.size() != size)
            throw ApiException.unavailable("Embedding batch");
        var result = new ArrayList<float[]>();
        for (var vector : vectors) result.add(http.vector(vector));
        return result;
    }

    // Requests an Ollama chat or completion response with usage metadata.
    ModelResponse<String> generate(Generation config, String instructions, String input) {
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
        var tokens = TokenUsage.reported(count(result, "prompt_eval_count"), count(result, "eval_count"), null);
        return new ModelResponse<>(tokens, () -> content(result, completion));
    }

    // Extracts text from the selected Ollama response format.
    private String content(JsonNode result, boolean completion) {
        String reason = result.path("done_reason").asString("");
        if (!result.path("done").asBoolean(false) || !"stop".equals(reason))
            throw incomplete(reason);
        return (completion ? result.path("response") : result.path("message").path("content")).asString("");
    }
}
