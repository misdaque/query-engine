package com.nl2query.query_engine.schema;

import static com.nl2query.query_engine.schema.SchemaAllowlist.*;

import com.nl2query.query_engine.config.QueryEngineProperties;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.*;

/**
 * Reads active schema and policy versions from the knowledge database. It intersects approved
 * catalog entries with the demo allowlist to determine which columns, joins, and metrics a query
 * may use.
 */
@Repository
public class SchemaCatalogRepository {
    private final JdbcTemplate db;
    private final String model;

    public SchemaCatalogRepository(@Qualifier("knowledgeJdbcTemplate") JdbcTemplate db, QueryEngineProperties settings) {
        this.db = db;
        model = settings.provider().identity();
    }

    /**
     * Identifies the active schema, policy, and embedding model used to select compatible
     * templates and vectors.
     */
    public record Version(long schema, long policy, String model) {}

    /**
     * Holds the approved columns, join relationships, and metric permission for a version.
     * Retrieval can narrow this view to the tables selected for one question.
     */
    public record Access(
            Version version,
            Map<String, Map<String, String>> columns,
            List<Link> joins,
            boolean percentage) {
        public Access restrict(Set<String> tables) {
            var selected = new TreeMap<>(columns);
            selected.keySet().retainAll(tables);
            var links =
                    joins.stream()
                            .filter(
                                    l ->
                                            selected.containsKey(l.source())
                                                    && selected.containsKey(l.target()))
                            .toList();
            return new Access(version, selected, links, percentage && selected.containsKey(MARKS));
        }
    }

    public Version version() {
        return db.queryForObject(
                """
                select s.version_number,p.version_number from schema_version s cross join policy_version p
                where s.status='ACTIVE' and p.status='ACTIVE'
                """,
                (rs, i) -> new Version(rs.getLong(1), rs.getLong(2), model));
    }

    public Access access(Version v) {
        var columns = new TreeMap<String, Map<String, String>>();
        db.query(
                """
                select schema_name||'.'||physical_name,c.column_name,c.data_type
                from schema_catalog t join column_catalog c using(table_id)
                where t.schema_version=? and t.is_queryable and c.is_queryable and not c.is_sensitive
                """,
                rs -> {
                    String table = rs.getString(1), col = rs.getString(2);
                    if (TABLES.containsKey(table) && TABLES.get(table).columns().contains(col))
                        columns.computeIfAbsent(table, key -> new TreeMap<>())
                                .put(col, rs.getString(3));
                },
                v.schema());
        var links = new ArrayList<Link>();
        db.query(
                """
                select s.schema_name||'.'||s.physical_name,t.schema_name||'.'||t.physical_name,
                    join_columns->0->>'sourceColumn',join_columns->0->>'targetColumn'
                from schema_relationship r join schema_catalog s on s.table_id=r.source_table_id
                join schema_catalog t on t.table_id=r.target_table_id
                where r.is_approved and s.schema_version=? and t.schema_version=? and jsonb_array_length(join_columns)=1
                """,
                rs -> {
                    var l = new Link(rs.getString(1), rs.getString(2), rs.getString(3));
                    if (LINKS.contains(l)
                            && l.key().equals(rs.getString(4))
                            && columns.getOrDefault(l.source(), Map.of()).containsKey(l.key())
                            && columns.getOrDefault(l.target(), Map.of()).containsKey(l.key()))
                        links.add(l);
                },
                v.schema(),
                v.schema());
        boolean metric =
                columns.getOrDefault(MARKS, Map.of())
                                .keySet()
                                .containsAll(List.of("marks_obtained", "max_marks"))
                        && db.queryForObject(
                                "select exists(select 1 from business_metric where schema_version=?"
                                    + " and metric_name='student_percentage' and is_approved and"
                                    + " sql_expression=?)",
                                Boolean.class,
                                v.schema(),
                                PERCENTAGE);
        return new Access(v, columns, links, metric);
    }
}
