package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;

import java.util.*;

/** Prompt text only. Use the restricted access snapshot, never database-wide DDL. */
final class SchemaDdlBuilder {
    // Keeps schema prompt formatting static.
    private SchemaDdlBuilder() {}

    // Formats permitted tables and relationships as DDL for the model.
    static String build(Access access) {
        var ddl = new StringJoiner("\n");
        new TreeMap<>(access.columns()).forEach((table, columns) -> {
            var fields = new StringJoiner(", ", "CREATE TABLE " + table + " (", ");");
            new TreeMap<>(columns).forEach((name, type) -> fields.add(name + " " + type));
            access.primaryKey(table).ifPresent(key -> fields.add("PRIMARY KEY (" + key + ")"));
            if (access.compositeKeys().containsKey(table))
                fields.add("PRIMARY KEY (" + String.join(", ", access.compositeKeys().get(table)) + ")");
            access.joins().stream().filter(link -> link.source().equals(table))
                    .map(link -> "FOREIGN KEY (" + String.join(", ", link.columns().stream()
                            .map(p -> p.sourceColumn()).toList()) + ") REFERENCES "
                            + link.target() + " (" + String.join(", ", link.columns().stream()
                            .map(p -> p.targetColumn()).toList()) + ")")
                    .sorted().forEach(fields::add);
            ddl.add(fields.toString());
        });
        return ddl.toString();
    }
}
