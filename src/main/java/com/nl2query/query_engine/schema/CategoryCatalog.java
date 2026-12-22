package com.nl2query.query_engine.schema;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Pattern;

/** Read current declarations only. Never sample rows or execute deparsed CHECK expressions. */
@Component
@EnableConfigurationProperties(CategoryCatalog.Settings.class)
public class CategoryCatalog {
    @ConfigurationProperties("nl2sql.categories")
    public record Settings(List<Alias> aliases) {
        public Settings {
            aliases = aliases == null ? List.of() : List.copyOf(aliases);
        }
    }

    public record Alias(String column, String input, String target) {}

    public record Domain(Set<String> values, boolean nativeEnum, List<Alias> aliases) {
        public Domain(Set<String> values, boolean nativeEnum) {
            this(values, nativeEnum, List.of());
        }

        public Domain {
            values = Set.copyOf(values);
            aliases = List.copyOf(aliases);
        }

        public Optional<String> resolve(String input) {
            if (values.contains(input)) return Optional.of(input);
            var matches = values.stream().filter(input::equalsIgnoreCase).limit(2).toList();
            if (matches.isEmpty()) {
                matches = aliases.stream().filter(a -> input.equalsIgnoreCase(a.input()))
                        .map(Alias::target).filter(Objects::nonNull).filter(values::contains)
                        .distinct().limit(2).toList();
            }
            return matches.size() == 1 ? Optional.of(matches.getFirst()) : Optional.empty();
        }
    }

    private final JdbcTemplate business;
    private final Settings settings;

    public CategoryCatalog(@Qualifier("businessJdbcTemplate") JdbcTemplate business, Settings settings) {
        this.settings = settings;
        this.business = business;
    }

    // PostgreSQL deparses IN lists as equality against ANY of a constant array.
    // Accept only the complete, single-column expression and ordinary quoted strings.
    private static final Pattern ITEM = Pattern.compile("'((?:[^'\\\\]++|'')*+)'::(?:text|character varying)");

    static Set<String> membership(String column, String expression) {
        if (expression == null || expression.length() > 32768) return Set.of();
        String left = "(" + column + " = ANY (";
        String cast = "((" + column + ")::text = ANY (";
        String array;
        if (expression.startsWith(left)) array = expression.substring(left.length());
        else if (expression.startsWith(cast)) array = expression.substring(cast.length());
        else return Set.of();
        String body;
        if (array.startsWith("ARRAY[") && array.endsWith("]))"))
            body = array.substring(6, array.length() - 3);
        else if (array.startsWith("(ARRAY[") && array.endsWith("])::text[]))"))
            body = array.substring(7, array.length() - "])::text[]))".length());
        else return Set.of();
        var values = new LinkedHashSet<String>();
        var matcher = ITEM.matcher(body);
        int pos = 0;
        while (pos < body.length()) {
            if (!matcher.region(pos, body.length()).lookingAt()) return Set.of();
            values.add(matcher.group(1).replace("''", "'"));
            pos = matcher.end();
            if (pos == body.length()) return Set.copyOf(values);
            if (!body.startsWith(", ", pos)) return Set.of();
            pos += 2;
        }
        return Set.of();
    }

    Map<String, Domain> read(Map<String, Map<String, String>> columns) {
        if (columns.isEmpty()) return Map.of();
        var result = new HashMap<String, Domain>();
        business.query("""
                SELECT n.nspname || '.' || r.relname, a.attname, t.typname,
                       pg_catalog.pg_get_expr(k.conbin,k.conrelid),
                       CASE WHEN t.typtype = 'e' THEN ARRAY(
                           SELECT enumlabel::text FROM pg_catalog.pg_enum WHERE enumtypid = t.oid
                       ) END
                FROM unnest(?::text[]) AS selected(qualified)
                JOIN pg_catalog.pg_namespace n ON n.nspname = split_part(selected.qualified, '.', 1)::name
                JOIN pg_catalog.pg_class r ON r.relnamespace = n.oid
                    AND r.relname = split_part(selected.qualified, '.', 2)::name
                JOIN pg_catalog.pg_attribute a ON a.attrelid = r.oid AND a.attnum > 0 AND NOT a.attisdropped
                JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
                LEFT JOIN pg_catalog.pg_constraint k ON k.conrelid = r.oid AND k.contype = 'c'
                    AND k.convalidated AND k.conkey = ARRAY[a.attnum] AND t.oid IN ('pg_catalog.text'::regtype,'pg_catalog.varchar'::regtype)
                WHERE n.nspname || '.' || r.relname = selected.qualified
                    AND (k.oid IS NOT NULL OR t.typtype = 'e')
                    AND n.nspname ~ '^[a-z_][a-z0-9_]*$' AND r.relname ~ '^[a-z_][a-z0-9_]*$'
                    AND has_column_privilege(r.oid, a.attnum, 'SELECT')
                """, rs -> {
            String table = rs.getString(1), name = rs.getString(2);
            var labels = rs.getArray(5);
            if (!rs.getString(3).equals(columns.get(table).get(name))) return;
            var values = labels == null ? membership(name, rs.getString(4)) : Set.of((String[]) labels.getArray());
            if (values.isEmpty()) return;
            result.merge(table + "." + name, new Domain(values, labels != null), (first, next) -> {
                var combined = new HashSet<>(first.values());
                combined.retainAll(next.values());
                return new Domain(combined, first.nativeEnum());
            });
        }, new SqlArrayValue("text", columns.keySet().toArray()));
        if (!settings.aliases().isEmpty()) {
            result.replaceAll((column, domain) -> new Domain(domain.values(), domain.nativeEnum(),
                    settings.aliases().stream().filter(a -> column.equals(a.column())).toList()));
        }
        return Map.copyOf(result);
    }
}
