package com.nl2query.query_engine.generation;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.config.QueryEngineProperties.Profile;
import com.nl2query.query_engine.execution.SqlValidator;
import com.nl2query.query_engine.retrieval.BusinessRules.Rule;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Candidate;
import com.nl2query.query_engine.schema.SchemaLink;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.*;

class BusinessRulePromptTest {
    private SqlGenerationStrategy strategy(Profile profile, int budget) throws IOException {
        var config = mock(QueryEngineProperties.class);
        when(config.retrieval()).thenReturn(new QueryEngineProperties.Retrieval(10, budget, 6));
        var json = new JsonMapper();
        var generation = mock(QueryEngineProperties.Generation.class);
        when(generation.profile()).thenReturn(profile);
        when(config.generation()).thenReturn(generation);
        return new GenerationConfiguration().strategy(config, new SqlPromptBuilder(json, config),
                new SqlValidator(), json);
    }

    @ParameterizedTest
    @EnumSource(Profile.class)
    void definitionsAreScopedDataAndCountTowardTheBudget(Profile profile) throws IOException {
        var access = new Access(null, Map.of("billing.invoice", Map.of("total", "numeric")), List.of(), Map.of());
        var empty = new Context(access, List.of(), List.of());
        var rule = new Rule("billing.net", "Invoice total excludes tax.");
        var context = new Context(access, List.of(), List.of(), List.of(rule));
        var generation = strategy(profile, 10000);
        var base = generation.prompt("Invoices", empty, null, Set.of());
        assertThat(base.input()).doesNotContain("businessRules");
        var prompt = generation.prompt("Invoices", context, null, Set.of());
        assertThat(prompt.instructions()).doesNotContain("hr.", "academic.", "employee", "student",
                "lakh", "Computer Science", rule.definition());
        assertThat(prompt.input()).contains("businessRules", rule.definition()).doesNotContain(rule.key());
        var limited = strategy(profile, base.input().length());
        assertThatThrownBy(() -> limited.prompt("Invoices", context, null, Set.of()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.reasonCode).isEqualTo("CONTEXT_LIMIT"));
    }

    @ParameterizedTest
    @EnumSource(Profile.class)
    void keepsRequiredColumnsAndCompleteKeysWhenWideSchemasExceedBudget(Profile profile) throws IOException {
        var wide = new TreeMap<String,String>();
        for (int i = 0; i < 1500; i++) wide.put("extra_" + i, "text");
        wide.putAll(Map.of("key_a","int4","key_b","int4","owner","int4","reading","numeric","scale_factor","numeric"));
        var access = new Access(null, Map.of("test.items", wide, "test.owners", Map.of("id","int4")),
                List.of(new SchemaLink("test.items","test.owners","owner","id")),
                Map.of("test.owners","id"), Map.of(), Map.of("test.items",List.of("key_a","key_b")), Map.of());
        var rule = new Rule("convert", "Apply the approved conversion.", List.of("test.items.scale_factor"));
        var context = new Context(access,List.of(), List.of(), List.of(rule));
        var input = strategy(profile,700).prompt("Show reading by owner",context,null,Set.of()).input();
        assertThat(input).hasSizeLessThanOrEqualTo(700).contains("key_a","key_b","owner","reading","scale_factor",
                "test.owners","test.items",rule.definition()).doesNotContain("extra_");
        assertThat(access.columns().get("test.items")).hasSize(1505);
    }

    @ParameterizedTest
    @EnumSource(Profile.class)
    void dropsOptionalTablesAndExamplesBeforeRequiredPaths(Profile profile) throws IOException {
        var tables = new TreeMap<String, Map<String, String>>();
        var joins = new ArrayList<SchemaLink>();
        tables.put("test.root", Map.of("id", "int4"));
        for (int i = 0; i < 50; i++) {
            tables.put("test.t" + i, Map.of("ref", "int4", "value_" + i, "numeric"));
            joins.add(new SchemaLink("test.t" + i, "test.root", "ref", "id"));
        }
        var access = new Access(null, tables, joins, Map.of("test.root","id"));
        var rule = new Rule("metric", "Use the approved measure.", List.of("test.t8.value_8"));
        var example = new Candidate(UUID.randomUUID(), "prior", "example".repeat(200), 0.9);
        var context = new Context(access, List.of(), List.of(example), List.of(rule), Set.of("test.root", "test.t9"));
        var prompt = strategy(profile,700).prompt("Show root", context, null, Set.of());
        assertThat(prompt.input()).contains("test.root", "test.t9", "test.t8", "value_8", rule.definition())
                .doesNotContain("test.t40", "exampleexample");
    }
}
