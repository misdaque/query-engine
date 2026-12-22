package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;

import java.util.*;
import java.util.function.Function;

/** Reduce only the schema shown to the model. Validation always uses the original scoped access. */
final class PromptBudget {
    private PromptBudget() {}

    static String fit(Context context, String question, int budget, Function<Context, String> render) {
        String input = render.apply(context);
        if (input.length() <= budget) return input;
        if (!context.candidates().isEmpty()) {
            input = render.apply(withoutExamples(context, context.access()));
            if (input.length() <= budget) return input;
        }

        var access = context.access();
        var keep = new HashSet<>(context.requiredTables());
        var fields = new HashSet<String>();
        context.rules().forEach(rule -> fields.addAll(rule.requiredColumns()));
        String terms = words(question);
        access.columns().forEach((table, columns) -> columns.keySet().forEach(column -> {
            String field = table + "." + column;
            if (terms.contains(words(column)) || terms.contains(words(context.access().label(field)))) fields.add(field);
            if (fields.contains(field)) keep.add(table);
        }));

        // Only remove optional leaves. Never strand a requested table or a rule dependency.
        var tables = pruneLeaves(access, keep);
        if (tables.size() < access.columns().size()) {
            access = access.restrict(tables);
            input = render.apply(withoutExamples(context, access));
            if (input.length() <= budget) return input;
        }

        // Wide tables can still exceed the budget. Keep complete identities, join endpoints,
        // explicitly mentioned fields and every column declared by an approved definition.
        access.primaryKeys().forEach((table, key) -> fields.add(table + "." + key));
        access.compositeKeys().forEach((table, keys) -> keys.forEach(key -> fields.add(table + "." + key)));
        for (var link : access.joins()) {
            for (var pair : link.columns()) {
                fields.add(link.source() + "." + pair.sourceColumn());
                fields.add(link.target() + "." + pair.targetColumn());
            }
        }
        var columns = new TreeMap<String, Map<String, String>>();
        access.columns().forEach((table, all) -> {
            var selected = new TreeMap<String, String>();
            all.forEach((column, type) -> {
                if (fields.contains(table + "." + column)) selected.put(column, type);
            });
            columns.put(table, selected.isEmpty() ? all : selected);
        });
        var compact = new Access(access.version(), columns, access.joins(), access.primaryKeys(),
                access.labels(), access.compositeKeys(), access.categories());
        input = render.apply(withoutExamples(context, compact));
        if (input.length() > budget) throw ApiException.contextTooLarge();
        return input;
    }

    private static Set<String> pruneLeaves(Access access, Set<String> keep) {
        var graph = new HashMap<String, Set<String>>();
        access.columns().keySet().forEach(table -> graph.put(table, new HashSet<>()));
        for (var link : access.joins()) {
            graph.get(link.source()).add(link.target());
            graph.get(link.target()).add(link.source());
        }
        var queue = new ArrayDeque<>(graph.keySet());
        while (!queue.isEmpty()) {
            String table = queue.removeFirst();
            var adjacent = graph.get(table);
            if (keep.contains(table) || adjacent == null || adjacent.size() > 1) continue;
            graph.remove(table);
            for (var neighbor : adjacent) {
                graph.get(neighbor).remove(table);
                queue.addLast(neighbor);
            }
        }
        return graph.keySet();
    }

    private static String words(String value) {
        return " " + value.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").strip() + " ";
    }

    private static Context withoutExamples(Context context, Access access) {
        return new Context(access, context.chunks(), List.of(), context.rules(), context.requiredTables());
    }
}
