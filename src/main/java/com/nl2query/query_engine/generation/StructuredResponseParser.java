package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.common.BindingIssue;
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
    // Keeps response parsing static.
    private StructuredResponseParser() {}

    private static final JsonMapper MAPPER =
            JsonMapper.builder()
                    .enable(
                            DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                            DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                            DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .build();

    // Creates the error for an invalid structured model response.
    private static SqlCandidateException invalid() {
        return new SqlCandidateException(
                Reason.FORMAT,
                new ApiException(503, "INVALID_MODEL_OUTPUT", "Invalid structured generation response."));
    }

    // Returns the parameterized query from a structured response.
    public static ParameterizedQuery parse(String raw) {
        return parseCandidate(raw).query();
    }

    // Parses the rationale from a standalone explanation response.
    public static BusinessRationale parseRationale(String raw) {
        return rationale(MAPPER.readTree(raw));
    }

    // Optional prose must never invalidate an otherwise usable SQL candidate.
    private static BusinessRationale rationale(JsonNode node) {
        if (!node.isObject() || node.size() != 2 || !node.path("approach").isString()
                || !node.path("why").isString()) return null;
        return new BusinessRationale(node.get("approach").asString(), node.get("why").asString().strip());
    }

    // Validates a structured model response and returns its SQL candidate.
    public static Candidate parseCandidate(String raw) {
        String sql = null;
        try {
            var node = MAPPER.readTree(raw);
            if (node.path("sql").isString()) sql = node.get("sql").asString();
            String status = checkResponseShape(node);
            if (!status.equals("SUCCESS")) throw responseProblem(node, status);
            return readCandidate(node);
        } catch (SqlCandidateException failure) {
            throw failure.withGeneratedSql(sql);
        } catch (ApiException p) {
            throw p;
        } catch (RuntimeException e) {
            throw invalid().withGeneratedSql(sql);
        }
    }

    // Checks the response envelope and returns the model-reported status.
    private static String checkResponseShape(JsonNode node) {
        if (!node.isObject()) throw invalid();
        var fields = new HashSet<>(node.propertyNames());
        fields.remove("rationale");
        String status = node.path("status").asString("");
        if (status.equals("REJECTED")) fields.remove("reason");
        if (!fields.equals(Set.of("status", "sql", "parameters", "clarification"))
                || !node.get("parameters").isArray()) throw invalid();
        return status;
    }

    // Maps valid rejection and clarification responses to their API errors.
    private static ApiException responseProblem(JsonNode node, String status) {
        if (!node.get("sql").isNull() || !node.get("parameters").isEmpty()) throw invalid();
        if (status.equals("REJECTED"))
            return ModelRejection.rejected(node.path("reason").asString(""));
        String question = node.get("clarification").asString("");
        if (!status.equals("CLARIFICATION_REQUIRED")
                || !node.get("clarification").isString()
                || question.isBlank()
                || question.length() > 300) throw invalid();
        return new ApiException(422, status, "MODEL_NEEDS_DETAIL", question.strip());
    }

    // Reads the SQL candidate with its typed bindings and optional rationale.
    private static Candidate readCandidate(JsonNode node) {
        if (!node.get("sql").isString() || !node.get("clarification").isNull()) throw invalid();
        var values = new HashMap<String, Object>();
        var types = new HashMap<String, String>();
        for (var p : node.get("parameters")) {
            if (!p.path("name").isString())
                throw invalid().withBindingIssue(BindingIssue.declaration(BindingIssue.Kind.INVALID_NAME, null, null));
            String name = p.get("name").asString();
            if (!p.path("type").isString())
                throw invalid().withBindingIssue(BindingIssue.declaration(BindingIssue.Kind.MISSING_TYPE, name, null));
            String type = p.get("type").asString().toUpperCase(Locale.ROOT);
            if (!p.has("value"))
                throw invalid().withBindingIssue(BindingIssue.declaration(BindingIssue.Kind.MISSING_VALUE, name, type));
            if (!Set.copyOf(p.propertyNames()).equals(Set.of("name", "type", "value"))) throw invalid();
            if (types.put(name, type) != null)
                throw invalid().withBindingIssue(BindingIssue.declaration(BindingIssue.Kind.DUPLICATE_PARAMETER, name, type));
            values.put(name, MAPPER.treeToValue(p.get("value"), Object.class));
        }
        try {
            return new Candidate(new ParameterizedQuery(node.get("sql").asString(), values, types),
                    rationale(node.path("rationale")), node.get("sql").asString());
        } catch (ParameterizedQuery.InvalidBinding failure) {
            throw new SqlCandidateException(Reason.BINDING, failure).withBindingIssue(failure.issue);
        } catch (ApiException invalidBinding) {
            throw new SqlCandidateException(Reason.BINDING, invalidBinding);
        }
    }
}
