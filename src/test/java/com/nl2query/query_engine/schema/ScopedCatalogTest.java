package com.nl2query.query_engine.schema;

import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.retrieval.QueryContextRetriever;
import com.nl2query.query_engine.execution.ParameterizedQuery;
import com.nl2query.query_engine.execution.SqlCandidateException;
import com.nl2query.query_engine.execution.SqlValidator;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Version;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Uses only connection-local PostgreSQL tables. No schema installation or model required. */
@EnabledIfEnvironmentVariable(named = "NL2SQL_CATALOG_TEST_URL", matches = "jdbc:postgresql:.*")
class ScopedCatalogTest {
    @Test
    void scopesLargeCatalogAndObservesRevocationsAndNewVersions() throws Exception {
        var env = System.getenv();
        try (var source = new SingleConnectionDataSource(env.get("NL2SQL_CATALOG_TEST_URL"),
                env.getOrDefault("PGUSER", "postgres"), env.getOrDefault("PGPASSWORD", ""), true)) {
            var connection = source.getConnection();
            connection.setAutoCommit(false);
            try {
                var db = new JdbcTemplate(source);
                db.execute("SET LOCAL search_path = pg_temp, pg_catalog");
                db.execute("""
                        CREATE TEMP TABLE schema_catalog (table_id uuid primary key, schema_name text,
                            physical_name text, logical_name text, schema_version bigint, is_queryable boolean);
                        CREATE TEMP TABLE column_catalog (column_id bigserial, table_id uuid, column_name text,
                            logical_name text, data_type text, ordinal_position int, is_primary_key boolean,
                            is_queryable boolean, is_sensitive boolean, primary key(table_id, column_name));
                        CREATE TEMP TABLE schema_relationship (source_table_id uuid, target_table_id uuid,
                            join_columns jsonb, is_approved boolean);
                        CREATE TEMP TABLE node_1 (id int, state text CHECK (state IN ('OPEN','CLOSED')));
                        """);
                var settings = mock(QueryEngineProperties.class, RETURNS_DEEP_STUBS);
                var catalog = new SchemaCatalogRepository(db, settings,
                        new CategoryCatalog(db, new CategoryCatalog.Settings(List.of())));
                var version = new Version(1, 1, "local");
                assertThat(catalog.scope(version).isEmpty()).isTrue();
                db.execute("""
                        INSERT INTO schema_catalog
                        SELECT gen_random_uuid(), nspname, 'node_'||i, 'Node '||i, 1, true
                        FROM pg_namespace CROSS JOIN generate_series(1,1500) i WHERE oid=pg_my_temp_schema();
                        INSERT INTO column_catalog(table_id,column_name,data_type,ordinal_position,is_primary_key,
                            is_queryable,is_sensitive)
                        SELECT table_id, CASE i WHEN 1 THEN 'id' WHEN 2 THEN 'state' ELSE 'field_'||i END,
                            CASE WHEN i=2 THEN 'text' ELSE 'int4' END, i, i=1,true,false
                        FROM schema_catalog CROSS JOIN generate_series(1,20) i;
                        INSERT INTO schema_relationship
                        SELECT a.table_id,b.table_id,'[{"sourceColumn":"field_3","targetColumn":"id"}]',true
                        FROM schema_catalog a JOIN schema_catalog b
                        ON b.physical_name='node_'||(substring(a.physical_name from 6)::integer+1);
                        """);
                String prefix = db.queryForObject("SELECT nspname||'.node_' FROM pg_namespace WHERE oid=pg_my_temp_schema()", String.class);
                String first = prefix + 1, second = prefix + 2;
                var scope = catalog.scope(version);
                assertThat(catalog.scope(version)).isSameAs(scope);
                assertThat(scope.contains(prefix + 1500)).isTrue();
                assertThat(scope.adjacent(Set.of(first))).containsExactly(new SchemaLink(first,second,"field_3","id"));
                var pair = Set.of(first, second);
                var access = scope.restrict(pair);
                assertThat(access.columns()).containsOnlyKeys(first, second);
                assertThat(access.columns().get(first)).hasSize(20);
                assertThat(access.joins()).hasSize(1);
                assertThat(access.categories().get(first+".state").resolve("open")).contains("OPEN");

                var validator = new SqlValidator();
                var query = new ParameterizedQuery("SELECT a.id FROM " + first + " a JOIN " + second
                        + " b ON a.field_3 = b.id", Map.of(), Map.of());
                var restored = scope.restrict(validator.tablesForStoredQuery(query));
                assertThat(validator.validate(query, restored).tables()).isEqualTo(pair);
                var lookup = new ParameterizedQuery("SELECT id FROM " + first
                        + " WHERE field_3 IN (SELECT id FROM " + second + " WHERE state = :flag)",
                        Map.of("flag","ANY"), Map.of("flag","VARCHAR"));
                assertThat(validator.tablesForStoredQuery(lookup)).isEqualTo(pair);
                assertThat(validator.validate(lookup, scope.restrict(validator.tablesForStoredQuery(lookup))).tables())
                        .isEqualTo(pair);
                var grouped = new ParameterizedQuery("SELECT b.state, b.id, b.field_4, COUNT(a.id) FROM "
                        + first + " a JOIN " + second + " b ON a.field_3 = b.id GROUP BY b.state, b.id, b.field_4",
                        Map.of(), Map.of());
                var staged = validator.validateForQuestion(grouped, access,
                        "For each state which node has the most records? Include ties.").query();
                assertThat(validator.tablesForStoredQuery(staged)).isEqualTo(pair);
                assertThat(validator.validate(staged, scope.restrict(validator.tablesForStoredQuery(staged))).staged())
                        .isTrue();
                checkPaths(db, settings, scope, prefix);
                db.update("""
                        UPDATE pg_temp.schema_relationship SET join_columns =
                        '[{"sourceColumn":"field_4","targetColumn":"field_5"},{"sourceColumn":"field_3","targetColumn":"id"}]'
                        WHERE source_table_id IN (SELECT table_id FROM pg_temp.schema_catalog WHERE physical_name='node_1')
                        """);
                var composite = scope.restrict(pair);
                assertThat(composite.joins()).singleElement().satisfies(link ->
                        assertThat(link.expression()).isEqualTo(first + ".field_4 = " + second + ".field_5 AND "
                                + first + ".field_3 = " + second + ".id"));
                var full = new ParameterizedQuery(query.sql() + " AND b.field_5 = a.field_4", Map.of(), Map.of());
                assertThat(validator.validate(full, composite).tables()).isEqualTo(pair);
                assertThatThrownBy(() -> validator.validate(query, composite)).isInstanceOf(SqlCandidateException.class);
                for (String extra : List.of(" AND b.id = a.field_3", " AND a.field_6 = b.field_6", " OR a.id = b.id"))
                    assertThatThrownBy(() -> validator.validate(new ParameterizedQuery(full.sql() + extra,
                            Map.of(), Map.of()), composite)).isInstanceOf(SqlCandidateException.class);
                assertThatThrownBy(() -> validator.validate(lookup, composite)).isInstanceOf(SqlCandidateException.class);
                db.update("UPDATE pg_temp.schema_relationship SET is_approved=false");
                assertThat(scope.adjacent(pair)).isEmpty();
                assertThat(scope.restrict(pair).joins()).isEmpty();
                db.update("UPDATE pg_temp.schema_relationship SET is_approved=true");
                db.execute("ALTER TABLE pg_temp.node_1 DROP CONSTRAINT node_1_state_check");
                db.update("UPDATE pg_temp.column_catalog SET is_sensitive=true WHERE column_name='field_3'");
                var changed = scope.restrict(pair);
                assertThat(changed.categories()).isEmpty();
                assertThat(changed.columns().get(first)).doesNotContainKey("field_3");
                assertThat(changed.joins()).isEmpty();
                assertThatThrownBy(() -> validator.validate(full, changed)).isInstanceOf(SqlCandidateException.class);
                assertThat(scope.adjacent(pair)).isEmpty();
                assertThatThrownBy(() -> validator.validate(query, changed)).isInstanceOf(SqlCandidateException.class);

                assertThat(catalog.scope(new Version(1, 2, "local"))).isNotSameAs(scope);
                db.update("INSERT INTO pg_temp.schema_catalog VALUES(gen_random_uuid(),'other','added',NULL,2,true)");
                var next = catalog.scope(new Version(2, 2, "local"));
                assertThat(next.contains(first)).isFalse();
                assertThat(next.contains("other.added")).isTrue();
                assertThat(next.restrict(pair).isEmpty()).isTrue();
            } finally {
                connection.rollback();
            }
        }
    }

    // Both verified aliases must survive a vector limit of one. Bridge tables do not
    // activate their default rules, and losing an approved edge disconnects the domains.
    private void checkPaths(JdbcTemplate db, QueryEngineProperties settings, SchemaCatalogRepository.Scope scope,
            String prefix) {
        db.execute("""
                SET LOCAL search_path = pg_temp, pg_catalog, public;
                ALTER TABLE pg_temp.schema_catalog ADD COLUMN business_domain text;
                UPDATE pg_temp.schema_catalog SET business_domain = physical_name;
                CREATE TEMP TABLE schema_embeddings AS
                    SELECT table_id,gen_random_uuid() AS chunk_id,true AS is_active,schema_version,
                           'local' AS embedding_model_version, 'TABLE' AS chunk_type, '[1,0,0]'::vector AS embedding
                    FROM pg_temp.schema_catalog;
                CREATE TEMP TABLE schema_alias AS
                    SELECT table_id,physical_name AS alias_name,true AS is_verified,'TABLE' AS alias_type
                    FROM pg_temp.schema_catalog;
                CREATE TEMP TABLE business_rule(rule_key text, definition text, multiplier numeric,
                    required_columns text[], is_approved boolean, applies_to text[], phrases text[], priority int);
                """);
        db.update("""
                INSERT INTO pg_temp.business_rule VALUES
                ('anchor','Selected',NULL,ARRAY[?],true,ARRAY[?],'{}',1),
                ('bridge','Unrelated',NULL,'{}',true,ARRAY[?],'{}',1)
                """, prefix+"5.state", prefix+"1", prefix+"5");
        when(settings.retrieval()).thenReturn(new QueryEngineProperties.Retrieval(1,10000,6));
        var retriever = new QueryContextRetriever(db,settings,new SqlValidator(),null);
        var context = retriever.retrieve("node_1 and node_9", "[1,0,0]", scope, false);
        assertThat(context.requiredTables()).hasSize(9).contains(prefix+"1",prefix+"5",prefix+"9");
        assertThat(context.access().columns()).hasSizeLessThanOrEqualTo(10);
        assertThat(context.definitions()).containsExactly("Selected");
        var implicit = retriever.retrieve("node_1", "[1,0,0]", scope, false);
        assertThat(implicit.requiredTables()).containsExactlyInAnyOrder(prefix+"1", prefix+"2", prefix+"3", prefix+"4", prefix+"5");
        assertThat(implicit.definitions()).containsExactly("Selected");
        db.update("UPDATE pg_temp.schema_relationship SET is_approved=false WHERE source_table_id IN "
                + "(SELECT table_id FROM pg_temp.schema_catalog WHERE physical_name='node_5')");
        assertThatThrownBy(() -> retriever.retrieve("node_1 and node_9", "[1,0,0]", scope, false))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.reasonCode).isEqualTo("UNRELATED_DOMAINS"));
    }
}
