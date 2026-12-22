package com.nl2query.query_engine.schema;

import java.util.*;
import java.util.stream.Collectors;

/** A complete approved foreign key, including all column pairs in constraint order. */
public record SchemaLink(String source, String target, List<Pair> columns) {
    public record Pair(String sourceColumn, String targetColumn) {}

    public SchemaLink {
        columns = List.copyOf(columns);
        if (columns.isEmpty()) throw new IllegalArgumentException("Empty foreign key");
    }

    public SchemaLink(String source, String target, String sourceColumn, String targetColumn) {
        this(source, target, List.of(new Pair(sourceColumn, targetColumn)));
    }

    public String expression() {
        return columns.stream().map(p -> source + "." + p.sourceColumn() + " = " + target + "." + p.targetColumn())
                .collect(Collectors.joining(" AND "));
    }

    public Set<Set<String>> equalities() {
        var result = new HashSet<Set<String>>();
        for (var p : columns)
            result.add(Set.of(source + "." + p.sourceColumn(), target + "." + p.targetColumn()));
        return result;
    }

    public boolean matches(String table, String column, String otherTable, String otherColumn) {
        return columns.size() == 1 && source.equals(table) && target.equals(otherTable)
                && columns.getFirst().equals(new Pair(column, otherColumn));
    }
}
