package com.nl2query.query_engine.schema;

import com.nl2query.query_engine.config.QueryEngineProperties;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.*;

/**
 * Reads active schema and policy versions from the knowledge database. The versioned catalog
 * supplies all queryable fields, primary keys, approved joins and supported metrics.
 */
@Repository
public class SchemaCatalogRepository {
    private final JdbcTemplate db;
    private final String model;

    public SchemaCatalogRepository(@Qualifier("knowledgeJdbcTemplate") JdbcTemplate db, QueryEngineProperties settings) {
        this.db = db;
        model = settings.embedding().identity();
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
            List<SchemaLink> joins,
            Map<String, String> primaryKeys,
            boolean percentage,
            Map<String, String> labels) {
        public Access(Version version, Map<String, Map<String, String>> columns,
                List<SchemaLink> joins, Map<String, String> primaryKeys, boolean percentage) {
            this(version, columns, joins, primaryKeys, percentage, Map.of());
        }

        public String label(String key) {
            return labels.getOrDefault(key, key.substring(key.lastIndexOf('.') + 1).replace('_', ' '));
        }

        public Optional<String> primaryKey(String table) {
            return Optional.ofNullable(primaryKeys.get(table));
        }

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
            var keys = new TreeMap<>(primaryKeys);
            keys.keySet().retainAll(selected.keySet());
            var names = new HashMap<String, String>();
            selected.forEach((table, fields) -> {
                names.put(table, label(table));
                fields.keySet().forEach(field -> names.put(table + "." + field, label(table + "." + field)));
            });
            return new Access(version, selected, links, keys,
                    percentage && selected.containsKey(StudentPercentage.TABLE), names);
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
        var keys = new TreeMap<String, String>();
        var labels = new HashMap<String, String>();
        db.query(
                """
                select schema_name||'.'||physical_name,c.column_name,c.data_type,
                       c.is_primary_key AND NOT EXISTS (
                           SELECT FROM column_catalog other WHERE other.table_id = c.table_id
                             AND other.is_primary_key AND other.column_id <> c.column_id
                       ) AS single_pk, t.logical_name, c.logical_name
                from schema_catalog t join column_catalog c using(table_id)
                where t.schema_version=? and t.is_queryable and c.is_queryable and not c.is_sensitive
                """,
                rs -> {
                    String table = rs.getString(1), col = rs.getString(2);
                    columns.computeIfAbsent(table, key -> new TreeMap<>()).put(col, rs.getString(3));
                    if (rs.getBoolean("single_pk")) keys.put(table, col);
                    if (rs.getString(5) != null) labels.put(table, rs.getString(5));
                    if (rs.getString(6) != null) labels.put(table + "." + col, rs.getString(6));
                },
                v.schema());
        var links = new ArrayList<SchemaLink>();
        db.query(
                """
                select s.schema_name||'.'||s.physical_name,t.schema_name||'.'||t.physical_name,
                    join_columns->0->>'sourceColumn',join_columns->0->>'targetColumn'
                from schema_relationship r join schema_catalog s on s.table_id=r.source_table_id
                join schema_catalog t on t.table_id=r.target_table_id
                where r.is_approved and s.schema_version=? and t.schema_version=? and jsonb_array_length(join_columns)=1
                order by 1, 2, 3, 4
                """,
                rs -> {
                    var link = new SchemaLink(rs.getString(1), rs.getString(2),
                            rs.getString(3), rs.getString(4));
                    if (columns.getOrDefault(link.source(), Map.of()).containsKey(link.sourceColumn())
                            && columns.getOrDefault(link.target(), Map.of()).containsKey(link.targetColumn())
                            && !link.source().equals(link.target())) links.add(link);
                },
                v.schema(),
                v.schema());
        boolean metric =
                StudentPercentage.supported(columns.getOrDefault(StudentPercentage.TABLE, Map.of()))
                        && db.queryForObject(
                                "select exists(select 1 from business_metric where schema_version=?"
                                    + " and metric_name='student_percentage' and is_approved and"
                                    + " sql_expression=?)",
                                Boolean.class,
                                v.schema(),
                                StudentPercentage.EXPRESSION);
        return new Access(v, columns, links, keys, metric, labels);
    }
}
