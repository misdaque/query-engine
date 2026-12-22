package com.nl2query.query_engine.execution;

import com.nl2query.query_engine.execution.SqlValidator.ValidatedQuery;
import net.sf.jsqlparser.expression.Alias;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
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

    private static boolean namesAttribute(String input, String entity, String field) {
        String noun = words(entity).strip();
        String attribute = words(field).strip();
        if (!attribute.startsWith(noun + " ")) attribute = noun + " " + attribute;
        return requested(input, attribute) || requested(input, attribute + "s");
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
        if (select.getGroupBy() == null || select.getJoins() == null) return List.of();
        var fields = select.getSelectItems().stream().map(SelectItem::getExpression).toList();
        if (select.getHaving() == null && fields.stream().noneMatch(Function.class::isInstance)) return List.of();
        var grouped = new HashSet<String>();
        select.getGroupBy().getGroupByExpressions().forEach(e -> grouped.add(verified.resolved.get(e)));
        var projected = new HashSet<String>();
        fields.stream().filter(Column.class::isInstance).forEach(e -> projected.add(verified.resolved.get(e)));

        var access = verified.access;
        String input = words(question);
        // Explicit attribute grouping and changed grouping instructions take precedence.
        if (input.contains(" by ") || input.contains(" instead ")) return List.of();
        var sources = new ArrayList<Table>();
        sources.add((Table) select.getFromItem());
        var parents = new HashSet<String>();
        for (var join : select.getJoins()) {
            sources.add((Table) join.getFromItem());
            var on = (EqualsTo) join.getOnExpressions().iterator().next();
            String left = verified.resolved.get(on.getLeftExpression());
            String right = verified.resolved.get(on.getRightExpression());
            for (var link : access.joins()) {
                String child = link.source() + "." + link.sourceColumn();
                String parent = link.target() + "." + link.targetColumn();
                if ((child.equals(left) && parent.equals(right)) || (child.equals(right) && parent.equals(left)))
                    parents.add(link.target());
            }
        }
        var candidates = sources.stream().filter(source -> {
            String table = source.getFullyQualifiedName();
            if (!parents.contains(table)) return false;
            var names = List.of(source.getName(), access.label(table));
            // A compound entity name may pair a related entity's label with its parent label.
            boolean compound = access.joins().stream()
                    .filter(link -> link.target().equals(table) && verified.tables().contains(link.source()))
                    .anyMatch(link -> requested(input, access.label(link.source()) + " " + access.label(table)));
            if (!compound && names.stream().noneMatch(n -> requested(input, n))) return false;
            var displayed = projected.stream().filter(f -> f.startsWith(table + ".") && grouped.contains(f)).toList();
            return !displayed.isEmpty() && displayed.stream().noneMatch(field -> names.stream().anyMatch(n ->
                    namesAttribute(input, n, access.label(field))
                            || namesAttribute(input, n, field.substring(table.length() + 1))));
        }).toList();
        if (candidates.size() != 1) return List.of();
        Table source = candidates.getFirst();
        String table = source.getFullyQualifiedName();
        var keys = access.primaryKey(table).map(List::of).orElseGet(() -> access.compositeKeys().getOrDefault(table, List.of()));
        String qualifier = source.getAlias() == null ? source.getName() : source.getAlias().getName();
        return keys.stream().filter(key -> !grouped.contains(table + "." + key))
                .map(key -> new Column(new Table(qualifier), key)).toList();
    }
}
