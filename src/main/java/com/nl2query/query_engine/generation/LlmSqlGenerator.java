package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.execution.ParameterizedQuery;
import com.nl2query.query_engine.model.SqlGenerationProvider;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;

import org.springframework.stereotype.Service;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;

/**
 * Sends the assembled prompt to the configured model and parses its JSON response into a typed
 * query, clarification, or rejection. It retries malformed output once and checks supported
 * employee queries against their canonical form.
 */
@Service
public class LlmSqlGenerator implements SqlGenerator {
    private final SqlPromptBuilder prompts;
    private final SqlGenerationProvider provider;
    private static final JsonMapper MAPPER =
            JsonMapper.builder()
                    .enable(
                            DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                            DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                            DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .build();

    public LlmSqlGenerator(SqlPromptBuilder prompts, SqlGenerationProvider provider) {
        this.prompts = prompts;
        this.provider = provider;
    }

    public ParameterizedQuery generate(
            String question, Context context, ParameterizedQuery expected, SqlPromptBuilder.Correction correction) {
        String input = prompts.input(question, context, expected, correction);
        for (int attempt = 0; attempt < 2; attempt++) {
            String instructions = prompts.instructions();
            if (attempt > 0)
                instructions +=
                        "\n"
                            + "Correct the response format. Include exactly status, sql, parameters"
                            + " and clarification with the required JSON types.";
            String response = provider.generate(instructions, input);
            try {
                var query = parse(response);
                if (expected != null && !expected.equals(query)) throw ApiException.rejected();
                return query;
            } catch (ApiException p) {
                if (!p.code.equals("INVALID_MODEL_OUTPUT") || attempt == 1) throw p;
            }
        }
        throw invalid();
    }

    private static ApiException invalid() {
        return new ApiException(503, "INVALID_MODEL_OUTPUT", "Invalid structured generation response.");
    }

    public static ParameterizedQuery parse(String raw) {
        try {
            var node = MAPPER.readTree(raw);
            if (!node.isObject()
                    || !Set.copyOf(node.propertyNames())
                            .equals(Set.of("status", "sql", "parameters", "clarification"))
                    || !node.get("parameters").isArray()) throw invalid();
            String status = node.get("status").asString("");
            if (!status.equals("SUCCESS")) {
                if (!node.get("sql").isNull() || !node.get("parameters").isEmpty()) throw invalid();
                if (status.equals("REJECTED")) throw ApiException.rejected();
                String question = node.get("clarification").asString("");
                if (!status.equals("CLARIFICATION_REQUIRED")
                        || !node.get("clarification").isString()
                        || question.isBlank()
                        || question.length() > 300) throw invalid();
                throw new ApiException(422, status, question);
            }
            if (!node.get("sql").isString() || !node.get("clarification").isNull()) throw invalid();
            var values = new HashMap<String, Object>();
            var types = new HashMap<String, String>();
            for (var p : node.get("parameters")) {
                if (!Set.copyOf(p.propertyNames()).equals(Set.of("name", "type", "value"))
                        || !p.get("name").isString()
                        || !p.get("type").isString()) throw invalid();
                String name = p.get("name").asString();
                if (types.put(name, p.get("type").asString()) != null) throw invalid();
                values.put(name, MAPPER.treeToValue(p.get("value"), Object.class));
            }
            return new ParameterizedQuery(node.get("sql").asString(), values, types);
        } catch (ApiException p) {
            throw p;
        } catch (RuntimeException e) {
            throw invalid();
        }
    }
}
