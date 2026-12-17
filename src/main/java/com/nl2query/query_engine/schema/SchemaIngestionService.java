package com.nl2query.query_engine.schema;

import com.nl2query.query_engine.common.ApiException;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.ClassPathResource;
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

    public SchemaIngestionService(@Qualifier("businessDataSource") DataSource business) throws IOException {
        this.business = business;
        vocabulary = PropertiesLoaderUtils.loadProperties(new ClassPathResource("demo-vocabulary.properties"));
    }

    public record Column(String name, String type, int position, boolean nullable,
                         boolean primary, boolean foreign, String description) {}

    public record Chunk(String table, String name, String domain, String description,
                        List<String> aliases, List<Column> columns, String text) {}

    public record Snapshot(String database, List<Chunk> chunks, Map<SchemaLink, String> constraints) {}

    static String hash(String text) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // Keep each column once, even when it participates in several constraints. Emit only
    // complete single-column FKs. A partial composite join could silently multiply results.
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
                   k.conname, parent.nspname AS parent_schema, parent.relname AS parent_table,
                   ref.attname AS parent_column
            FROM relations r
            JOIN pg_catalog.pg_attribute a ON a.attrelid = r.oid
            JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
            LEFT JOIN keys ON keys.conrelid = r.oid AND keys.attnum = a.attnum
            LEFT JOIN pg_catalog.pg_constraint k ON k.conrelid = r.oid AND k.contype = 'f'
                AND cardinality(k.conkey) = 1 AND k.conkey[1] = a.attnum AND k.convalidated
            LEFT JOIN relations parent ON parent.oid = k.confrelid
            LEFT JOIN pg_catalog.pg_attribute ref ON ref.attrelid = parent.oid AND ref.attnum = k.confkey[1]
            WHERE a.attnum > 0 AND NOT a.attisdropped AND a.attname ~ '^[a-z_][a-z0-9_]*$'
              AND has_column_privilege(r.oid, a.attnum, 'SELECT')
            ORDER BY r.nspname, r.relname, a.attnum, k.conname
            """;

    public Snapshot extract() {
        var tables = new TreeMap<String, Map<String, Column>>();
        var comments = new HashMap<String, String>();
        var links = new LinkedHashMap<SchemaLink, String>();
        try (var connection = business.getConnection();
             var statement = connection.createStatement();
             var rs = statement.executeQuery(DISCOVER)) {
            while (rs.next()) {
                String table = rs.getString("nspname") + "." + rs.getString("relname");
                String column = rs.getString("attname");
                comments.put(table, rs.getString("remarks"));
                tables.computeIfAbsent(table, ignored -> new LinkedHashMap<>()).put(column,
                        new Column(column, rs.getString("typname"), rs.getInt("attnum"),
                                rs.getBoolean("nullable"), rs.getBoolean("pk"), rs.getBoolean("fk"),
                                rs.getString("description")));
                if (rs.getString("parent_column") != null) {
                    String target = rs.getString("parent_schema") + "." + rs.getString("parent_table");
                    links.putIfAbsent(new SchemaLink(table, target, column, rs.getString("parent_column")),
                            rs.getString("conname"));
                }
            }
            if (tables.isEmpty()) throw ApiException.unavailable("No readable business tables");
            links.keySet().removeIf(link -> link.source().equals(link.target())
                    || !tables.getOrDefault(link.target(), Map.of()).containsKey(link.targetColumn()));
            var adjacent = new HashMap<String, List<String>>();
            for (var link : links.keySet()) {
                adjacent.computeIfAbsent(link.source(), ignored -> new ArrayList<>()).add(link.expression());
                adjacent.computeIfAbsent(link.target(), ignored -> new ArrayList<>()).add(link.expression());
            }
            var chunks = new ArrayList<Chunk>();
            tables.forEach((table, columns) -> chunks.add(chunk(table, comments.get(table),
                    List.copyOf(columns.values()), adjacent.getOrDefault(table, List.of()))));
            return new Snapshot(connection.getCatalog(), List.copyOf(chunks), Collections.unmodifiableMap(links));
        } catch (SQLException e) {
            throw ApiException.unavailable("Business metadata");
        }
    }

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
        for (var c : columns) {
            text.append("\n").append(c.name()).append(" ").append(c.type());
            if (c.primary()) text.append(" PK");
            if (c.foreign()) text.append(" FK");
            if (c.description() != null) text.append(" ").append(c.description());
        }
        joins.forEach(join -> text.append("\n").append(join));
        if (table.equals(StudentPercentage.TABLE) && supportsPercentage(columns))
            text.append("\nStudent percentage per student: ").append(StudentPercentage.EXPRESSION);
        return new Chunk(table, name, domain, description, List.copyOf(aliases), columns, text.toString());
    }

    static boolean supportsPercentage(List<Column> columns) {
        var types = new HashMap<String, String>();
        columns.forEach(column -> types.put(column.name(), column.type()));
        return StudentPercentage.supported(types);
    }
}
