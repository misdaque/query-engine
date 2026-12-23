package com.nl2query.query_engine.model;

import static com.nl2query.query_engine.model.ModelProtocol.*;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.confidence.StructuredConfidenceScorer;
import com.nl2query.query_engine.config.QueryEngineProperties.*;
import com.nl2query.query_engine.usage.TokenUsage;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;

/** Adapts the OpenAI-compatible embedding, chat and text completion protocols. */
final class OpenAiCompatibleClient {
    private final ModelHttpClient http;

    // Configures the OpenAI-compatible client's HTTP transport.
    OpenAiCompatibleClient(Endpoint endpoint, JsonMapper json) {
        http = new ModelHttpClient(endpoint, json);
    }

    // Requests an embedding batch and returns vectors and usage.
    ModelResponse<List<float[]>> embed(Embedding config, List<String> inputs) {
        var response = http.post("/embeddings", embeddingBody(config, inputs));
        var usage = response.path("usage");
        Long input = count(usage, "prompt_tokens");
        Long total = count(usage, "total_tokens");
        var tokens = input == null && total == null ? TokenUsage.UNKNOWN
                : TokenUsage.reported(input == null ? total : input, 0L, total);
        return new ModelResponse<>(tokens, () -> vectors(response.path("data"), inputs.size()));
    }

    // Restores embedding order using the indexes returned by the provider.
    private List<float[]> vectors(JsonNode data, int size) {
        float[][] batch = new float[size][];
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

    // Requests a chat or completion response with usage metadata.
    ModelResponse<GenerationOutput> generate(Generation config, String instructions, String input, StructuredConfidenceScorer scorer) {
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
        if (scorer != null) body.put("logprobs", true);
        var response = http.post(completion ? "/completions" : "/chat/completions", body);
        var usage = response.path("usage");
        var tokens = TokenUsage.reported(count(usage, "prompt_tokens"), count(usage, "completion_tokens"),
                count(usage, "total_tokens"));
        var choice = response.path("choices").path(0);
        return new ModelResponse<>(tokens, () -> {
            String text = content(choice, completion);
            var confidence = scorer != null ? scorer.score(text,
                    choice.path("logprobs").path("content"), config.maxTokens()) : null;
            return new GenerationOutput(text, confidence);
        });
    }

    // Extracts generated text from the selected response format.
    private String content(JsonNode choice, boolean completion) {
        String reason = choice.path("finish_reason").asString("");
        if (!"stop".equals(reason)) throw incomplete(reason);
        if (!choice.path("message").path("refusal").asString("").isBlank())
            throw new ApiException(422, "REJECTED", "PROVIDER_REFUSAL",
                    "The model provider declined this request. Try asking for a specific business record or summary.");
        return (completion ? choice.path("text") : choice.path("message").path("content")).asString("");
    }
}
