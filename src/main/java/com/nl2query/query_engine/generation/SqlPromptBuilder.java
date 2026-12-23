package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.common.BindingIssue;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;
import com.nl2query.query_engine.schema.SchemaLink;

import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Loads the fixed PostgreSQL instructions and builds a separate JSON message with the question,
 * approved schema, joins, business definitions and examples. It includes explicit correction details when
 * supplied and enforces the context size limit.
 */
@Component
public class SqlPromptBuilder {
    private final String instructions;

    // Returns the loaded system instructions for SQL generation.
    public String instructions() {
        return instructions;
    }

    private final JsonMapper json;
    private final int budget;

    // Loads the configured system prompt and sets the dynamic input budget.
    public SqlPromptBuilder(JsonMapper json, QueryEngineProperties config) throws IOException {
        this.json = json;
        budget = config.retrieval().maxContextChars();
        instructions =
                new ClassPathResource("prompts/postgresql/query-generation-system.txt")
                        .getContentAsString(StandardCharsets.UTF_8);
    }

    // Serializes the question and selected context within the prompt budget.
    public String input(String question, Context context, SqlGenerator.Correction correction) {
        return input(question, context, correction, null);
    }

    public String input(String question, Context context, SqlGenerator.Correction correction, BindingIssue issue) {
        return PromptBudget.fit(context, question + (correction == null ? "" : " " + correction.previousSql()),
                budget, selected -> serialize(question, selected, correction, issue));
    }

    private String serialize(String question, Context context, SqlGenerator.Correction correction, BindingIssue issue) {
        var access = context.access();
        var data = new LinkedHashMap<String, Object>();
        data.put("schema", access.columns());
        data.put("primaryKeys", access.primaryKeys());
        if (!access.compositeKeys().isEmpty()) data.put("compositeKeys", access.compositeKeys());
        data.put("joins", access.joins().stream().map(SchemaLink::expression).toList());
        if (!context.rules().isEmpty()) data.put("businessRules", context.definitions());
        if (correction != null) data.put("refinement", correction);
        data.put("examples", context.examples());
        data.put("question", question);
        if (issue != null) data.put("bindingIssue", issue);
        var input = json.writeValueAsString(data);
        if (input.length() > budget && issue != null) {
            data.remove("bindingIssue");
            input = json.writeValueAsString(data);
        }
        if (input.length() > budget && correction != null) {
            data.put("refinement", correction.withoutTypes());
            input = json.writeValueAsString(data);
        }
        return input;
    }
}
