package com.nl2query.query_engine.execution;

import static org.assertj.core.api.Assertions.*;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.schema.CategoryCatalog.Domain;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;
import com.nl2query.query_engine.schema.SchemaLink;
import java.util.*;
import org.junit.jupiter.api.Test;

class CategoryAndIdentityTest {
    private final SqlValidator validator = new SqlValidator();
    private final Access access = new Access(null,
            Map.of("lab.teams", Map.of("id","int4","title","text","tier","tier_enum","market","text"),
                    "lab.events", Map.of("team","int4","stage","varchar","period","int4","seq","int4")),
            List.of(new SchemaLink("lab.events","lab.teams","team","id")),
            Map.of("lab.teams","id"), Map.of(), Map.of("lab.events",List.of("period","seq")),
            Map.of("lab.teams.tier", new Domain(Set.of("Low","LOW","High"), true),
                    "lab.teams.market",new Domain(Set.of("east","west"),false),
                    "lab.events.stage",new Domain(Set.of("EAST","WEST"),false)));

    private SqlValidator.ValidatedQuery validate(String sql, String value) {
        return validator.validate(new ParameterizedQuery(sql, Map.of("p",value), Map.of("p","VARCHAR")), access);
    }

    @Test
    void rawNamedAndLookupBindingsUseOnlyTheirOwnColumn() {
        var raw = validator.parameterize("SELECT team FROM lab.events WHERE stage = 'east'", access);
        assertThat(validator.validate(raw, access).query().values()).containsValue("EAST");
        String sql = "SELECT id FROM lab.teams WHERE market = :p";
        assertThat(validate(sql,"EAST").query().values()).containsEntry("p","east");
        assertThat(validate("SELECT id FROM lab.teams WHERE title = :p","EaSt").query().values()).containsEntry("p","EaSt");
        var nested = validate("SELECT id FROM lab.teams WHERE id IN (SELECT team FROM lab.events WHERE stage = :p)","East");
        assertThat(nested.query().values()).containsEntry("p","EAST");
        assertThatThrownBy(() -> validate(sql + " AND title = :p","EAST")).isInstanceOf(SqlCandidateException.class);
        assertThat(access.restrict(Set.of("lab.events")).categories()).containsOnlyKeys("lab.events.stage");
    }

    @Test
    void enumPrefersExactThenUniqueAndOtherwiseClarifies() {
        String sql = "SELECT id FROM lab.teams WHERE tier = :p";
        assertThat(validate(sql,"Low").query().values()).containsEntry("p","Low");
        var result = validate(sql,"HIGH");
        assertThat(result.query().values()).containsEntry("p","High");
        assertThat(result.query().bindings(result.enumParameters).getSqlType("p")).isEqualTo(java.sql.Types.OTHER);
        for (String value : List.of("low","unknown"))
            assertThatThrownBy(() -> validate(sql,value)).isInstanceOfSatisfying(ApiException.class,
                    e -> assertThat(e.code).isEqualTo("CLARIFICATION_REQUIRED"));
    }

    @Test
    void completesCompositeKeysWithoutChangingAttributeOrRangeFilters() {
        var grouped = new ParameterizedQuery("SELECT t.title, COUNT(*) FROM lab.teams t JOIN lab.events e"
                + " ON e.team = t.id GROUP BY t.title", Map.of(),Map.of());
        var composite = new Access(null, access.columns(), access.joins(), Map.of(),
                Map.of("lab.teams","team"), Map.of("lab.teams", List.of("id","market")), access.categories());
        var query = validator.validateForQuestion(grouped, composite, "Count events per team").query();
        assertThat(query.sql()).endsWith("GROUP BY t.title, t.id, t.market");
        assertThat(validator.validateForQuestion(grouped, composite, "Count events per team title").query())
                .isEqualTo(grouped);
        assertThat(validate("SELECT id FROM lab.teams WHERE market > :p", "D").query().values())
                .containsEntry("p","D");
    }

    @Test
    void distinguishesEntityFromSharedAttributeAcrossDimensions() {
        var scoped = new Access(null, access.columns(), access.joins(), access.primaryKeys(), Map.of("lab.teams","team"));
        var query = new ParameterizedQuery("SELECT t.title, e.period, COUNT(*) FROM lab.teams t JOIN lab.events e"
                + " ON e.team = t.id GROUP BY t.title, e.period", Map.of(), Map.of());
        assertThat(validator.validateForQuestion(query, scoped, "Count events by team and period").query().sql())
                .contains("COUNT(*), t.id FROM").endsWith("GROUP BY t.title, e.period, t.id");
        for (String question : List.of("Count events by team title and period", "Which teams? Group by title instead"))
            assertThat(validator.validateForQuestion(query, scoped, question).query()).isEqualTo(query);
        var single = new ParameterizedQuery("SELECT title, COUNT(*) FROM lab.teams GROUP BY title", Map.of(), Map.of());
        assertThat(validator.validateForQuestion(single, scoped, "Count per team").query().sql())
                .endsWith("GROUP BY title, teams.id");
    }

    @Test
    void completesTwoNamedParentsAndDisambiguatesKeyLabels() {
        var columns = new HashMap<>(access.columns());
        columns.put("lab.rounds", Map.of("id","int4","label","text"));
        var links = new ArrayList<>(access.joins());
        links.add(new SchemaLink("lab.events","lab.rounds","period","id"));
        var keys = Map.of("lab.teams","id","lab.rounds","id");
        var scoped = new Access(null, columns, links, keys, Map.of("lab.teams","team","lab.rounds","round"));
        var q = new ParameterizedQuery("SELECT t.title, r.label, COUNT(*) FROM lab.events e"
                + " JOIN lab.teams t ON e.team = t.id JOIN lab.rounds r ON e.period = r.id"
                + " GROUP BY t.title, r.label", Map.of(), Map.of());
        assertThat(validator.validateForQuestion(q, scoped, "Count per team per round").query().sql())
                .contains("t.id, r.id AS entity_key_1").endsWith("GROUP BY t.title, r.label, t.id, r.id");
        var ambiguous = new Access(null, columns, links, keys, Map.of("lab.teams","group","lab.rounds","group"));
        assertThat(validator.validateForQuestion(q, ambiguous, "Count per group").query()).isEqualTo(q);
    }

    @Test
    void completesOnlyEntityGroupsAndRevalidates() {
        var q = new ParameterizedQuery("SELECT t.title, e.period, COUNT(*) FROM lab.teams t JOIN lab.events e"
                + " ON e.team = t.id GROUP BY t.title, e.period", Map.of(),Map.of());
        var result = validator.validateForQuestion(q, access, "Which teams participated each period?");
        assertThat(result.query().sql()).contains("GROUP BY t.title, e.period, t.id");
        assertThat(validator.validateForQuestion(q, access,"Count events by title and period").query()).isEqualTo(q);
        assertThatThrownBy(() -> validator.validateForQuestion(q,access.restrict(Set.of("lab.events")),"Which teams?"))
                .isInstanceOf(SqlCandidateException.class);
        assertThatThrownBy(() -> validator.validate(new ParameterizedQuery(
                "SELECT COUNT(DISTINCT seq) FROM lab.events",Map.of(),Map.of()),access))
                .isInstanceOf(SqlCandidateException.class);
    }
}
