package com.nl2query.query_engine.execution;

import com.nl2query.query_engine.config.QueryEngineProperties.*;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.util.*;

import static org.assertj.core.api.Assertions.*;

class SqlBudgetTest {
    @Test
    void bindsExistingConfigurationsAndRejectsUnsafeOverrides() {
        var binder = new Binder(new MapConfigurationPropertySource(Map.of(
                "execution.max-rows", "1000", "execution.statement-timeout-ms", "3000",
                "retrieval.top-k", "7", "retrieval.max-context-chars", "10000")));
        assertThat(binder.bind("execution", Execution.class).get()).isEqualTo(new Execution(1000, 3000));
        assertThat(binder.bind("retrieval", Retrieval.class).get().maxOptionalTables()).isEqualTo(7);
        assertThatIllegalArgumentException().isThrownBy(() -> new SqlBudget(4001, 300, 24));
        assertThatIllegalArgumentException().isThrownBy(() -> new Execution(1, 1, -1, SqlBudget.DEFAULT));
        assertThatIllegalArgumentException().isThrownBy(() -> new Retrieval(7, 10000, 6, -1));
    }

    @Test
    void appliesTheSameBudgetToGeneratedRawAndStoredSql() {
        var access = new Access(null, Map.of("lab.samples", Map.of("id","int4")), List.of(), Map.of());
        var sql = "SELECT COUNT(id), MAX(id) FROM lab.samples";
        var query = new ParameterizedQuery(sql, Map.of(), Map.of());
        new SqlValidator(new SqlBudget(sql.length(), 5, 2)).validate(query, access);
        for (var budget : List.of(new SqlBudget(sql.length()-1, 5, 2), new SqlBudget(100, 4, 2),
                new SqlBudget(100, 5, 1))) {
            var validator = new SqlValidator(budget);
            assertThatThrownBy(() -> validator.validate(query, access)).isInstanceOf(SqlCandidateException.class);
            assertThatThrownBy(() -> validator.parameterize(sql, access)).isInstanceOf(SqlCandidateException.class);
            assertThatThrownBy(() -> validator.tablesForStoredQuery(query)).isInstanceOf(SqlCandidateException.class);
        }
    }
}
