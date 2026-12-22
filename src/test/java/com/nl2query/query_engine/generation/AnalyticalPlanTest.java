package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.execution.*;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;
import com.nl2query.query_engine.schema.SchemaLink;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

class AnalyticalPlanTest {
    private final SqlValidator validator = new SqlValidator();
    private final Access access = new Access(null, Map.of(
            "lab.readings", Map.of("id","int4","device","int4","amount","numeric","day","date"),
            "lab.devices", Map.of("id","int4","area","int4","backup","int4","installed","date"),
            "geo.zones", Map.of("id","int4","title","text","region","text")),
            List.of(new SchemaLink("lab.readings","lab.devices","device","id"),
                    new SchemaLink("lab.devices","geo.zones","area","id")),
            Map.of("lab.readings","id","lab.devices","id","geo.zones","id"));
    private static final String RANK = """
            {"status":"SUCCESS","sql":null,"parameters":[],"clarification":null,
            "plan":{"operation":"RANK","entity":"geo.zones.title","dimensions":["geo.zones.region"],
            "aggregate":"SUM","measure":"lab.readings.amount","filters":[]}}
            """;
    private static final String COMPARE = RANK.replace("geo.zones.region","lab.readings.day")
            .replace("\"RANK\"", "\"DECREASE\",\"earlier\":\"2024-12\",\"later\":\"2025-03\"");

    private SqlGenerator.Candidate parse(String input) {
        return new StructuredSqlStrategy(null, validator).parse(input, new Context(access,List.of(),List.of()));
    }

    private ParameterizedQuery compile(String input, String question) {
        var candidate = parse(input);
        return validator.validatePlan(candidate.plan(), candidate.query(), access, question).query();
    }

    @Test
    void plansWithoutFixedQuestionPhrasesAndPreservesIdentityThroughBridges() {
        var result = compile(RANK,"Identify regional leaders, retaining all joint winners.");
        assertThat(result.sql()).contains("JOIN lab.devices ON lab.readings.device = lab.devices.id",
                "JOIN geo.zones ON lab.devices.area = geo.zones.id",
                "GROUP BY geo.zones.region, geo.zones.id, geo.zones.title",
                "DENSE_RANK()", "WHERE place = 1");
        assertThat(validator.validate(result, access).query()).isEqualTo(result);
        var monthly = compile(RANK.replace("RANK","MONTHLY_RANK").replace("geo.zones.region","lab.readings.day"),
                "Identify monthly leaders.");
        assertThat(monthly.sql()).contains("DATE_TRUNC('month', bucket)");
    }

    @Test
    void comparesTypedPeriodsAndRejectsConflicts() {
        var query = compile(COMPARE, "Compare December 2024 against March 2025, showing reductions.");
        assertThat(query.values()).containsEntry("stage_first", LocalDate.of(2024,12,1))
                .containsEntry("stage_last",LocalDate.of(2025,3,1));
        assertThat(query.sql()).contains("lab.readings.id", "earlier_total - later_total AS decrease");
        assertThatThrownBy(() -> compile(COMPARE,"Who rose from December 2024 to March 2025 in both months?"))
                .isInstanceOf(SqlCandidateException.class);
    }

    @Test
    void comparesFilteredCountsByParentDateAndKeepsBindingsOnRestore() {
        String input = COMPARE.replace("lab.readings.day", "lab.devices.installed")
                .replace("SUM", "COUNT").replace("lab.readings.amount", "lab.readings.id")
                .replace("\"parameters\":[]", "\"parameters\":[{\"name\":\"minimum\",\"value\":3,\"type\":\"NUMERIC\"}]")
                .replace("\"filters\":[]", "\"filters\":[{\"field\":\"lab.readings.amount\",\"operator\":\">\",\"parameter\":\"minimum\"}]");
        var query = compile(input, "Compare qualifying counts for December 2024 and March 2025");
        assertThat(query.sql()).contains("COUNT(lab.readings.id)", "WHERE lab.readings.amount > :minimum",
                "GROUP BY lab.devices.installed, geo.zones.id, geo.zones.title, lab.readings.id");
        assertThat(query.values()).containsOnlyKeys("minimum", "stage_first", "stage_last");
        assertThat(validator.validate(query, access).query()).isEqualTo(query);
        for (String aggregate : List.of("COUNT_DISTINCT", "AVG", "MIN"))
            assertThatThrownBy(() -> parse(input.replace("COUNT", aggregate))).isInstanceOf(SqlCandidateException.class);
        var lowest = compile(RANK.replace("RANK","MONTHLY_RANK_LOWEST").replace("SUM","COUNT")
                .replace("geo.zones.region","lab.devices.installed"), "Lowest monthly counts");
        assertThat(lowest.sql()).contains("ORDER BY measure ASC NULLS LAST");
    }

    @Test
    void groupingRetainsParameterTypeChecks() {
        String input = RANK.replace("RANK","GROUP")
                .replace("\"parameters\":[]","\"parameters\":[{\"name\":\"minimum\",\"value\":3,\"type\":\"NUMERIC\"}]")
                .replace("\"filters\":[]","\"filters\":[{\"field\":\"lab.readings.amount\",\"operator\":\">\",\"parameter\":\"minimum\"}]");
        var result = compile(input, "Report totals by zone");
        assertThat(result.sql()).contains("WHERE lab.readings.amount > :minimum","geo.zones.id").doesNotContain("WITH ");
        assertThatThrownBy(() -> compile(input.replace("NUMERIC","INTEGER"), "Report totals by zone"))
                .isInstanceOf(SqlCandidateException.class);
    }

    @Test
    void rejectsUnknownFieldsMixedContractsAndUnsupportedOperations() {
        for (String invalid : List.of(RANK.replace("RANK","CUSTOM"), RANK.replace("SUM","SUM(1)"),
                RANK.replace("amount","secret"), RANK.replace("amount","amount) FROM lab.readings"),
                RANK.replace("amount","day"), RANK.replace("null,", "\"SELECT 1\","),
                RANK.replace("\"filters\"", "\"limit\":1,\"filters\""),
                RANK.replace("geo.zones.region","geo.zones.title"), COMPARE.replace("2024","2026"),
                COMPARE.replace("2025-03","2025-13")))
            assertThatThrownBy(() -> compile(invalid, "Report totals")).isInstanceOf(ApiException.class);
    }

    @Test
    void distinguishesParentEntitiesFromExplicitSharedAttributes() {
        var scoped = new Access(null, access.columns(), access.joins(), access.primaryKeys(),
                Map.of("lab.devices", "Device", "geo.zones", "Zone", "geo.zones.title", "Zone title"));
        var candidate = parse(RANK.replace("RANK", "GROUP").replace("\"geo.zones.title\"", "null")
                .replace("geo.zones.region", "geo.zones.title"));
        var entity = validator.validatePlan(candidate.plan(), candidate.query(), scoped, "Totals by device zone");
        assertThat(entity.completedEntityKey()).isTrue();
        assertThat(entity.query().sql()).endsWith("GROUP BY geo.zones.title, zones.id");
        for (String attribute : List.of("Totals by device zone title", "Totals by zone title", "Totals by title"))
            assertThat(validator.validatePlan(candidate.plan(), candidate.query(), scoped, attribute).query())
                    .isEqualTo(candidate.query());
    }

    @Test
    void preservesCompositeEntityKeysAndSkipsUnrelatedTables() {
        var columns = new HashMap<>(access.columns());
        var links = new ArrayList<>(access.joins());
        for (int i = 0; i < 1500; i++) {
            String table = "generated.node_" + i;
            columns.put(table, Map.of("id", "int4"));
            links.add(new SchemaLink("lab.readings", table, "device", "id"));
        }
        var large = new Access(null, columns, links, Map.of(), Map.of(),
                Map.of("geo.zones", List.of("region", "id")), Map.of());
        var plan = parse(RANK.replace("RANK", "GROUP")).plan();
        var query = new ParameterizedQuery(plan.sql(large), Map.of(), Map.of());
        assertThat(validator.validatePlan(plan, query, large, "Totals by zone").query().sql())
                .startsWith("SELECT geo.zones.region, geo.zones.id, geo.zones.title, SUM(")
                .endsWith("GROUP BY geo.zones.region, geo.zones.id, geo.zones.title")
                .doesNotContain("generated.");
    }

    @Test
    void compilesPositiveCountsWithNullFiltersAndRechecksBindings() {
        String request = """
                {"status":"SUCCESS","sql":null,"clarification":null,
                "parameters":[{"name":"minimum","type":"BIGINT","value":2}],
                "plan":{"operation":"GROUP","entity":"geo.zones.title","dimensions":[],"aggregate":"COUNT",
                "measure":"lab.readings.id","filters":[{"field":"lab.readings.day","operator":"IS_NULL"}],
                "having":{"operator":">=","parameter":"minimum"}}}
                """;
        String question = "Which zones have at least two readings without dates?";
        var query = compile(request, question);
        assertThat(query.sql()).contains("JOIN lab.devices", "JOIN geo.zones",
                "WHERE lab.readings.day IS NULL GROUP BY geo.zones.id, geo.zones.title HAVING COUNT(lab.readings.id) >= :minimum");
        assertThat(query.values()).containsOnlyKeys("minimum").containsEntry("minimum", 2L);
        assertThat(validator.validate(query, access).query()).isEqualTo(query);
        assertThat(compile(request.replace("IS_NULL","IS_NOT_NULL"), question).sql()).contains("IS NOT NULL");
        for (var invalid : List.of(request.replace("BIGINT","INTEGER"), request.replace(":2}",":0}"),
                request.replace("IS_NULL\"", "IS_NULL\",\"parameter\":\"minimum\""),
                request.replace(">=", "<="), request.replace("lab.readings.day", "lab.readings.secret")))
            assertThatThrownBy(() -> compile(invalid, question)).isInstanceOf(SqlCandidateException.class);
    }

    @Test
    void movesOnlyProvenPositiveChildCountFiltersAndRevalidates() {
        String sql = "SELECT d.id, COUNT(r.id) AS n FROM lab.devices d LEFT JOIN lab.readings r"
                + " ON r.device = d.id AND r.day IS NULL GROUP BY d.id HAVING COUNT(r.id) >= :minimum";
        var query = new ParameterizedQuery(sql, Map.of("minimum",2), Map.of("minimum","BIGINT"));
        assertThatThrownBy(() -> validator.validate(query, access)).isInstanceOf(SqlCandidateException.class);
        var checked = validator.validateForQuestion(query, access, "Counts per device");
        assertThat(checked.movedCountFilter()).isTrue();
        assertThat(checked.query().sql()).contains("INNER JOIN lab.readings r ON r.device = d.id WHERE r.day IS NULL");
        assertThat(validator.validate(checked.query(), access).query()).isEqualTo(checked.query());
        assertThat(validator.parameterize(sql.replace(":minimum","2"), access).sql()).contains("WHERE r.day IS NULL");
        for (String invalid : List.of(sql.replace("r.device", "r.id"), sql.replace("r.day", "r.secret"),
                sql.replace("COUNT(r.id)", "COUNT(*)"), sql.replace(">=", "<="),
                sql.replace("r.day", "d.area"), sql.replace(" AND ", " OR ")))
            assertThatThrownBy(() -> validator.validateForQuestion(new ParameterizedQuery(invalid, query.values(),
                    query.types()), access, "Counts per device")).isInstanceOf(SqlCandidateException.class);
        assertThatThrownBy(() -> validator.validateForQuestion(new ParameterizedQuery(sql, Map.of("minimum",0),
                query.types()), access, "Counts per device")).isInstanceOf(SqlCandidateException.class);
    }

    @Test
    void rejectsPlansThatCannotRepresentGroupCutoffs() {
        assertThatThrownBy(() -> compile(RANK.replace("RANK", "GROUP"), "Which zones have at least two readings?"))
                .isInstanceOfSatisfying(SqlCandidateException.class,
                        e -> assertThat(e.reason).isEqualTo(SqlCandidateException.Reason.HAVING));
    }

    @Test
    void onlyApprovedExactMatchesCanRestoreAStageForUnrecognizedWording() {
        String question = "Identify regional leaders, retaining all joint winners.";
        var query = compile(RANK, question);
        assertThat(validator.validateExactMatch(query, access, question).query()).isEqualTo(query);
        assertThatThrownBy(() -> validator.validateForQuestion(query, access, question))
                .isInstanceOf(SqlCandidateException.class);
        assertThatThrownBy(() -> validator.validateExactMatch(query, access.restrict(Set.of("lab.readings")), question))
                .isInstanceOf(SqlCandidateException.class);
    }

    @Test
    void rejectsRevokedOrAmbiguousPathsBeforeExecution() {
        var candidate = parse(RANK);
        var links = new ArrayList<>(access.joins());
        links.add(new SchemaLink("lab.devices","geo.zones","backup","id"));
        var ambiguous = new Access(null,access.columns(),links,access.primaryKeys());
        assertThatThrownBy(() -> validator.validatePlan(candidate.plan(),candidate.query(),ambiguous,"Rank"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.reasonCode).isEqualTo("AMBIGUOUS_RELATIONSHIP"));
        var revoked = access.restrict(Set.of("lab.readings","geo.zones"));
        assertThatThrownBy(() -> validator.validatePlan(candidate.plan(),candidate.query(),revoked,"Rank"))
                .isInstanceOf(SqlCandidateException.class);
    }
}
