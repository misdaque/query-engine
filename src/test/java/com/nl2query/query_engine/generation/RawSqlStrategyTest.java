package com.nl2query.query_engine.generation;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties.Profile;
import com.nl2query.query_engine.execution.*;
import com.nl2query.query_engine.model.SqlGenerationProvider;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;
import com.nl2query.query_engine.schema.SchemaLink;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

class RawSqlStrategyTest {
    private final SqlValidator validator = new SqlValidator();
    private final RawSqlStrategy strategy = new RawSqlStrategy(Profile.SQLCODER, 10000, validator, new JsonMapper());
    private final Access access = new Access(null, Map.of(
            "academic.student", Map.of("id", "int4", "name", "varchar", "active", "bool", "birthday", "date"),
            "academic.marks", Map.of("student_id", "int4", "marks_obtained", "numeric", "max_marks", "numeric"),
            "hr.employee123", Map.of("employee_id", "int8", "employee_name", "varchar", "salary", "numeric")),
            List.of(new SchemaLink("academic.marks", "academic.student", "student_id", "id")),
            Map.of("academic.student", "id"));
    private final Context context = new Context(access, List.of(), List.of());

    private ParameterizedQuery parse(String sql) {
        var candidate = strategy.parse(sql, context);
        validator.validate(candidate.query(), access);
        return candidate.query();
    }

    @Test
    void onlyApprovedTablesAreInTheDdlAndRetryFeedbackIsFixed() {
        var scoped = new Context(access.restrict(Set.of("academic.student", "academic.marks")), List.of(), List.of());
        var prompt = strategy.prompt("Show student percentages", scoped, null, Set.of(SqlCandidateException.Reason.LINK));
        assertThat(prompt.input()).contains("CREATE TABLE academic.student", "PRIMARY KEY (id)",
                "FOREIGN KEY (student_id) REFERENCES academic.student (id)")
                .endsWith("[SQL]").doesNotContain("employee", "studentPercentage");
        assertThat(prompt.instructions()).contains("LINK").doesNotContain("JSON");
        var generic = new RawSqlStrategy(Profile.GENERIC_SQL, 10000, validator, new JsonMapper());
        assertThat(generic.prompt("Show students", scoped, null, Set.of()).input())
                .contains("Question: Show students").doesNotContain("[SQL]");
        assertThatThrownBy(() -> new RawSqlStrategy(Profile.GENERIC_SQL, 2, validator, new JsonMapper())
                .prompt("Show", scoped, null, Set.of())).isInstanceOf(ApiException.class);
    }

    @Test
    void bindsFiltersAggregatesAndLimit() {
        var query = parse("""
                SELECT s.id, s.name FROM academic.student s
                INNER JOIN academic.marks m ON m.student_id = s.id
                WHERE s.name = 'D''Souza' AND s.active = true AND s.birthday >= '2001-01-01'
                GROUP BY s.id, s.name
                HAVING AVG(m.marks_obtained) > 80.50
                ORDER BY s.id LIMIT 5;
                """);
        assertThat(query.sql()).contains("AVG(m.marks_obtained)", "> :threshold", "LIMIT :limit")
                .doesNotContain("Souza", "2001", "80.50");
        assertThat(query.values()).containsEntry("threshold", new BigDecimal("80.5"))
                .containsEntry("name", "D'Souza").containsEntry("active", true)
                .containsEntry("birthday", LocalDate.of(2001, 1, 1)).containsEntry("limit", 5);
    }

    @Test
    void bindsRepeatedColumnsAndNestedFiltersWithoutRounding() {
        var query = parse("""
                SELECT id FROM academic.student WHERE id > 3 AND id < 99 AND id IN
                (SELECT student_id FROM academic.marks WHERE marks_obtained > 12345678901234.125)
                """);
        assertThat(query.values()).containsValues(3, 99, new BigDecimal("12345678901234.125"));
        assertThat(query.types()).hasSize(3);
        assertThat(parse("SELECT id FROM academic.student GROUP BY id HAVING COUNT(*) >= 5")
                .types()).containsEntry("threshold", "BIGINT");
    }

    @Test
    void emptyCompletionGetsAPrefixAndStillRequiresAValidRead() {
        var provider = mock(SqlGenerationProvider.class, CALLS_REAL_METHODS);
        var gen = new LlmSqlGenerator(strategy, provider);
        when(provider.generate(anyString(), endsWith("[SQL]"), any())).thenReturn("");
        when(provider.generate(anyString(), endsWith("[SQL]SELECT"), any())).thenReturn(
                " COUNT(*) FROM academic.student", " * FROM academic.student", " id FROM academic.student; DELETE FROM x");
        assertThatThrownBy(() -> gen.generate("Count students", context, null, Set.of()))
                .isInstanceOfSatisfying(SqlCandidateException.class,
                        e -> assertThat(e.reason).isEqualTo(SqlCandidateException.Reason.FORMAT));
        var retry = Set.of(SqlCandidateException.Reason.FORMAT);
        var candidate = gen.generate("Count students", context, null, retry);
        assertThat(candidate.query().sql()).isEqualTo("SELECT COUNT(*) FROM academic.student");
        validator.validate(candidate.query(), access);
        for (int i = 0; i < 2; i++)
            assertThatThrownBy(() -> gen.generate("Count students", context, null, retry))
                    .isInstanceOf(SqlCandidateException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"REJECTED", "CLARIFICATION_REQUIRED"})
    void explicitStatusStopsEvenAPrefilledRetry(String status) {
        var provider = mock(SqlGenerationProvider.class, CALLS_REAL_METHODS);
        when(provider.generate(anyString(), endsWith("[SQL]SELECT"), any())).thenReturn(status);
        var gen = new LlmSqlGenerator(strategy, provider);
        assertThatThrownBy(() -> gen.generate("Count students", context, null,
                        Set.of(SqlCandidateException.Reason.FORMAT)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo(status))
                .isNotInstanceOf(SqlCandidateException.class);
    }

    @Test
    void rawRejectionKeepsItsCategoryDuringPrefilledRetries() {
        var provider = mock(SqlGenerationProvider.class, CALLS_REAL_METHODS);
        when(provider.generate(anyString(), endsWith("[SQL]SELECT"), any()))
                .thenReturn("REJECTED UNSUPPORTED_CALCULATION");
        assertThatThrownBy(() -> new LlmSqlGenerator(strategy, provider)
                .generate("Calculate a custom score", context, null, Set.of(SqlCandidateException.Reason.FORMAT)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code).isEqualTo("REJECTED");
                    assertThat(e.reasonCode).isEqualTo("MODEL_UNSUPPORTED_CALCULATION");
                    assertThat(e.getMessage()).contains("underlying values");
                });
    }

    @Test
    void unwrapsOnlyOneCompleteCodeBlock() {
        var fenced = "```sql\nSELECT id FROM academic.student WHERE id = 1;\n```";
        assertThat(parse(fenced).values()).containsEntry("id", 1);
        for (String invalid : List.of("My answer " + fenced, fenced + "\n" + fenced, fenced + "\nExplanation",
                "```sql\nSELECT id FROM academic.student; DELETE FROM academic.student;\n```"))
            assertThatThrownBy(() -> parse(invalid)).isInstanceOf(SqlCandidateException.class);
    }

    @Test
    void normalizesOnlyVerifiedFullyQualifiedColumns() {
        var query = parse("SELECT hr.employee123.employee_id, hr.employee123.employee_name"
                + " FROM hr.employee123 WHERE hr.employee123.salary > 100000");
        assertThat(query.sql()).isEqualTo("SELECT employee_id, employee_name FROM hr.employee123 WHERE salary > :salary");
        assertThat(query.values()).containsEntry("salary", new BigDecimal("100000"));
    }

    @Test
    void asksForMissingRankingMetricBeforeCallingTheProvider() {
        var provider = mock(SqlGenerationProvider.class, CALLS_REAL_METHODS);
        assertThatThrownBy(() -> new LlmSqlGenerator(strategy, provider)
                .generate("Show me the top five students", context, null, Set.of()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo("CLARIFICATION_REQUIRED"));
        verifyNoInteractions(provider);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "DELETE FROM academic.student", "SELECT * FROM academic.student",
            "SELECT id FROM academic.student; SELECT id FROM academic.student",
            "SELECT id FROM academic.student --comment", "SELECT id FROM academic.student /*comment*/",
            "SELECT id FROM academic.student WHERE name = :name",
            "SELECT id FROM academic.student WHERE name = 'a' OR id = 2",
            "SELECT id FROM academic.student WHERE name = lower('a')",
            "SELECT id FROM academic.student WHERE id = 1.5",
            "SELECT id FROM academic.student WHERE id = '1'",
            "SELECT id FROM academic.student WHERE id = 2 FOR UPDATE",
            "SELECT id FROM academic.student LIMIT 1001", "SELECT password FROM academic.student",
            "SELECT private.student.id FROM academic.student",
            "SELECT id FROM private.users", "SELECT id INTO temp FROM academic.student",
            "SELECT id FROM academic.student WHERE id = 1 AND id = :id",
            "SELECT id FROM academic.student WHERE name = 'a' UNION SELECT id FROM academic.student"
    })
    void unsafeOrUnsupportedOutputIsRejected(String sql) {
        assertThatThrownBy(() -> parse(sql)).isInstanceOf(SqlCandidateException.class);
    }
}
