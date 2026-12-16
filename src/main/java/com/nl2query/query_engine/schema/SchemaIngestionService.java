package com.nl2query.query_engine.schema;

import static com.nl2query.query_engine.schema.SchemaAllowlist.*;

import com.nl2query.query_engine.common.ApiException;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.*;
import java.util.*;

import javax.sql.DataSource;

/**
 * Reads JDBC metadata for the approved business tables and checks their primary keys, foreign
 * keys, and expected columns. It builds one descriptive chunk per table without reading business
 * rows.
 */
@Service
public class SchemaIngestionService {
    private final DataSource business;

    public SchemaIngestionService(@Qualifier("businessDataSource") DataSource business) {
        this.business = business;
    }

    /**
     * Describes one discovered column, including its database type, position, nullability, key
     * roles, and comment.
     */
    public record Column(
            String name,
            String type,
            int position,
            boolean nullable,
            boolean primary,
            boolean foreign,
            String description) {}

    /**
     * Groups a table's column metadata with the descriptive text sent to the embedding provider.
     */
    public record Chunk(String table, List<Column> columns, String text) {}

    /**
     * Captures the source database, table chunks, and verified foreign key constraints for one
     * synchronization run.
     */
    public record Snapshot(String database, List<Chunk> chunks, Map<Link, String> constraints) {}

    static String hash(String text) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public Snapshot extract() {
        try (var connection = business.getConnection()) {
            var meta = connection.getMetaData();
            var chunks = new ArrayList<Chunk>();
            var constraints = new LinkedHashMap<Link, String>();
            for (String table : new TreeSet<>(TABLES.keySet())) {
                String schema = table.split("[.]")[0], name = table.split("[.]")[1];
                var spec = TABLES.get(table);
                String comment;
                try (var tables = meta.getTables(null, schema, name, new String[] {"TABLE"})) {
                    if (!tables.next()) throw ApiException.unavailable("Missing table " + table);
                    comment = Objects.toString(tables.getString("REMARKS"), "");
                }
                var pk = new HashSet<String>();
                try (var keys = meta.getPrimaryKeys(null, schema, name)) {
                    while (keys.next()) pk.add(keys.getString("COLUMN_NAME"));
                }
                if (!pk.equals(Set.of(spec.columns().getFirst())))
                    throw ApiException.unavailable("Unexpected primary key");
                var foreign = new HashSet<String>();
                var groups = new TreeMap<String, List<Link>>();
                try (var keys = meta.getImportedKeys(null, schema, name)) {
                    while (keys.next()) {
                        String column = keys.getString("FKCOLUMN_NAME");
                        foreign.add(column);
                        String target =
                                keys.getString("PKTABLE_SCHEM")
                                        + "."
                                        + keys.getString("PKTABLE_NAME");
                        groups.computeIfAbsent(keys.getString("FK_NAME"), k -> new ArrayList<>())
                                .add(
                                        new Link(
                                                table,
                                                target,
                                                column.equals(keys.getString("PKCOLUMN_NAME"))
                                                        ? column
                                                        : ""));
                    }
                }
                groups.forEach(
                        (constraint, links) -> {
                            if (links.size() == 1 && LINKS.contains(links.getFirst()))
                                constraints.put(links.getFirst(), constraint);
                        });
                var columns = new ArrayList<Column>();
                try (var rs = meta.getColumns(null, schema, name, null)) {
                    while (rs.next()) {
                        String col = rs.getString("COLUMN_NAME");
                        if (spec.columns().contains(col))
                            columns.add(
                                    new Column(
                                            col,
                                            rs.getString("TYPE_NAME"),
                                            rs.getInt("ORDINAL_POSITION"),
                                            rs.getInt("NULLABLE") != 0,
                                            pk.contains(col),
                                            foreign.contains(col),
                                            rs.getString("REMARKS")));
                    }
                }
                if (columns.size() != spec.columns().size())
                    throw ApiException.unavailable("Missing demo columns");
                columns.sort(Comparator.comparingInt(Column::position));
                var text =
                        new StringBuilder(
                                table
                                        + " | "
                                        + spec.name()
                                        + " | "
                                        + spec.domain()
                                        + "\n"
                                        + spec.description()
                                        + " "
                                        + comment
                                        + "\nAliases: "
                                        + spec.aliases());
                for (var c : columns)
                    text.append("\n")
                            .append(
                                    c.name()
                                            + " "
                                            + c.type()
                                            + (c.primary() ? " PK" : "")
                                            + (c.foreign() ? " FK" : "")
                                            + " "
                                            + Objects.toString(c.description(), ""));
                LINKS.stream()
                        .filter(l -> l.source().equals(table) || l.target().equals(table))
                        .forEach(l -> text.append("\n").append(l.expression()));
                if (table.equals(MARKS))
                    text.append("\nStudent percentage per student: ").append(PERCENTAGE);
                chunks.add(new Chunk(table, columns, text.toString()));
            }
            if (!constraints.keySet().containsAll(LINKS))
                throw ApiException.unavailable("Missing approved foreign keys");
            return new Snapshot(connection.getCatalog(), chunks, constraints);
        } catch (SQLException e) {
            throw ApiException.unavailable("Business metadata");
        }
    }
}
