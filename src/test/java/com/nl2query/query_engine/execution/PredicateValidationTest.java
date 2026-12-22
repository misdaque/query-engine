package com.nl2query.query_engine.execution;

import static org.assertj.core.api.Assertions.*;

import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;
import com.nl2query.query_engine.schema.SchemaLink;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PredicateValidationTest {
    private final SqlValidator validator = new SqlValidator();
    private final Access access = new Access(null,
            Map.of("lab.units", Map.of("id","int8","zone","text","started","date"),
                    "lab.events", Map.of("seq","int8","unit","int8","ended","date","cost","numeric")),
            List.of(new SchemaLink("lab.events","lab.units","unit","id")),
            Map.of("lab.units","id","lab.events","seq"));
    private static final String GROUP = "SELECT u.zone FROM lab.units u LEFT JOIN lab.events e ON u.id = e.unit"
            + " GROUP BY u.zone HAVING ";

    private SqlValidator.ValidatedQuery validate(String sql) {
        return validator.validate(new ParameterizedQuery(sql, Map.of(), Map.of()), access);
    }

    @ParameterizedTest
    @ValueSource(strings = {"IS NULL", "IS NOT NULL"})
    void nullTestsPreservePolarityAndHaveNoBindings(String predicate) {
        String sql = "SELECT e.seq FROM lab.events e WHERE e.ended " + predicate;
        var validated = validate(sql);
        var normalized = validator.parameterize(sql, access);
        assertThat(normalized.values()).isEmpty();
        assertThat(normalized.sql()).contains(predicate);
        validator.validate(normalized, access);
        assertThat(QueryExplanationService.explain(validated, null, false, 0).steps().toString())
                .contains(predicate.equals("IS NULL") ? "is missing" : "is recorded");
    }

    @Test
    void comparingBothInnerJoinEndpointsCannotEstablishCoverage() {
        for (var join : List.of("JOIN", "INNER JOIN")) {
            String sql = GROUP.replace("LEFT JOIN", join) + "COUNT(DISTINCT e.unit) = COUNT(DISTINCT u.id)";
            assertThatThrownBy(() -> validate(sql)).isInstanceOfSatisfying(SqlCandidateException.class,
                    failure -> assertThat(failure.reason).isEqualTo(SqlCandidateException.Reason.COVERAGE));
        }
        validate(GROUP.replace("LEFT JOIN", "JOIN") + "COUNT(DISTINCT e.seq) = COUNT(DISTINCT u.id)");
    }

    @Test
    void repairsOnlyExplicitCoverageWithAnUnfilteredTerminalChild() {
        var sql = GROUP.replace("LEFT JOIN", "INNER JOIN")
                + "COUNT(DISTINCT u.id) >= 2 AND COUNT(DISTINCT e.unit) = COUNT(DISTINCT u.id)";
        var query = validator.parameterize(sql, access);
        String question = "Which zones have at least two units and an event for every unit?";
        var result = validator.validateForQuestion(query, access, question);
        assertThat(result.coverageRepaired()).isTrue();
        assertThat(result.query().sql()).contains("LEFT JOIN lab.events").doesNotContain("INNER JOIN");
        assertThat(result.query().values()).isEqualTo(query.values());
        assertThat(validator.validate(result.query(), access).coverageRepaired()).isFalse();
        for (String other : List.of("Compare unit counts", "Which zones do not cover every unit?"))
            assertThatThrownBy(() -> validator.validateForQuestion(query, access, other))
                    .isInstanceOf(SqlCandidateException.class);
        var filtered = validator.parameterize(sql.replace("GROUP BY", "WHERE e.ended IS NOT NULL GROUP BY"), access);
        assertThatThrownBy(() -> validator.validateForQuestion(filtered, access, question))
                .isInstanceOf(SqlCandidateException.class);
        assertThatThrownBy(() -> validator.validateForQuestion(query, access.restrict(Set.of("lab.units")), question))
                .isInstanceOf(SqlCandidateException.class);
    }

    @Test
    void nullPredicatesDoNotConsumeParametersOrBypassLookupRestrictions() {
        String sql = "SELECT seq FROM lab.events WHERE ended IS NULL";
        assertThatThrownBy(() -> validator.validate(new ParameterizedQuery(sql,
                Map.of("extra", 1), Map.of("extra", "INTEGER")), access)).isInstanceOf(SqlCandidateException.class);
        var lookup = new ParameterizedQuery("SELECT seq FROM lab.events WHERE unit IN "
                + "(SELECT id FROM lab.units WHERE started IS NOT NULL AND zone = :zone)",
                Map.of("zone","Z"), Map.of("zone","VARCHAR"));
        validator.validate(lookup, access);
    }

    @Test
    void mixedFiltersOnlyBindActualValues() {
        var query = validator.parameterize("SELECT seq FROM lab.events WHERE ended IS NULL AND cost > 12", access);
        assertThat(query.types()).containsOnlyKeys("cost");
        validator.validate(query, access);
        var coverage = validator.parameterize(GROUP + "COUNT(DISTINCT u.id) >= 2 AND "
                + "COUNT(DISTINCT e.unit) = COUNT(DISTINCT u.id)", access);
        assertThat(coverage.types()).containsExactlyEntriesOf(Map.of("threshold","BIGINT"));
        var checked = validator.validate(coverage, access);
        assertThat(QueryExplanationService.explain(checked, null, false, 0).steps().toString())
                .contains("at least 2", "distinct events unit", "distinct units ID");
        assertThatThrownBy(() -> validator.validate(new ParameterizedQuery(
                coverage.sql(), coverage.values(), Map.of("threshold","INTEGER")), access))
                .isInstanceOf(SqlCandidateException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUM(e.cost) > COUNT(*)", "MIN(e.ended) <= MAX(u.started)",
            "MAX(u.zone) <> MIN(u.zone)", "COUNT(DISTINCT u.id) = COUNT(DISTINCT e.unit)"})
    void comparesCompatibleAggregates(String predicate) {
        var validated = validate(GROUP + predicate);
        assertThat(QueryExplanationService.explain(validated, null, false, 0).steps().toString())
                .contains("Keep only groups");
    }

    @ParameterizedTest
    @ValueSource(strings = {"COUNT(*) = MAX(e.ended)", "COUNT(*) = MAX(u.zone)", "COUNT(*) = SUM(u.zone)",
            "COUNT(*) = COUNT(DISTINCT u.zone)", "COUNT(*) = MAX(e.secret)", "COUNT(*) = SUM(DISTINCT e.cost)",
            "COUNT(*) = MAX(x.cost)", "COUNT(*) = MAX(SUM(e.cost))", "COUNT(*) = ABS(e.cost)",
            "COUNT(*) = COUNT(*) OR COUNT(*) = COUNT(*)", "COUNT(*) = e.seq", "COUNT(*) = (SELECT seq FROM lab.events)"})
    void rejectsInvalidRightOperands(String predicate) {
        assertThatThrownBy(() -> validate(GROUP + predicate)).isInstanceOf(SqlCandidateException.class);
        assertThatThrownBy(() -> validator.parameterize(GROUP + predicate, access)).isInstanceOf(SqlCandidateException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"secret IS NULL", "x.ended IS NOT NULL", "COUNT(*) IS NULL",
            "ended IS NULL OR cost IS NOT NULL", "ended IS NULL FOR UPDATE", "ended ISNULL",
            "unit IN (SELECT id FROM lab.units WHERE started IS NULL)"})
    void rejectsUnapprovedNullFilters(String predicate) {
        assertThatThrownBy(() -> validate("SELECT seq FROM lab.events WHERE " + predicate))
                .isInstanceOf(SqlCandidateException.class);
    }
}
