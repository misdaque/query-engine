package com.nl2query.query_engine.model;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties.*;

import tools.jackson.databind.json.JsonMapper;

import java.util.*;

/** Adapts the OpenAI-compatible embedding, chat and text completion protocols. */
final class OpenAiCompatibleClient implements ModelClient {
    private final ModelHttpClient http;

    OpenAiCompatibleClient(Endpoint endpoint, JsonMapper json) {
        http = new ModelHttpClient(endpoint, json);
    }

    public List<float[]> embed(Embedding config, List<String> inputs) {
        var data = http.post("/embeddings", embeddingBody(config, inputs)).path("data");
        float[][] batch = new float[inputs.size()][];
        if (!data.isArray() || data.size() != batch.length)
            throw ApiException.unavailable("Embedding batch");
        for (var item : data) {
            int i = item.path("index").asInt(-1);
            if (i < 0 || i >= batch.length || batch[i] != null)
                throw ApiException.unavailable("Embedding response");
            batch[i] = http.vector(item.path("embedding"));
        }
        return Arrays.asList(batch);
    }

    public String generate(Generation config, String instructions, String input) {
        var body = new LinkedHashMap<String, Object>();
        body.put("model", config.model());
        if (!config.profile().stopSequences().isEmpty())
            body.put("stop", config.profile().stopSequences());
        boolean completion = config.profile().textCompletion;
        if (completion) {
            body.put("prompt", instructions + "\n\n" + input);
            body.put("max_tokens", config.maxTokens());
        } else {
            body.put("messages", messages(instructions, input));
            if (config.profile().jsonResponse)
                body.put("response_format", Map.of("type", "json_object"));
            body.put("max_completion_tokens", config.maxTokens());
        }
        if (config.temperature() != null) body.put("temperature", config.temperature());
        var response = http.post(completion ? "/completions" : "/chat/completions", body);
        var choice = response.path("choices").path(0);
        String reason = choice.path("finish_reason").asString("");
        if (!"stop".equals(reason)) throw ModelClient.incomplete(reason);
        if (!choice.path("message").path("refusal").asString("").isBlank())
            throw new ApiException(422, "REJECTED", "PROVIDER_REFUSAL",
                    "The model provider declined this request. Try asking for a specific business record or summary.");
        return (completion ? choice.path("text") : choice.path("message").path("content")).asString("");
    }
}
