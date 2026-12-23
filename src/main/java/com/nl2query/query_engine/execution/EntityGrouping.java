package com.nl2query.query_engine.execution;

import com.nl2query.query_engine.execution.SqlValidator.ValidatedQuery;
import net.sf.jsqlparser.expression.Alias;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.select.SelectItem;

import java.util.*;

/** Complete a grouped entity's identity only for an explicit, unambiguous entity request. */
final class EntityGrouping {
    private EntityGrouping() {}

    private static String words(String text) {
        return " " + text.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").strip() + " ";
    }

    private static boolean requested(String question, String label) {
        String noun = words(label);
        return question.startsWith(" which" + noun)
                || question.contains(" for each" + noun) || question.contains(" per" + noun);
    }

    private static boolean namesAttribute(String input, String prefix, String entity, String field) {
        String attribute = words(field).strip();
        if (!attribute.startsWith(entity + " ")) attribute = entity + " " + attribute;
        return requested(input, prefix + attribute) || requested(input, prefix + attribute + "s");
    }

    // Project only complete keys already present in the verified grouping. A partial
    // composite key can describe an attribute group rather than an individual entity.
    static boolean projectGroupedKeys(ValidatedQuery verified) {
        var select = verified.select;
        if (select.getGroupBy() == null) return false;
        var grouped = new LinkedHashMap<String, Column>();
        for (var expression : select.getGroupBy().getGroupByExpressions()) {
            if (expression instanceof Column column)
                grouped.put(verified.resolved.get(column), column);
        }

        var projected = new HashSet<String>();
        var labels = new HashSet<String>();
        for (var item : select.getSelectItems()) {
            if (item.getAlias() != null) labels.add(item.getAlias().getName());
            if (item.getExpression() instanceof Column column) {
                projected.add(verified.resolved.get(column));
                if (item.getAlias() == null) labels.add(column.getColumnName());
            }
        }

        boolean changed = false;
        int suffix = 0;
        for (var entry : grouped.entrySet()) {
            String field = entry.getKey();
            if (projected.contains(field)) continue;
            String table = field.substring(0, field.lastIndexOf('.'));
            var keys = verified.access.primaryKey(table).map(List::of)
                    .orElseGet(() -> verified.access.compositeKeys().getOrDefault(table, List.of()));
            Column column = entry.getValue();
            if (!keys.contains(column.getColumnName())
                    || !keys.stream().allMatch(key -> grouped.containsKey(table + "." + key))) continue;

            // Append so existing result positions stay stable, including joined entities.
            if (labels.add(column.getColumnName())) {
                select.addSelectItem(column);
            } else {
                String label;
                do { label = "entity_key_" + ++suffix; } while (!labels.add(label));
                select.addSelectItem(column, new Alias(label, true));
            }
            changed = true;
        }
        return changed;
    }

    static List<Column> missingKeys(ValidatedQuery verified, String question) {
        var select = verified.select;
        if (select.getGroupBy() == null) return List.of();
        var fields = select.getSelectItems().stream().map(SelectItem::getExpression).toList();
        if (select.getHaving() == null && fields.stream().noneMatch(Function.class::isInstance)) return List.of();
        String input = words(question);
        if (input.contains(" instead ")) return List.of();
        // An explicit grouping takes precedence over the subject of the question.
        int by = input.indexOf(" by ");
        String grouping = by < 0 ? input : input.substring(by).replace(" by ", " per ");
        var grouped = new HashSet<String>();
        select.getGroupBy().getGroupByExpressions().forEach(e -> grouped.add(verified.resolved.get(e)));
        var displayed = new HashMap<String, List<String>>();
        for (var expression : fields) {
            if (!(expression instanceof Column column)) continue;
            String field = verified.resolved.get(column);
            if (grouped.contains(field))
                displayed.computeIfAbsent(field.substring(0, field.lastIndexOf('.')), k -> new ArrayList<>()).add(field);
        }

        var access = verified.access;
        var sources = new ArrayList<Table>();
        sources.add((Table) select.getFromItem());
        var children = new HashMap<String, Set<String>>();
        if (select.getJoins() != null) {
            for (var join : select.getJoins()) {
                sources.add((Table) join.getFromItem());
                for (var link : verified.relationships.get(join))
                    children.computeIfAbsent(link.target(), k -> new HashSet<>()).add(link.source());
            }
        }

        // Repeated labels across schemas are ambiguous. Resolve independent phrases separately.
        var matches = new LinkedHashMap<String, Set<Table>>();
        for (Table source : sources) {
            String table = source.getFullyQualifiedName();
            if (!displayed.containsKey(table) || (sources.size() > 1 && !children.containsKey(table))) continue;
            var prefixes = new ArrayList<String>();
            prefixes.add("");
            for (String child : children.getOrDefault(table, Set.of()))
                prefixes.add(words(access.label(child)).strip() + " ");
            for (String prefix : prefixes) {
                for (String name : List.of(source.getName(), access.label(table))) {
                    String noun = words(name).strip();
                    String phrase = prefix + noun;
                    if (!requested(grouping, phrase)) continue;
                    boolean attribute = displayed.get(table).stream().anyMatch(field ->
                            namesAttribute(grouping, prefix, noun, access.label(field))
                            || namesAttribute(grouping, prefix, noun, field.substring(table.length() + 1)));
                    if (!attribute) matches.computeIfAbsent(phrase, k -> new LinkedHashSet<>()).add(source);
                }
            }
        }
        var missing = new ArrayList<Column>();
        for (Table source : matches.values().stream().filter(m -> m.size() == 1)
                .map(m -> m.iterator().next()).distinct().toList()) {
            String table = source.getFullyQualifiedName();
            var keys = access.primaryKey(table).map(List::of)
                    .orElseGet(() -> access.compositeKeys().getOrDefault(table, List.of()));
            String qualifier = source.getAlias() == null ? source.getName() : source.getAlias().getName();
            for (String key : keys)
                if (grouped.add(table + "." + key)) missing.add(new Column(new Table(qualifier), key));
        }
        return missing;
    }
}
