package com.nl2query.query_engine.retrieval;

import com.nl2query.query_engine.schema.SchemaCatalogRepository.Scope;
import com.nl2query.query_engine.schema.SchemaLink;

import java.util.*;

/** Choose connected table paths before fetching column metadata. Edges are traversable
 * in either direction, but the catalog retains their original foreign key direction. */
final class RelationshipPaths {
    private final Map<String, Set<String>> neighbors = new HashMap<>();
    private final Comparator<String> priority;

    private RelationshipPaths(List<String> ranked) {
        var rank = new HashMap<String, Integer>();
        for (int i = 0; i < ranked.size(); i++) rank.putIfAbsent(ranked.get(i), i);
        priority = Comparator.<String>comparingInt(t -> rank.getOrDefault(t, Integer.MAX_VALUE))
                .thenComparing(Comparator.naturalOrder());
    }

    private void add(List<SchemaLink> links) {
        for (var link : links) {
            neighbors.computeIfAbsent(link.source(), k -> new TreeSet<>(priority)).add(link.target());
            neighbors.computeIfAbsent(link.target(), k -> new TreeSet<>(priority)).add(link.source());
        }
    }

    record Selection(Set<String> required, Set<String> tables) {}

    static Selection select(Scope scope, Set<String> anchors, Set<String> dependencies, List<String> ranked, int optionalLimit) {
        if (optionalLimit == 0 && anchors.size() == 1 && anchors.containsAll(dependencies)) {
            var required = Set.copyOf(anchors);
            return new Selection(required, required);
        }
        var graph = new RelationshipPaths(ranked);
        // Keep the existing local neighborhood for small questions. Avoid expanding
        // every child of a hub just to find optional context.
        graph.add(scope.adjacent(anchors));
        var frontier = new TreeSet<>(graph.priority);
        for (var anchor : anchors) frontier.addAll(graph.neighbors.getOrDefault(anchor, Set.of()));
        frontier.removeAll(anchors);
        if (frontier.size() > optionalLimit) {
            // Look back from ranked destinations. Their bridge may be an unranked
            // neighbor of a hub, even when that neighbor falls outside the shortlist.
            var probes = new HashSet<>(ranked);
            probes.removeAll(anchors);
            if (!probes.isEmpty()) graph.add(scope.adjacent(probes));
        } else if (!frontier.isEmpty()) {
            graph.add(scope.adjacent(frontier));
        }

        var start = Collections.min(anchors, graph.priority);
        var paths = graph.parents(Set.of(start));
        if (!paths.keySet().containsAll(anchors) || !paths.keySet().containsAll(dependencies)) {
            // A single live edge read avoids one database round trip per remaining hop.
            var complete = new RelationshipPaths(ranked);
            complete.add(scope.relationships());
            paths = complete.parents(Set.of(start));
        }
        var required = new LinkedHashSet<String>();
        var targets = new HashSet<>(anchors);
        for (var dependency : dependencies) {
            if (paths.containsKey(dependency)) targets.add(dependency);
        }
        for (var table : targets) {
            String node = table;
            while (node != null && required.add(node)) node = paths.get(node);
        }

        // Include a ranked neighbor only with its path. Fill unused slots with nearby
        // tables in breadth-first order, so unranked bridge tables precede their children.
        if (optionalLimit == 0) {
            var onlyRequired = Set.copyOf(required);
            return new Selection(onlyRequired, onlyRequired);
        }
        var local = graph.parents(anchors);
        var selected = new LinkedHashSet<>(required);
        long limit = (long) required.size() + optionalLimit;
        for (var table : ranked) {
            if (selected.size() >= limit) break;
            if (!local.containsKey(table) || selected.contains(table)) continue;
            var path = new ArrayDeque<String>();
            for (String node = table; !selected.contains(node); node = local.get(node)) path.addFirst(node);
            if (path.size() <= limit - selected.size()) selected.addAll(path);
        }
        for (var table : local.keySet()) {
            if (selected.size() >= limit) break;
            selected.add(table);
        }
        return new Selection(Set.copyOf(required), Collections.unmodifiableSet(selected));
    }

    // Each vertex enters the queue once. Root entries point to themselves.
    private Map<String, String> parents(Set<String> roots) {
        var parent = new LinkedHashMap<String, String>();
        var queue = new ArrayDeque<>(roots.stream().sorted(priority).toList());
        for (var root : queue) parent.put(root, root);
        while (!queue.isEmpty()) {
            var current = queue.removeFirst();
            for (var next : neighbors.getOrDefault(current, Set.of()))
                if (parent.putIfAbsent(next, current) == null) queue.addLast(next);
        }
        return parent;
    }
}
