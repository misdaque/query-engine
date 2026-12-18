package com.nl2query.query_engine.execution;

import static org.assertj.core.api.Assertions.*;

import com.nl2query.query_engine.generation.StructuredResponseParser;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.*;
import com.nl2query.query_engine.schema.SchemaLink;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;

import java.nio.charset.StandardCharsets;
import java.util.*;

class QueryExplanationTest {
    private final Access access = new Access(new Version(1, 1, "test"),
            Map.of("academic.student", Map.of("student_id", "int4", "student_name", "varchar", "department_id", "int4"),
                    "academic.marks", Map.of("student_id", "int4", "marks_obtained", "numeric", "max_marks", "numeric"),
                    "academic.department", Map.of("department_id", "int4", "department_name", "varchar"),
                    "hr.employee123", Map.of("employee_id", "int4", "employee_name", "varchar", "salary", "numeric")),
            List.of(new SchemaLink("academic.marks", "academic.student", "student_id", "student_id"),
                    new SchemaLink("academic.student", "academic.department", "department_id", "department_id")),
            Map.of("academic.student", "student_id", "academic.department", "department_id"),
            Map.of("hr.employee123", "Employee", "academic.marks.marks_obtained", "score"));

    private QueryExplanation explain(ParameterizedQuery query, BusinessRationale rationale) {
        return QueryExplanationService.explain(new SqlValidator().validate(query, access), rationale, false, 0);
    }

    @Test
    void supportedPromptExamplesCarryReasonsAndUnsupportedCalculationsStayBlocked() throws Exception {
        var examples = new ClassPathResource("prompts/postgresql/query-generation-system.txt")
                .getContentAsString(StandardCharsets.UTF_8).lines().filter(s -> s.startsWith("{"))
                .map(StructuredResponseParser::parseCandidate).toList();
        assertThat(examples).hasSize(4);
        assertThatThrownBy(() -> explain(examples.getLast().query(), examples.getLast().rationale()))
                .isInstanceOf(SqlCandidateException.class);
        var explanations = examples.stream().limit(3).map(c -> explain(c.query(), c.rationale())).toList();
        assertThat(explanations).allSatisfy(e -> assertThat(e.rationale()).isNotBlank());
        assertThat(explanations.getFirst().steps()).contains("Start with Employee records.",
                "Include records where salary is greater than 100,000.");
        assertThat(explanations.get(1).steps().toString()).contains("Computer Science");
        assertThat(explanations.get(2).steps().toString()).contains("at least one", "score is greater than 80");
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "[]", "{}", "false", "{\"approach\":\"COUNT\",\"why\":5}",
            "{\"approach\":\"UNIQUE_COUNT\",\"why\":\"Each student counts only once.\"}",
            "{\"approach\":\"COUNT\",\"why\":\"Each student counts only once.\"}",
            "{\"approach\":\"COUNT\",\"why\":\"Each mark counts only once.\"}",
            "{\"approach\":\"COUNT\",\"why\":\"Counting customers tells us how many placed orders.\"}",
            "{\"approach\":\"COUNT\",\"why\":\"The average score reflects every test.\"}",
            "{\"approach\":\"COUNT\",\"why\":\"Only 10 students met this target.\"}",
            "{\"approach\":\"COUNT\",\"why\":\"<script>alert('x')</script>\"}"})
    void dropsUnsupportedOrMalformedProseWithoutLosingSql(String rationale) {
        var candidate = StructuredResponseParser.parseCandidate("""
                {"status":"SUCCESS","sql":"SELECT COUNT(*) FROM academic.marks",
                 "parameters":[],"clarification":null,"rationale":%s}
                """.formatted(rationale));
        var result = explain(candidate.query(), candidate.rationale());
        assertThat(result.rationale()).isNull();
        assertThat(result.steps()).contains("Show the number of matching records.");
    }

    @Test
    void distinguishesCountingPeopleFromCountingScores() {
        var rationale = new BusinessRationale("UNIQUE_COUNT",
                "A student may have several scores, so each student counts only once.");
        var query = new ParameterizedQuery("SELECT COUNT(DISTINCT student_id) FROM academic.marks",
                Map.of(), Map.of());
        var result = explain(query, rationale);
        assertThat(result.rationale()).isEqualTo(rationale.why());
        assertThat(result.steps().toString()).contains("student ID", "each only once");
    }

    @Test
    void checksBothTheThresholdAndTheComparisonInModelProse() {
        var rationale = new BusinessRationale("UNIQUE_COUNT",
                "Counting distinct students ensures each student is counted only once, regardless of how many times they scored above 75.");
        String sql = "SELECT COUNT(DISTINCT student_id) FROM academic.marks WHERE marks_obtained > :score";
        var params = Map.<String, Object>of("score", 75);
        var types = Map.of("score", "NUMERIC");
        assertThat(explain(new ParameterizedQuery(sql, params, types), rationale).rationale()).isEqualTo(rationale.why());
        assertThat(explain(new ParameterizedQuery(sql.replace(">", ">="), params, types), rationale).rationale()).isNull();
        assertThat(explain(new ParameterizedQuery(sql, Map.of("score", 70), types), rationale).rationale()).isNull();
    }

    @Test
    void checksTheRequestedNumberAndSortDirection() {
        String sql = "SELECT student_id, AVG(marks_obtained) AS score FROM academic.marks"
                + " GROUP BY student_id ORDER BY score DESC LIMIT 5";
        var rationale = new BusinessRationale("RANK",
                "Comparing average scores ranks students by their performance, answering the request for the top five.");
        assertThat(explain(new ParameterizedQuery(sql, Map.of(), Map.of()), rationale).rationale()).isEqualTo(rationale.why());
        for (var mismatch : List.of(sql.replace("DESC", "ASC"), sql.replace("5", "4"))) {
            assertThat(explain(new ParameterizedQuery(mismatch, Map.of(), Map.of()), rationale).rationale()).isNull();
        }
    }

    @Test
    void reportsActualAggregateOrderingBoundLimitAndIndependentTruncation() {
        var query = new ParameterizedQuery("""
                SELECT s.student_id, AVG(m.marks_obtained) AS avg_score
                FROM academic.student s LEFT JOIN academic.marks m ON m.student_id = s.student_id
                GROUP BY s.student_id ORDER BY avg_score DESC, s.student_id LIMIT :maximum
                """, Map.of("maximum", 10), Map.of("maximum", "INTEGER"));
        var result = QueryExplanationService.explain(new SqlValidator().validate(query, access),
                new BusinessRationale("RANK", "Ranking highlights the highest student average scores."), true, 2);
        assertThat(result.rationale()).isNotBlank();
        assertThat(result.steps().toString()).contains("separately", "average", "descending", "ascending",
                "at most 10 rows").doesNotContain("avg_score", ":maximum");
        assertThat(result.limitations().toString()).contains("first 2 rows");
        assertThat(explain(query, new BusinessRationale("RANK",
                "Ranking highlights the lowest student average scores.")).rationale()).isNull();
    }

    @Test
    void membershipOnAChildKeyDoesNotRuleOutRepeatedStudents() {
        var query = new ParameterizedQuery("""
                SELECT student_id FROM academic.marks WHERE student_id IN
                (SELECT student_id FROM academic.student WHERE student_name = :name)
                """, Map.of("name", "Alex"), Map.of("name", "VARCHAR"));
        var result = explain(query, new BusinessRationale("ANY_MATCH",
                "Each student appears only once even with several marks."));
        assertThat(result.rationale()).isNull();
        assertThat(result.steps().toString()).contains("Alex");
    }

    @Test
    void aLeftJoinWithARightSideFilterCannotJustifyKeepingUnmatchedStudents() {
        var query = new ParameterizedQuery("""
                SELECT s.student_name FROM academic.student s LEFT JOIN academic.marks m
                ON m.student_id = s.student_id WHERE m.marks_obtained >= :score
                """, Map.of("score", 75.25), Map.of("score", "NUMERIC"));
        var result = explain(query, new BusinessRationale("KEEP_UNMATCHED",
                "Every student is included even if there are no scores."));
        assertThat(result.rationale()).isNull();
        assertThat(result.steps().toString()).contains("at least 75.25");
    }
}
