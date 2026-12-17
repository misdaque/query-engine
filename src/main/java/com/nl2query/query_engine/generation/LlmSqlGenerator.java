package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.execution.ParameterizedQuery;
import com.nl2query.query_engine.execution.SqlCandidateException;
import com.nl2query.query_engine.execution.SqlCandidateException.Reason;
import com.nl2query.query_engine.model.SqlGenerationProvider;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;

import org.springframework.stereotype.Service;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;

/**
 * Sends the assembled prompt to the configured model and parses its JSON response into a typed
 * query, clarification, or rejection. Each call produces one candidate using any prior validation feedback.
 * Supported employee queries must match their canonical form.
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
            String question,
            Context context,
            ParameterizedQuery expected,
            SqlPromptBuilder.Correction correction,
            Set<Reason> feedback) {
        String input = prompts.input(question, context, expected, correction);
        String instructions = prompts.instructions();
        if (!feedback.isEmpty()) {
            var reasons = new StringJoiner("\n- ", "- ", "");
            feedback.forEach(reason -> reasons.add(reason.guidance));
            instructions += """

                    The previously generated SQL failed validation.
                    Reasons:
                    %s
                    Regenerate the query using named parameters and approved relationships.
                    Preserve the original user intent and any requested refinement.
                    Return only the required JSON object.
                    """.formatted(reasons);
        }
        var query = parse(provider.generate(instructions, input));
        if (expected != null && !expected.equals(query))
            throw new SqlCandidateException(Reason.CANONICAL);
        return query;
    }

    private static SqlCandidateException invalid() {
        return new SqlCandidateException(
                Reason.FORMAT,
                new ApiException(503, "INVALID_MODEL_OUTPUT", "Invalid structured generation response."));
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
                String type = p.get("type").asString().toUpperCase(Locale.ROOT);
                if (types.put(name, type) != null) throw invalid();
                values.put(name, MAPPER.treeToValue(p.get("value"), Object.class));
            }
            try {
                return new ParameterizedQuery(node.get("sql").asString(), values, types);
            } catch (ApiException invalidBinding) {
                throw new SqlCandidateException(Reason.BINDING, invalidBinding);
            }
        } catch (ApiException p) {
            throw p;
        } catch (RuntimeException e) {
            throw invalid();
        }
    }
}
