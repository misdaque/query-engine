package com.nl2query.query_engine.schema;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.nl2query.query_engine.audit.QueryAuditService;
import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.execution.ParameterizedQuery;
import com.nl2query.query_engine.execution.SqlValidator;
import com.nl2query.query_engine.model.EmbeddingService;
import com.nl2query.query_engine.retrieval.QueryContextRetriever;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.json.JsonMapper;

import java.util.*;

/** Uses only the disposable databases from db/verify.sh. No model client is created. */
@EnabledIfEnvironmentVariable(named = "NLTEST_SUFFIX", matches = "[a-z0-9]{6,16}")
class SchemaDiscoveryTest {
    private SingleConnectionDataSource testPool(String prefix) {
        var env = System.getenv();
        return new SingleConnectionDataSource(
                "jdbc:postgresql://localhost:5432/nltest_" + prefix + "_" + env.get("NLTEST_SUFFIX"),
                env.getOrDefault("PGUSER", "postgres"), env.getOrDefault("PGPASSWORD", ""), true);
    }

    @Test
    void discoversAThousandTablesWithoutRegistrationOrModelCalls() throws Exception {
        try (var business = testPool("b")) {
            business.getConnection().setAutoCommit(false);
            var ddl = new JdbcTemplate(business);
            try {
                ddl.execute("CREATE SCHEMA scale_test");
                ddl.execute("""
                        DO $$
                        BEGIN
                            FOR n IN 1..1000 LOOP
                                EXECUTE format('CREATE TABLE scale_test.entry_%s (id bigint, label text)', n);
                            END LOOP;
                        END $$
                        """);
                var snapshot = new SchemaIngestionService(business, null).extract();
                assertThat(snapshot.chunks().stream()
                        .filter(chunk -> chunk.table().startsWith("scale_test."))).hasSize(1000);
            } finally {
                business.getConnection().rollback();
            }
        }
    }

    @Test
    void catalogTracksChangesWithoutJavaRegistration() throws Exception {
        try (var business = testPool("b"); var knowledge = testPool("k")) {
            business.getConnection().setAutoCommit(false);
            var ddl = new JdbcTemplate(business);
            var discovery = new SchemaIngestionService(business, new ClassPathResource("demo-vocabulary.properties"));
            var db = new JdbcTemplate(knowledge);
            var tx = new JdbcTransactionManager(knowledge);
            var config = mock(QueryEngineProperties.class);
            when(config.embedding()).thenReturn(new QueryEngineProperties.Embedding(
                    QueryEngineProperties.Protocol.OPENAI_COMPATIBLE, "local", "", "fixture",
                    java.time.Duration.ofSeconds(1), "v1", 1536, true, "", ""));
            when(config.retrieval()).thenReturn(new QueryEngineProperties.Retrieval(10, 10000, 6));
            when(config.semanticCache()).thenReturn(new QueryEngineProperties.Semantic(true, true, 3, 0.90, 0.80));
            var retrieval = new QueryContextRetriever(
                    db, config, new SqlValidator(), mock(QueryAuditService.class));
            var catalog = new SchemaCatalogRepository(db, config);
            var vectors = mock(EmbeddingService.class);
            String fixture = "[1" + ",0".repeat(1535) + "]";
            when(vectors.batch(anyList())).thenAnswer(invocation -> {
                List<String> texts = invocation.getArgument(0);
                assertThat(texts).hasSizeLessThanOrEqualTo(32);
                return Collections.nCopies(texts.size(), fixture);
            });
            var sync = new SchemaSynchronizationService(db, tx, discovery, vectors, config, new JsonMapper());
            try {
                ddl.execute("CREATE SCHEMA billing");
                ddl.execute("CREATE TABLE billing.buyers (name text, id bigint PRIMARY KEY)");
                ddl.execute("CREATE TABLE billing.invoices (buyer_id bigint REFERENCES billing.buyers(id), total numeric)");
                ddl.execute("CREATE TABLE public.receipts (payer bigint REFERENCES billing.buyers(id))");
                ddl.execute("CREATE TABLE billing.pairs (a int, b int, PRIMARY KEY(a,b))");
                ddl.execute("CREATE TABLE billing.details (a int, b int, FOREIGN KEY(a,b) REFERENCES billing.pairs)");
                ddl.execute("COMMENT ON COLUMN billing.invoices.total IS 'Invoice amount'");
                ddl.execute("CREATE TEMP TABLE invisible (id integer)");
                ddl.execute("INSERT INTO billing.buyers VALUES ('private row value', 1)");
                var snapshot = discovery.extract();
                assertThat(snapshot.toString()).contains("Invoice amount", "staff members")
                        .doesNotContain("private row value", "invisible", "pg_catalog.", "information_schema.");
                assertThat(snapshot).isEqualTo(discovery.extract());

                // Roll back the publication even if this test shares the DB with the API suite.
                new TransactionTemplate(tx).executeWithoutResult(status -> {
                    status.setRollbackOnly();
                    var report = sync.sync();
                    assertThat(sync.sync().unchanged()).isTrue();
                    var original = catalog.access(catalog.version());
                    // Simulate an existing installation, then swap only the embedding model.
                    var first = config.embedding();
                    db.update("update schema_version set schema_fingerprint=? where status='ACTIVE'",
                            SchemaIngestionService.hash(snapshot.toString() + first.identity()));
                    when(config.embedding()).thenReturn(new QueryEngineProperties.Embedding(
                            first.provider(), first.url(), "", "another-model", first.timeout(),
                            "v1", first.dimensions(), true, "", ""));
                    var second = new SchemaSynchronizationService(db, tx, discovery, vectors, config, new JsonMapper());
                    var otherCatalog = new SchemaCatalogRepository(db, config);
                    assertThatThrownBy(() -> retrieval.retrieve("Show invoices", fixture,
                            otherCatalog.access(otherCatalog.version()), false)).isInstanceOf(ApiException.class);
                    var indexed = second.sync();
                    assertThat(indexed.schemaVersion()).isEqualTo(report.schemaVersion());
                    assertThat(indexed.unchanged()).isFalse();
                    assertThat(second.sync().unchanged()).isTrue();
                    assertThat(sync.sync().unchanged()).isTrue();
                    assertThat(retrieval.retrieve("Show invoices", fixture,
                            otherCatalog.access(otherCatalog.version()), false).access().columns())
                            .containsKey("billing.invoices");
                    when(config.embedding()).thenReturn(first);
                    assertThat(original.primaryKey("billing.buyers")).contains("id");
                    assertThat(original.primaryKey("billing.invoices")).isEmpty();
                    assertThat(original.primaryKey("billing.pairs")).isEmpty();
                    assertThat(original.joins()).noneMatch(link -> link.source().equals("billing.details"));
                    assertThat(original.joins()).contains(
                            new SchemaLink("billing.invoices", "billing.buyers", "buyer_id", "id"));
                    assertThat(db.queryForObject("select count(*) from business_metric where schema_version=?",
                            Integer.class, report.schemaVersion())).isZero();
                    assertThat(retrieval.retrieve("Show invoices and receipts", fixture, original, true)
                            .access().columns()).containsOnlyKeys("billing.buyers", "billing.invoices", "public.receipts");
                    assertThat(retrieval.retrieve("Count staff members", fixture, original, true)
                            .access().columns()).containsKey("hr.employee123");
                    assertThatThrownBy(() -> retrieval.retrieve("Show students and invoices", fixture, original, true))
                            .isInstanceOfSatisfying(ApiException.class,
                                    e -> assertThat(e.code).isEqualTo("CLARIFICATION_REQUIRED"));
                    var query = new ParameterizedQuery(
                            "SELECT b.name FROM billing.buyers b JOIN billing.invoices i ON i.buyer_id = b.id",
                            Map.of(), Map.of());
                    assertThat(new SqlValidator().validate(query, original)).isNotNull();

                    checkRuleSelection(db, retrieval, catalog, fixture);
                    clearInvocations(vectors);
                    ddl.execute("ALTER TABLE billing.buyers RENAME COLUMN name TO display_name");
                    ddl.execute("ALTER TABLE billing.buyers ADD COLUMN city text");
                    assertThat(sync.sync().schemaVersion()).isGreaterThan(report.schemaVersion());
                    verify(vectors).batch(argThat(batch -> batch.size() == 1));
                    var changed = catalog.access(catalog.version());
                    assertThat(changed.columns().get("billing.buyers"))
                            .containsKeys("display_name", "city").doesNotContainKey("name");
                    assertThatThrownBy(() -> new SqlValidator().validate(query, changed))
                            .isInstanceOf(ApiException.class);
                    ddl.execute("DROP TABLE billing.invoices");
                    ddl.execute("ALTER TABLE academic.marks DROP COLUMN marks_obtained");
                    sync.sync();
                    var last = catalog.access(catalog.version());
                    assertThat(last.columns()).doesNotContainKey("billing.invoices");
                    assertThat(last.joins()).noneMatch(link -> link.source().equals("billing.invoices"));
                    assertThat(last.columns().get("academic.marks")).doesNotContainKey("marks_obtained");
                });
            } finally {
                business.getConnection().rollback();
            }
        }
    }

    private void checkRuleSelection(JdbcTemplate db, QueryContextRetriever retrieval,
            SchemaCatalogRepository catalog, String vector) {
        var scope = catalog.access(catalog.version());
        assertThat(retrieval.retrieve("List students in physics", vector, scope, false).definitions())
                .singleElement().asString().contains("Student lists");
        assertThat(retrieval.retrieve("Students in CS, above 80%", vector, scope, false).definitions())
                .anyMatch(d -> d.contains("Computer Science"))
                .anyMatch(d -> d.contains("Raw marks"))
                .noneMatch(d -> d.contains("Average marks"));
        assertThat(retrieval.retrieve("Total sales value of delivered orders", vector, scope, true).definitions())
                .hasSize(2).allMatch(d -> d.contains("DELIVERED") || d.contains("line_total"));
        assertThat(retrieval.retrieve("Count loans by branch", vector, scope, false).definitions())
                .singleElement().asString().contains("checkout");
        assertThat(retrieval.retrieve("Count books", vector, scope, false).definitions()).isEmpty();

        // Unrelated or unmatched definitions must not occupy the prompt.
        db.update("""
                insert into business_rule(rule_key, applies_to, phrases, definition, is_approved)
                select 'rule-' || n, array['billing.invoices'], array['period ' || n], 'Period ' || n, true
                from generate_series(1,1000) n
                """);
        db.update("""
                insert into business_rule(rule_key, applies_to, required_columns, definition, is_approved)
                values ('hidden', '{billing.invoices}', '{billing.invoices.hidden}', 'Hidden', true),
                       ('neighbor', '{billing.buyers}', '{}', 'Adjacent table', true)
                """);
        var version = catalog.version();
        db.update("""
                insert into business_rule(rule_key, applies_to, definition)
                values ('draft', '{billing.invoices}', 'Unapproved')
                """);
        assertThat(catalog.version()).isEqualTo(version);
        assertThat(retrieval.retrieve("Invoices for PERIOD 17?", vector, catalog.access(version), false)
                .definitions()).containsExactly("Period 17");
        db.update("""
                insert into business_rule(rule_key, applies_to, priority, definition, is_approved)
                select 'default-' || n, array['billing.invoices'], n, 'Definition ' || n, true
                from generate_series(1,10) n
                """);
        assertThat(catalog.version().policy()).isGreaterThan(version.policy());
        assertThat(retrieval.retrieve("Invoices", vector, catalog.access(catalog.version()), false).definitions())
                .containsExactly("Definition 10", "Definition 9", "Definition 8",
                        "Definition 7", "Definition 6", "Definition 5");
        db.update("delete from business_rule where rule_key like 'default-%'");
        db.update("update business_rule set is_approved=false where rule_key='rule-17'");
        assertThat(retrieval.retrieve("Invoices for period 17", vector, catalog.access(catalog.version()), false)
                .definitions()).isEmpty();
    }
}
