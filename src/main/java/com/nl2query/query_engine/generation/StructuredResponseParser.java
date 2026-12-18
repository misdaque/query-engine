package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.execution.BusinessRationale;
import com.nl2query.query_engine.execution.ParameterizedQuery;
import com.nl2query.query_engine.execution.SqlCandidateException;
import com.nl2query.query_engine.execution.SqlCandidateException.Reason;
import com.nl2query.query_engine.generation.SqlGenerator.Candidate;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;

/** Strict structured output contract shared by all JSON-capable models. */
public final class StructuredResponseParser {
    private StructuredResponseParser() {}

    private static final JsonMapper MAPPER =
            JsonMapper.builder()
                    .enable(
                            DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                            DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                            DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .build();

    private static SqlCandidateException invalid() {
        return new SqlCandidateException(
                Reason.FORMAT,
                new ApiException(503, "INVALID_MODEL_OUTPUT", "Invalid structured generation response."));
    }

    public static ParameterizedQuery parse(String raw) {
        return parseCandidate(raw).query();
    }

    public static BusinessRationale parseRationale(String raw) {
        return rationale(MAPPER.readTree(raw));
    }

    // Optional prose must never invalidate an otherwise usable SQL candidate.
    private static BusinessRationale rationale(JsonNode node) {
        if (!node.isObject() || node.size() != 2 || !node.path("approach").isString()
                || !node.path("why").isString()) return null;
        return new BusinessRationale(node.get("approach").asString(), node.get("why").asString().strip());
    }

    public static Candidate parseCandidate(String raw) {
        try {
            var node = MAPPER.readTree(raw);
            if (!node.isObject()) throw invalid();
            var fields = new HashSet<>(node.propertyNames());
            fields.remove("rationale");
            if (!fields.equals(Set.of("status", "sql", "parameters", "clarification"))
                    || !node.get("parameters").isArray()) throw invalid();
            String status = node.get("status").asString("");
            if (!status.equals("SUCCESS")) {
                if (!node.get("sql").isNull() || !node.get("parameters").isEmpty()) throw invalid();
                if (status.equals("REJECTED"))
                    throw new ApiException(422, "REJECTED",
                            "I couldn't match this request to an available report. Try naming the records, measure and filters you want.");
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
                return new Candidate(new ParameterizedQuery(node.get("sql").asString(), values, types),
                        rationale(node.path("rationale")));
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
