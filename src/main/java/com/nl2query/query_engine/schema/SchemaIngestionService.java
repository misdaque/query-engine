package com.nl2query.query_engine.schema;

import com.nl2query.query_engine.common.ApiException;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.*;
import java.util.*;

import javax.sql.DataSource;

/**
 * Discovers business metadata in one PostgreSQL snapshot without reading business rows.
 * A table needs no vocabulary entry, primary key or prior catalog record to participate.
 */
@Service
public class SchemaIngestionService {
    private final DataSource business;
    private final Properties vocabulary;

    // Loads the optional vocabulary used to label discovered business metadata.
    public SchemaIngestionService(@Qualifier("businessDataSource") DataSource business,
            @Value("${nl2sql.vocabulary:}") Resource vocabulary) throws IOException {
        this.business = business;
        this.vocabulary = vocabulary == null ? new Properties() : PropertiesLoaderUtils.loadProperties(vocabulary);
    }

    public record Column(String name, String type, int position, boolean nullable,
                         boolean primary, boolean foreign, String description) {}

    public record Chunk(String table, String name, String domain, String description,
                        List<String> aliases, List<Column> columns, String text) {}

    public record Snapshot(String database, List<Chunk> chunks, Map<SchemaLink, String> constraints) {}

    // Produces a stable fingerprint for catalog or chunk content.
    static String hash(String text) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // Keep each column once, even when it participates in several constraints. Emit only
    // complete FKs. A partial composite join could silently multiply results.
    private static final String DISCOVER = """
            WITH relations AS (
                SELECT c.oid, n.nspname, c.relname
                FROM pg_catalog.pg_class c
                JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                WHERE c.relkind IN ('r', 'p') AND c.relpersistence <> 't'
                  AND n.nspname !~ '^pg_' AND n.nspname <> 'information_schema'
                  AND n.nspname ~ '^[a-z_][a-z0-9_]*$' AND c.relname ~ '^[a-z_][a-z0-9_]*$'
                  AND has_schema_privilege(n.oid, 'USAGE')
                  AND NOT EXISTS (SELECT FROM pg_catalog.pg_depend d
                      WHERE d.classid = 'pg_catalog.pg_class'::regclass AND d.objid = c.oid
                        AND d.deptype = 'e')
            ), keys AS (
                SELECT k.conrelid, key.attnum, bool_or(k.contype = 'p') AS pk,
                       bool_or(k.contype = 'f') AS fk
                FROM pg_catalog.pg_constraint k CROSS JOIN LATERAL unnest(k.conkey) key(attnum)
                WHERE k.contype IN ('p','f')
                GROUP BY k.conrelid, key.attnum
            )
            SELECT r.nspname, r.relname, obj_description(r.oid, 'pg_class') AS remarks,
                   a.attname, t.typname, a.attnum, NOT a.attnotnull AS nullable,
                   keys.pk, keys.fk, col_description(r.oid, a.attnum) AS description,
                   k.conname, cardinality(k.conkey) AS key_size, array_position(k.conkey, a.attnum) AS key_pos, parent.nspname AS parent_schema, parent.relname AS parent_table,
                   ref.attname AS parent_column
            FROM relations r
            JOIN pg_catalog.pg_attribute a ON a.attrelid = r.oid
            JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
            LEFT JOIN keys ON keys.conrelid = r.oid AND keys.attnum = a.attnum
            LEFT JOIN pg_catalog.pg_constraint k ON k.conrelid = r.oid AND k.contype = 'f'
                AND a.attnum = ANY(k.conkey) AND k.convalidated
            LEFT JOIN relations parent ON parent.oid = k.confrelid
            LEFT JOIN pg_catalog.pg_attribute ref ON ref.attrelid = parent.oid AND ref.attnum = k.confkey[array_position(k.conkey, a.attnum)]
            WHERE a.attnum > 0 AND NOT a.attisdropped AND a.attname ~ '^[a-z_][a-z0-9_]*$'
              AND has_column_privilege(r.oid, a.attnum, 'SELECT')
            ORDER BY r.nspname, r.relname, a.attnum, k.conname
            """;

    private record Constraint(String source, String target, String name, int size) {}

    // Discovers readable tables, columns, and relationships in one metadata snapshot.
    public Snapshot extract() {
        var tables = new TreeMap<String, Map<String, Column>>();
        var comments = new HashMap<String, String>();
        var constraints = new LinkedHashMap<Constraint, Map<Integer, SchemaLink.Pair>>();
        try (var connection = business.getConnection();
             var statement = connection.createStatement();
             var rs = statement.executeQuery(DISCOVER)) {
            while (rs.next()) readColumn(rs, tables, comments, constraints);
            if (tables.isEmpty()) throw ApiException.unavailable("No readable business tables");
            var links = new LinkedHashMap<SchemaLink, String>();
            constraints.forEach((key, pairs) -> {
                if (key.source().equals(key.target()) || pairs.size() != key.size()) return;
                var target = tables.get(key.target());
                if (target != null && pairs.values().stream().allMatch(pair -> target.containsKey(pair.targetColumn())))
                    links.putIfAbsent(new SchemaLink(key.source(), key.target(), List.copyOf(pairs.values())), key.name());
            });
            var adjacent = joinsByTable(links.keySet());
            var chunks = new ArrayList<Chunk>();
            tables.forEach((table, columns) -> chunks.add(chunk(table, comments.get(table),
                    List.copyOf(columns.values()), adjacent.getOrDefault(table, List.of()))));
            return new Snapshot(connection.getCatalog(), List.copyOf(chunks), Collections.unmodifiableMap(links));
        } catch (SQLException e) {
            throw ApiException.unavailable("Business metadata");
        }
    }

    // Records a discovered column and its foreign-key link when one is available.
    private void readColumn(ResultSet rs, Map<String, Map<String, Column>> tables,
            Map<String, String> comments, Map<Constraint, Map<Integer, SchemaLink.Pair>> constraints) throws SQLException {
        String table = rs.getString("nspname") + "." + rs.getString("relname");
        String column = rs.getString("attname");
        comments.put(table, rs.getString("remarks"));
        tables.computeIfAbsent(table, ignored -> new LinkedHashMap<>()).put(column,
                new Column(column, rs.getString("typname"), rs.getInt("attnum"),
                        rs.getBoolean("nullable"), rs.getBoolean("pk"), rs.getBoolean("fk"),
                        rs.getString("description")));
        if (rs.getString("parent_column") != null) {
            String target = rs.getString("parent_schema") + "." + rs.getString("parent_table");
            var key = new Constraint(table, target, rs.getString("conname"), rs.getInt("key_size"));
            constraints.computeIfAbsent(key, ignored -> new TreeMap<>())
                    .put(rs.getInt("key_pos"), new SchemaLink.Pair(column, rs.getString("parent_column")));
        }
    }

    // Indexes each approved join expression by both participating tables.
    private Map<String, List<String>> joinsByTable(Set<SchemaLink> links) {
        var adjacent = new HashMap<String, List<String>>();
        for (var link : links) {
            adjacent.computeIfAbsent(link.source(), ignored -> new ArrayList<>()).add(link.expression());
            adjacent.computeIfAbsent(link.target(), ignored -> new ArrayList<>()).add(link.expression());
        }
        return adjacent;
    }

    // Builds a table chunk from discovered metadata and configured vocabulary.
    private Chunk chunk(String table, String comment, List<Column> columns, List<String> joins) {
        String[] parts = table.split("[.]");
        String label = parts[1].replace('_', ' ');
        String name = vocabulary.getProperty(table + ".name", label);
        String domain = vocabulary.getProperty("domain." + parts[0], parts[0]);
        String description = vocabulary.getProperty(table + ".description", "");
        if (comment != null) description = (description + " " + comment).strip();
        var aliases = new LinkedHashSet<String>();
        for (String alias : vocabulary.getProperty(table + ".aliases", "").split(","))
            if (!alias.isBlank()) aliases.add(alias.strip().toLowerCase(Locale.ROOT));
        aliases.add(parts[1]);
        if (!label.isBlank()) aliases.add(label.strip());
        var text = new StringBuilder(table + " | " + name + " | " + domain)
                .append("\n").append(description).append("\nAliases: ").append(aliases);
        for (var column : columns) appendColumnText(text, column);
        joins.forEach(join -> text.append("\n").append(join));
        return new Chunk(table, name, domain, description, List.copyOf(aliases), columns, text.toString());
    }

    // Appends a column's type, key markers and description to the table chunk.
    private void appendColumnText(StringBuilder text, Column column) {
        text.append("\n").append(column.name()).append(" ").append(column.type());
        if (column.primary()) text.append(" PK");
        if (column.foreign()) text.append(" FK");
        if (column.description() != null) text.append(" ").append(column.description());
    }
}
