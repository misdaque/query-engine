package com.nl2query.query_engine.generation;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.config.QueryEngineProperties.Profile;
import com.nl2query.query_engine.execution.SqlValidator;
import com.nl2query.query_engine.retrieval.BusinessRules.Rule;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;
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
}
