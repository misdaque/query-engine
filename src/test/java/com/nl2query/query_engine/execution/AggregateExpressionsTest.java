package com.nl2query.query_engine.execution;

import static org.assertj.core.api.Assertions.*;

import com.nl2query.query_engine.common.BindingIssue;
import com.nl2query.query_engine.schema.CategoryCatalog.Domain;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;
import com.nl2query.query_engine.schema.SchemaLink;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AggregateExpressionsTest {
    private final SqlValidator validator = new SqlValidator();
    private final Access access = new Access(null,
            Map.of("lab.batches", Map.of("id","int4","initial","numeric","title","text"),
                    "lab.changes", Map.of("seq","int4","batch","int4","kind","text","delta","numeric")),
            List.of(new SchemaLink("lab.changes","lab.batches","batch","id")),
            Map.of("lab.batches","id","lab.changes","seq"), Map.of("lab.batches","Batch","lab.changes","Change"), Map.of(),
            Map.of("lab.changes.kind", new Domain(Set.of("A","B"),false)));
    private static final String FROM = " FROM lab.batches b LEFT JOIN lab.changes c ON b.id = c.batch";
    private static final String GROUP = " GROUP BY b.id, b.initial";
    private static final String TOTAL = "b.initial + COALESCE(SUM(c.delta), 0)";

    @Test
    void eligibilityAndSignedTotalUseDifferentInputs() {
        String sql = "SELECT b.id, " + TOTAL + " AS total" + FROM + GROUP
                + " HAVING COUNT(*) FILTER (WHERE c.kind = 'a') > 0 AND "
                + "COUNT(DISTINCT c.seq) FILTER (WHERE c.kind = 'b') > 0 ORDER BY total DESC";
        var normalized = validator.parameterize(sql,access);
        var result = validator.validate(normalized,access);
        assertThat(result.query().values().values()).containsExactlyInAnyOrder("A","B",0L,0L);
        assertThat(QueryExplanationService.explain(result,null,false,1).steps().toString())
                .contains("plus", "zero if missing", "where", "greater than 0");
        assertThatThrownBy(() -> validator.validate(normalized,access.restrict(Set.of("lab.batches"))))
                .isInstanceOf(SqlCandidateException.class);
    }

    @Test
    void keepEmptyGroupsOnlyForExplicitRequestsAndSimpleChildFilters() {
        String sql = "SELECT b.title, COALESCE(SUM(c.delta), 0) AS total" + FROM
                + " WHERE c.kind = :kind GROUP BY b.title";
        var query = new ParameterizedQuery(sql, Map.of("kind","a"), Map.of("kind","VARCHAR"));
        var result = validator.validateForQuestion(query,access,"For each batch, include groups with zero changes");
        assertThat(result.preservedZeroGroups()).isTrue();
        assertThat(result.query().sql()).contains("SUM(c.delta) FILTER (WHERE c.kind = :kind)", "GROUP BY b.title, b.id");
        assertThat(result.query().values()).containsEntry("kind","A");
        validator.validate(result.query(),access);
        assertThat(validator.validateForQuestion(query,access,"Totals by title").preservedZeroGroups()).isFalse();
        assertThat(validator.validateForQuestion(query,access,"Do not include zero totals").preservedZeroGroups()).isFalse();
    }

    @Test
    void zeroGroupCorrectionRequiresTheJoinedFieldAndTheOriginalScope() {
        var root = new ParameterizedQuery("SELECT b.title, COALESCE(SUM(c.delta), 0)" + FROM
                + " WHERE b.title = :title GROUP BY b.title",Map.of("title","a"),Map.of("title","VARCHAR"));
        String question = "For each batch include groups with zero changes";
        var result = validator.validateForQuestion(root, access, question);
        assertThat(result.preservedZeroGroups()).isFalse();
        assertThat(result.query().sql()).contains("WHERE b.title = :title");
    }

    @Test
    void preservesThresholdTypesAndZeroDefaults() {
        String sql = "SELECT COALESCE(SUM(c.delta), :fallback)" + FROM + GROUP
                + " HAVING COUNT(*) FILTER (WHERE c.kind IS NOT NULL) >= :n";
        var types = Map.of("fallback","NUMERIC","n","BIGINT");
        validator.validate(new ParameterizedQuery(sql,Map.of("fallback",0,"n",3),types),access);
        assertThatThrownBy(() -> validator.validate(new ParameterizedQuery(sql,Map.of("fallback",2,"n",3),types),access))
                .isInstanceOf(SqlCandidateException.class);
        var wrong = new ParameterizedQuery(sql,Map.of("fallback",0,"n",3),Map.of("fallback","NUMERIC","n","INTEGER"));
        assertThatThrownBy(() -> validator.validate(wrong,access)).isInstanceOfSatisfying(SqlCandidateException.class,
                e -> assertThat(e.bindingIssue().expectedType()).isEqualTo("BIGINT"));
    }

    @Test
    void acceptsOnlyIsoDatesAsRawDateLiterals() {
        var schema = new Access(null, Map.of("lab.samples",Map.of("day_key","date")),List.of(),Map.of());
        var sql = "SELECT day_key FROM lab.samples WHERE day_key >= DATE '2026-02-01'";
        var normalized = validator.parameterize(sql,schema);
        assertThat(normalized.types()).containsEntry("day_key","DATE");
        validator.validate(normalized,schema);
        assertThatThrownBy(() -> validator.parameterize(sql.replace("02-01","02-30"),schema))
                .isInstanceOf(SqlCandidateException.class);
        assertThatThrownBy(() -> validator.parameterize(sql.replace("DATE ", "TIMESTAMP "),schema))
                .isInstanceOf(SqlCandidateException.class);
    }

    @Test
    void filtersRespectAccessTypesAndBooleanScope() {
        var sql = "SELECT b.title, COALESCE(SUM(c.delta) FILTER (WHERE c.kind = :kind"
                + " AND (c.delta IS NULL OR c.delta > :min)), 0) AS total" + FROM + GROUP;
        var query = new ParameterizedQuery(sql, Map.of("kind","a","min",1),Map.of("kind","VARCHAR","min","NUMERIC"));
        var result = validator.validate(query,access);
        assertThat(result.query().values()).containsEntry("kind","A");
        assertThat(QueryExplanationService.explain(result,null,false,1).steps().toString()).contains(" or ");
        var wrong = new ParameterizedQuery(sql, query.values(),Map.of("kind","VARCHAR","min","BIGINT"));
        assertThatThrownBy(() -> validator.validate(wrong,access)).isInstanceOfSatisfying(SqlCandidateException.class,
                e -> assertThat(e.bindingIssue().clause()).isEqualTo(BindingIssue.Clause.FILTER));
    }

    @Test
    void supportsCaseAndTypedAggregateComparisons() {
        var query = validator.parameterize("SELECT SUM(CASE WHEN c.kind = 'a' THEN c.delta ELSE 0 END)"
                + FROM + GROUP + " HAVING COUNT(DISTINCT CASE WHEN c.kind = 'b' THEN c.seq END) >= 1"
                + " AND b.initial - SUM(c.delta) >= AVG(c.delta) ORDER BY " + TOTAL, access);
        var result = validator.validate(query,access);
        assertThat(QueryExplanationService.explain(result,null,false,1).steps().toString())
                .contains("minus","plus","zero otherwise");
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUM(c.delta) OVER ()", "SUM(c.delta) FILTER (WHERE c.hidden IS NULL)",
            "SUM(c.delta) FILTER (WHERE c.kind IS NULL) OVER ()", "SUM(c.delta) FILTER (WHERE SUM(c.delta) > 2)",
            "COUNT(DISTINCT c.kind) FILTER (WHERE c.kind IS NULL)", "SUM(c.delta) FILTER (WHERE c.delta > b.initial)",
            "COUNT(*) FILTER (WHERE c.kind IS NULL OR c.unknown IS NULL)", "COALESCE(SUM(c.delta), 10)",
            "COALESCE(SUM(c.delta), 0, 0)", "COALESCE(SUM(c.kind), 0)", "COALESCE(SUM(hidden), 0)",
            "SUM(CASE WHEN c.kind IS NULL THEN hidden ELSE 0 END)", "COUNT(DISTINCT CASE WHEN c.kind IS NULL THEN c.kind END)",
            "COALESCE(MAX(c.delta), pg_sleep(1))", "SUM(c.delta) * 2", "SUM(c.delta) / COUNT(*)",
            "b.initial + b.id", "b.initial + SUM(c.kind)", "b.title + SUM(c.delta)", "COALESCE(SUM(SUM(c.delta)), 0)",
            "c.delta + SUM(c.delta)", "SUM(c.delta) -- comment", "SUM(c.delta) + 1"})
    void rejectsUnsupportedForms(String expr) {
        String sql = "SELECT " + expr + FROM + GROUP;
        assertThatThrownBy(() -> validator.parameterize(sql,access)).isInstanceOf(SqlCandidateException.class);
        assertThatThrownBy(() -> validator.validate(new ParameterizedQuery(sql,Map.of(),Map.of()),access))
                .isInstanceOf(SqlCandidateException.class);
    }
}
