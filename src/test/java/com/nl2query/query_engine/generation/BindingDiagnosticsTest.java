package com.nl2query.query_engine.generation;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.nl2query.query_engine.common.BindingIssue;
import com.nl2query.query_engine.common.BindingIssue.Clause;
import com.nl2query.query_engine.common.BindingIssue.Kind;
import com.nl2query.query_engine.common.QueryDiagnostics;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.execution.*;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;

class BindingDiagnosticsTest {
    private final JsonMapper json = new JsonMapper();
    private final SqlValidator validator = new SqlValidator();
    private final Access access = new Access(null, Map.of("lab.events",
            Map.of("id", "int8", "label", "text", "cost", "numeric")), List.of(), Map.of("lab.events", "id"));

    @Test
    void mixedLiteralAndTwoThresholdsCanBeRepairedWithoutChangingValidation() throws Exception {
        var config = mock(QueryEngineProperties.class);
        when(config.retrieval()).thenReturn(new QueryEngineProperties.Retrieval(10, 10000, 6));
        var strategy = new StructuredSqlStrategy(new SqlPromptBuilder(json, config), validator);
        var context = new Context(access, List.of(), List.of());
        String response = """
                {"status":"SUCCESS","clarification":null,
                 "sql":"SELECT label FROM lab.events WHERE label = 'private-text' GROUP BY label HAVING SUM(cost) > :amount AND COUNT(DISTINCT id) >= :minimum",
                 "parameters":[{"name":"amount","type":"NUMERIC","value":78123},
                               {"name":"minimum","type":"INTEGER","value":3}]}
                """;
        var failure = catchThrowableOfType(SqlCandidateException.class, () -> strategy.parse(response, context));
        assertThat(failure.bindingIssue()).isEqualTo(new BindingIssue(
                Kind.TYPE_MISMATCH, Clause.HAVING, "minimum", "COUNT", "BIGINT", "INTEGER"));
        var repaired = strategy.parse(response.replace("INTEGER", "BIGINT"), context).query();
        validator.validate(repaired, access);
        var correction = new SqlGenerator.Correction("Group records", repaired.sql(), "Lower the minimum", repaired.types());
        var prompt = strategy.prompt("Group records", context, correction, Set.of(failure.reason), failure.bindingIssue());
        assertThat(prompt.instructions()).doesNotContain("private-text", "78123", "lab.events");
        assertThat(prompt.input()).doesNotContain("private-text", "78123");
        var data = json.readTree(prompt.input());
        assertThat(data.at("/bindingIssue/expectedType").asString()).isEqualTo("BIGINT");
        assertThat(data.at("/refinement/previousParameterTypes/amount").asString()).isEqualTo("NUMERIC");
    }

    @Test
    void rawLiteralKeepsItsComparisonContextWithoutItsValue() {
        var failure = catchThrowableOfType(SqlCandidateException.class, () -> validator.parameterize(
                "SELECT label FROM lab.events GROUP BY label HAVING COUNT(*) >= 'secret'", access));
        assertThat(failure.bindingIssue()).isEqualTo(new BindingIssue(
                Kind.INVALID_VALUE, Clause.HAVING, "threshold", "COUNT", "BIGINT", null));
    }

    @ParameterizedTest
    @CsvSource({
            "'{}',MISSING_TYPE",
            "'{\"type\":\"INTEGER\"}',MISSING_VALUE",
            "'{\"type\":\"INTEGER\",\"value\":\"secret\"}',INVALID_VALUE",
            "'{\"type\":\"secret\",\"value\":2}',UNKNOWN_TYPE"
    })
    void separatesDeclarationErrors(String fields, Kind kind) {
        var parameter = new HashMap<String, Object>();
        parameter.put("name", "limit");
        json.readTree(fields).properties().forEach(e -> parameter.put(e.getKey(), e.getValue()));
        String response = json.writeValueAsString(Map.of("status","SUCCESS","sql","SELECT id FROM lab.events LIMIT :limit",
                "parameters",List.of(parameter),"clarification",json.nullNode()));
        var failure = catchThrowableOfType(SqlCandidateException.class, () -> StructuredResponseParser.parse(response));
        assertThat(failure.bindingIssue().issue()).isEqualTo(kind);
        assertThat(failure.bindingIssue().toString()).doesNotContain("secret");
    }

    @Test
    void oldHistoryStillLoadsAndNewDetailsRoundTrip() {
        var old = json.readValue("{\"generationAttempts\":1,\"validationFailures\":[]}", QueryDiagnostics.class);
        assertThat(old.bindingIssues()).isEmpty();
        var query = new ParameterizedQuery("SELECT id FROM lab.events WHERE cost > :min", Map.of(), Map.of());
        var failure = catchThrowableOfType(SqlCandidateException.class, () -> validator.validate(query, access));
        var detail = new QueryDiagnostics.AttemptIssue(1, failure.bindingIssue());
        assertThat(detail.detail()).isEqualTo(new BindingIssue(Kind.MISSING_PARAMETER, Clause.WHERE, "min", null, "NUMERIC", null));
        var diagnostics = new QueryDiagnostics(1, List.of("BINDING"), "VALIDATION", null, List.of(detail));
        assertThat(json.readValue(json.writeValueAsString(diagnostics), QueryDiagnostics.class)).isEqualTo(diagnostics);
    }
}
