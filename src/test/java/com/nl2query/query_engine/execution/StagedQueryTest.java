package com.nl2query.query_engine.execution;

import static org.assertj.core.api.Assertions.*;

import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;
import com.nl2query.query_engine.schema.SchemaLink;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;

class StagedQueryTest {
    private final SqlValidator validator = new SqlValidator();
    private final Access access = new Access(null, Map.of(
            "lab.units", Map.of("id","int4","title","text","region","text"),
            "lab.events", Map.of("id","int4","unit","int4","day","date","finish","date","amount","numeric"),
            "lab.changes", Map.of("id","int4","event","int4","delta","numeric")),
            List.of(new SchemaLink("lab.events","lab.units","unit","id"),
                    new SchemaLink("lab.changes","lab.events","event","id")),
            Map.of("lab.units","id","lab.events","id","lab.changes","id"));
    private static final String MONTH = "For each calendar month which unit had the highest total? Include ties.";
    private static final String PERIOD = "Which totals fell from December 2024 to February 2025? Compare both months.";
    private static final String GROUP = "For each region which unit had the most open events? Include ties.";
    private static final String FROM = " FROM lab.events e JOIN lab.units u ON u.id = e.unit";
    private static final String BY = " GROUP BY e.day, u.id, u.title";
    private static final String SALES = "SELECT e.day, u.id, u.title, SUM(e.amount)" + FROM + BY;
    private static final String NET = "SELECT e.day, u.id, u.title, e.amount + COALESCE(SUM(c.delta), 0)"
            + FROM + " LEFT JOIN lab.changes c ON c.event = e.id" + BY + ", e.id, e.amount";

    private ParameterizedQuery raw(String sql) {
        return new ParameterizedQuery(sql, Map.of(), Map.of());
    }

    @Test
    void rankUsesOnlyMeasureAndPreservesYears() {
        var result = validator.validateForQuestion(raw(SALES), access, MONTH);
        assertThat(result.query().sql()).contains("DATE_TRUNC('month', bucket)", "SUM(measure)",
                "PARTITION BY bucket ORDER BY measure DESC NULLS LAST)", "WHERE place = 1");
        assertThat(validator.validate(result.query(), access).query()).isEqualTo(result.query());
        assertThat(SemanticQueryMatcher.rebind(MONTH, MONTH, result)).isEmpty();
        assertThat(QueryExplanationService.explain(result,null,false,2).steps().toString()).contains("tied");
        assertThat(validator.validateForQuestion(raw(SALES), access, "Totals per day").staged()).isFalse();
    }

    @Test
    void keepsAllLowestTiesAndRollsUpOnlyAdditiveMonthlyCounts() {
        String counts = SALES.replace("SUM(e.amount)", "COUNT(e.id)");
        String lowest = MONTH.replace("highest total", "fewest events");
        var result = validator.validateForQuestion(raw(counts), access, lowest);
        assertThat(result.query().sql()).contains("SUM(measure)", "ORDER BY measure ASC NULLS LAST", "WHERE place = 1");
        assertThat(validator.validate(result.query(), access).query()).isEqualTo(result.query());
        assertThat(QueryExplanationService.explain(result,null,false,2).steps().toString()).contains("lowest");
        assertThatThrownBy(() -> validator.validateForQuestion(result.query(), access, MONTH))
                .isInstanceOf(SqlCandidateException.class);
        assertThatThrownBy(() -> validator.validateForQuestion(raw(counts.replace("COUNT(e.id)", "COUNT(DISTINCT e.unit)")),
                access, lowest)).isInstanceOf(SqlCandidateException.class);
        var byRegion = validator.validateForQuestion(raw(counts.replace("e.day", "u.region")), access,
                GROUP.replace("most", "fewest"));
        assertThat(byRegion.query().sql()).contains("measure ASC").doesNotContain("DATE_TRUNC");
    }

    @Test
    void permitsExtraParentsButRejectsMultiplyingTheRecord() {
        var columns = new HashMap<>(access.columns());
        columns.put("lab.units", Map.of("id","int4","zone","int4"));
        columns.put("lab.zones", Map.of("id","int4","title","text"));
        columns.put("lab.tags", Map.of("event","int4"));
        var links = new ArrayList<>(access.joins());
        links.add(new SchemaLink("lab.units","lab.zones","zone","id"));
        links.add(new SchemaLink("lab.tags","lab.events","event","id"));
        var keys = new HashMap<>(access.primaryKeys());
        keys.put("lab.zones", "id");
        var scoped = new Access(null, columns, links, keys);
        String net = NET.replace("u.id, u.title", "z.id, z.title")
                .replace(" GROUP BY", " JOIN lab.zones z ON z.id = u.zone GROUP BY");
        var query = validator.validateForQuestion(raw(net), scoped, PERIOD).query();
        assertThat(validator.validate(query, scoped).query()).isEqualTo(query);
        assertThatThrownBy(() -> validator.validateForQuestion(raw(net.replace(" GROUP BY",
                " JOIN lab.tags t ON t.event = e.id GROUP BY")), scoped, PERIOD))
                .isInstanceOf(SqlCandidateException.class);
    }

    @Test
    void filtersInsideCountPreserveUnmatchedEntities() {
        var input = validator.parameterize("SELECT u.region, u.id, u.title, COUNT(e.id) FILTER "
                + "(WHERE e.day < '2025-02-03' AND (e.finish IS NULL OR e.finish > '2025-02-03')) "
                + "FROM lab.units u LEFT JOIN lab.events e ON e.unit = u.id GROUP BY u.region, u.id, u.title", access);
        var result = validator.validateForQuestion(input, access, GROUP);
        assertThat(result.query().sql()).contains("LEFT JOIN", "FILTER", "DENSE_RANK").doesNotContain("DATE_TRUNC");
        assertThat(validator.validate(result.query(),access).query()).isEqualTo(result.query());
    }

    @Test
    void bindsActualMonthsAndRejectsWrongPeriodOrAccessOnRestore() {
        var result = validator.validateForQuestion(raw(NET), access, PERIOD);
        var query = result.query();
        assertThat(query.values()).containsEntry("stage_first", LocalDate.of(2024,12,1))
                .containsEntry("stage_last", LocalDate.of(2025,2,1));
        assertThat(query.sql()).contains("earlier_total - later_total AS decrease").doesNotContain("COALESCE(SUM(measure)");
        assertThat(validator.validateForQuestion(query, access, PERIOD).query()).isEqualTo(query);
        assertThatThrownBy(() -> validator.validateForQuestion(query, access, PERIOD.replace("fell","rose")))
                .isInstanceOf(SqlCandidateException.class);
        assertThatThrownBy(() -> validator.validate(query, access.restrict(Set.of("lab.units","lab.events"))))
                .isInstanceOf(SqlCandidateException.class);
        assertThatThrownBy(() -> validator.validate(new ParameterizedQuery(query.sql(),
                Map.of("stage_first","2024-12-02","stage_last","2025-02-01"),query.types()),access))
                .isInstanceOf(SqlCandidateException.class);
        assertThatThrownBy(() -> validator.validateForQuestion(raw(NET.replace(", e.id, e.amount", ", e.amount")), access, PERIOD))
                .isInstanceOf(SqlCandidateException.class);
    }

    @Test
    void separatesDateSelectionFromGeneration() {
        assertThat(validator.generationQuestion(PERIOD, access)).doesNotContain("December","February");
        assertThat(validator.generationQuestion(GROUP, access)).contains("lab.units.region, lab.units.id");
        assertThat(validator.stageInstructions(MONTH)).isNotEmpty();
        assertThat(validator.stageInstructions("For each region show the most events")).isEmpty();
        assertThat(validator.stageInstructions(PERIOD.replace("2025","2023"))).isEmpty();
        assertThat(validator.validateForQuestion(raw(NET),access,PERIOD.replace("fell","rose")).query().sql())
                .contains("later_total - earlier_total AS increase");
    }

    @Test
    void comparisonOwnsBothMonthBoundaries() {
        var query = validator.parameterize(SALES.replace(" GROUP BY", " WHERE e.day > '2024-12-12' GROUP BY")
                + ", e.id", access);
        assertThatThrownBy(() -> validator.validateForQuestion(query, access, PERIOD))
                .isInstanceOf(SqlCandidateException.class);
    }

    @Test
    void rejectsDividingOneBaseRecordIntoSeveralGroups() {
        for (var bad : List.of(NET + ", c.id", NET.replace("LEFT JOIN","JOIN"),
                NET.replace("SUM(c.delta)", "SUM(e.amount)")))
            assertThatThrownBy(() -> validator.validateForQuestion(raw(bad),access,PERIOD))
                    .isInstanceOf(SqlCandidateException.class);
    }

    @Test
    void rejectsTamperedStagesAndUnsafeInputs() {
        var sql = validator.validateForQuestion(raw(SALES), access, MONTH).query().sql();
        for (var bad : List.of(sql.replace("place = 1","place > 0"), sql.replace("DENSE_RANK","ROW_NUMBER"),
                sql.replace("SUM(e.amount)", "SUM(e.secret)"), sql + " LIMIT 1", sql.replace("WITH ", "WITH RECURSIVE "),
                sql.replace(SALES, "DELETE FROM lab.units RETURNING id"), sql.replace(SALES,sql)))
            assertThatThrownBy(() -> validator.validate(raw(bad), access)).isInstanceOf(SqlCandidateException.class);
        for (var bad : List.of(SALES + " LIMIT 1", SALES.replace("e.day","u.region"),
                SALES.replace("SUM","AVG"), SALES.replace("u.id, u.title","u.title, u.id")))
            assertThatThrownBy(() -> validator.validateForQuestion(raw(bad),access,MONTH))
                    .isInstanceOf(SqlCandidateException.class);
    }
}
