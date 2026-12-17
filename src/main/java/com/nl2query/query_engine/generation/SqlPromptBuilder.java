package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.execution.ParameterizedQuery;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;
import com.nl2query.query_engine.schema.SchemaLink;
import com.nl2query.query_engine.schema.StudentPercentage;

import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Loads the fixed PostgreSQL instructions and builds a separate JSON message with the question,
 * approved schema, joins, metrics, and examples. It includes explicit correction details when
 * supplied and enforces the context size limit.
 */
@Component
public class SqlPromptBuilder {
    private final String instructions;

    public String instructions() {
        return instructions;
    }

    private final JsonMapper json;
    private final int budget;

    public SqlPromptBuilder(JsonMapper json, QueryEngineProperties config) throws IOException {
        this.json = json;
        budget = config.retrieval().maxContextChars();
        instructions =
                new ClassPathResource("prompts/postgresql/query-generation-system.txt")
                        .getContentAsString(StandardCharsets.UTF_8);
    }

    /**
     * Supplies the original question, previously executed SQL, and requested change for a
     * refinement prompt.
     */
    public record Correction(String originalQuestion, String previousSql, String correction) {}

    public String input(String question, Context context, ParameterizedQuery expected, Correction correction) {
        var access = context.access();
        var data = new LinkedHashMap<String, Object>();
        data.put("schema", access.columns());
        data.put("primaryKeys", access.primaryKeys());
        data.put("joins", access.joins().stream().map(SchemaLink::expression).toList());
        if (access.percentage()) data.put("studentPercentage", StudentPercentage.EXPRESSION);
        if (expected != null) data.put("canonicalEmployeeQuery", expected);
        if (correction != null) data.put("refinement", correction);
        data.put("examples", context.examples());
        data.put("question", question);
        var input = json.writeValueAsString(data);
        if (input.length() > budget)
            throw new ApiException(422, "CLARIFICATION_REQUIRED", "Please narrow your question.");
        return input;
    }
}
