package com.nl2query.query_engine.retrieval;

import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;

import java.math.BigDecimal;
import java.util.*;

/** Read approved definitions only for the question's tables and permitted fields. */
public record BusinessRules(JdbcTemplate db) {
    public record Rule(String key, String definition, List<String> requiredColumns) {
        public Rule(String key, String definition) {
            this(key, definition, List.of());
        }
    }

    // Both lookups use the same triggers. Only the final lookup may return definitions,
    // after all declared fields have been checked against the restricted access.
    private static final String MATCHING = """
            with input as materialized (
                select ' ' || regexp_replace(replace(lower(?), '%%', ' %% '),
                        '[^[:alnum:]_%%]+', ' ', 'g') || ' ' as words
            )
            select %s from business_rule cross join input
            where is_approved and applies_to && ?
              and (cardinality(phrases) = 0 or exists (
                  select from unnest(phrases) as p
                  where btrim(p) <> '' and strpos(words, ' ' || lower(btrim(p)) || ' ') > 0
              ))
              %s
            order by priority desc, (cardinality(phrases) > 0) desc, rule_key
            limit ?
            """;

    // A referenced table is a search hint only. It must be reachable through approved links.
    Set<String> dependencies(String question, Set<String> anchors, int limit) {
        var tables = new HashSet<String>();
        db.query(MATCHING.formatted("required_columns", "and cardinality(required_columns) > 0"), rs -> {
            for (String column : (String[]) rs.getArray(1).getArray()) {
                if (column != null && column.lastIndexOf('.') > 0)
                    tables.add(column.substring(0, column.lastIndexOf('.')));
            }
        }, question, new SqlArrayValue("text", anchors.toArray()), limit);
        tables.removeAll(anchors);
        return tables;
    }

    public List<Rule> select(String question, Set<String> anchors, Access scope, int limit) {
        var columns = scope.columns().entrySet().stream()
                .flatMap(e -> e.getValue().keySet().stream().map(name -> e.getKey() + "." + name))
                .toArray();
        String fields = "rule_key, definition || coalesce(' Multiply by ' || trim_scale(multiplier)::text || '.', ''), required_columns";
        return db.query(MATCHING.formatted(fields, "and required_columns <@ ?"),
                (rs, i) -> new Rule(rs.getString(1), rs.getString(2), List.of((String[]) rs.getArray(3).getArray())),
                question, new SqlArrayValue("text", anchors.toArray()), new SqlArrayValue("text", columns), limit);
    }

    /** Rebind only when a unit has one unambiguous conversion for the validated column. */
    public Optional<BigDecimal> multiplier(String column, String unit) {
        var values = db.queryForList("""
                select distinct trim_scale(multiplier) from business_rule
                where is_approved and multiplier is not null and required_columns = array[?]::text[]
                  and exists (select from unnest(phrases) as p where lower(btrim(p)) = ?)
                limit 2
                """, BigDecimal.class, column, unit);
        return values.size() == 1 ? Optional.of(values.getFirst()) : Optional.empty();
    }
}
