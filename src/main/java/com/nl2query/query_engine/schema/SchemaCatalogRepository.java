package com.nl2query.query_engine.schema;

import com.nl2query.query_engine.config.QueryEngineProperties;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import java.util.*;

/**
 * Reads active schema and policy versions from the knowledge database. The versioned catalog
 * supplies all queryable fields, primary keys, approved joins and business labels.
 */
@Repository
public class SchemaCatalogRepository {
    private final JdbcTemplate db;
    private final String model;
    private final CategoryCatalog categories;
    private volatile Directory cached;

    // Connects catalog reads to JDBC and the configured embedding identity.
    public SchemaCatalogRepository(@Qualifier("knowledgeJdbcTemplate") JdbcTemplate db, QueryEngineProperties settings) {
        this(db, settings, null);
    }

    @Autowired
    public SchemaCatalogRepository(@Qualifier("knowledgeJdbcTemplate") JdbcTemplate db,
            QueryEngineProperties settings, CategoryCatalog categories) {
        this.categories = categories;
        this.db = db;
        model = settings.embedding().identity();
    }

    /**
     * Identifies the active schema, policy, and embedding model used to select compatible
     * templates and vectors.
     */
    public record Version(long schema, long policy, String model) {}

    /** A catalog directory can locate tables, but only a restricted Access grants permissions. */
    public interface Scope {
        Version version();
        boolean isEmpty();
        boolean contains(String table);
        List<SchemaLink> adjacent(Set<String> tables);
        List<SchemaLink> relationships();
        Access restrict(Set<String> tables);
    }

    /**
     * Holds the approved columns, join relationships, and display labels for a version.
     * Retrieval can narrow this view to the tables selected for one question.
     */
    public record Access(
            Version version,
            Map<String, Map<String, String>> columns,
            List<SchemaLink> joins,
            Map<String, String> primaryKeys,
            Map<String, String> labels,
            Map<String, List<String>> compositeKeys,
            Map<String, CategoryCatalog.Domain> categories) implements Scope {
        public boolean isEmpty() { return columns.isEmpty(); }
        public boolean contains(String table) { return columns.containsKey(table); }

        public List<SchemaLink> relationships() { return joins; }

        public List<SchemaLink> adjacent(Set<String> tables) {
            return joins.stream().filter(link -> tables.contains(link.source()) || tables.contains(link.target())).toList();
        }

        public Access(Version version, Map<String, Map<String, String>> columns,
                List<SchemaLink> joins, Map<String, String> primaryKeys, Map<String, String> labels) {
            this(version, columns, joins, primaryKeys, labels, Map.of(), Map.of());
        }

        // Creates an access view with default labels.
        public Access(Version version, Map<String, Map<String, String>> columns,
                List<SchemaLink> joins, Map<String, String> primaryKeys) {
            this(version, columns, joins, primaryKeys, Map.of());
        }

        // Returns a catalog label or derives it from the physical name.
        public String label(String key) {
            return labels.getOrDefault(key, key.substring(key.lastIndexOf('.') + 1).replace('_', ' '));
        }

        // Returns the table's single-column primary key when known.
        public Optional<String> primaryKey(String table) {
            return Optional.ofNullable(primaryKeys.get(table));
        }

        // Narrows the access view to the selected tables, fields, keys, and links.
        public Access restrict(Set<String> tables) {
            var selected = new TreeMap<String, Map<String, String>>();
            var keys = new TreeMap<String, String>();
            var composite = new TreeMap<String, List<String>>();
            var names = new HashMap<String, String>();
            var domains = new HashMap<String, CategoryCatalog.Domain>();
            for (String table : tables) {
                var fields = columns.get(table);
                if (fields == null) continue;
                selected.put(table, fields);
                if (primaryKeys.containsKey(table)) keys.put(table, primaryKeys.get(table));
                if (compositeKeys.containsKey(table)) composite.put(table, compositeKeys.get(table));
                names.put(table, label(table));
                for (String field : fields.keySet()) {
                    String name = table + "." + field;
                    names.put(name, label(name));
                    if (categories.containsKey(name)) domains.put(name, categories.get(name));
                }
            }
            var links = joins.stream().filter(link -> selected.containsKey(link.source())
                    && selected.containsKey(link.target())).toList();
            return new Access(version, selected, links, keys, names, composite, domains);
        }
    }

    // Reads the active schema and policy versions with the current model identity.
    public Version version() {
        return db.queryForObject(
                """
                select s.version_number,p.version_number from schema_version s cross join policy_version p
                where s.status='ACTIVE' and p.status='ACTIVE'
                """,
                (rs, i) -> new Version(rs.getLong(1), rs.getLong(2), model));
    }

    // Cache only identities published by schema sync. Visibility, approvals and business
    // constraints can change without a new schema version and are read on every restriction.
    public Scope scope(Version version) {
        return directory(version);
    }

    private Directory directory(Version version) {
        var directory = cached;
        if (directory != null && directory.version().equals(version)) return directory;
        return loadDirectory(version);
    }

    private synchronized Directory loadDirectory(Version version) {
        if (cached != null && cached.version().equals(version)) return cached;
        var ids = new HashMap<String, UUID>();
        db.query("""
                select schema_name||'.'||physical_name, table_id
                from schema_catalog where schema_version=?
                """, rs -> { ids.put(rs.getString(1), rs.getObject(2, UUID.class)); }, version.schema());
        var directory = new Directory(version, Map.copyOf(ids));
        // Initial sync can populate an empty catalog without changing the bootstrap version.
        if (!ids.isEmpty()) cached = directory;
        return directory;
    }

    private final class Directory implements Scope {
        private final Version version;
        private final Map<String, UUID> ids;

        Directory(Version version, Map<String, UUID> ids) {
            this.version = version;
            this.ids = ids;
        }

        public Version version() { return version; }
        public boolean isEmpty() { return ids.isEmpty(); }
        public boolean contains(String table) { return ids.containsKey(table); }

        private UUID[] resolve(Set<String> tables) {
            return tables.stream().map(ids::get).filter(Objects::nonNull).toArray(UUID[]::new);
        }

        // A distant path needs only approved endpoints, never all table definitions.
        public List<SchemaLink> relationships() {
            return loadRelationships(version, null, false);
        }

        public List<SchemaLink> adjacent(Set<String> tables) {
            return loadRelationships(version, resolve(tables), true);
        }

        public Access restrict(Set<String> tables) {
            return loadAccess(version, resolve(tables));
        }
    }

    // Explicit full snapshots remain available for callers inspecting the entire catalog.
    public Access access(Version version) {
        var directory = directory(version);
        return directory.restrict(directory.ids.keySet());
    }

    private Access loadAccess(Version v, UUID[] ids) {
        if (ids.length == 0) return new Access(v, Map.of(), List.of(), Map.of());
        var columns = new TreeMap<String, Map<String, String>>();
        var keys = new TreeMap<String, String>();
        var labels = new HashMap<String, String>();
        var composite = new TreeMap<String, List<String>>();
        loadColumns(v, ids, columns, keys, labels, composite);
        var links = loadRelationships(v, ids, false).stream()
                .filter(link -> link.columns().stream().allMatch(pair ->
                        columns.getOrDefault(link.source(), Map.of()).containsKey(pair.sourceColumn())
                        && columns.getOrDefault(link.target(), Map.of()).containsKey(pair.targetColumn())))
                .toList();
        return new Access(v, columns, links, keys, labels, composite,
                categories == null ? Map.of() : categories.read(columns));
    }

    // Expose a composite grouping key only when every component is readable.
    private void loadColumns(Version v, UUID[] ids, Map<String, Map<String, String>> columns,
            Map<String, String> keys, Map<String, String> labels, Map<String, List<String>> composite) {
        db.query(
                """
                select schema_name||'.'||physical_name,c.column_name,c.data_type,
                       c.is_primary_key AND NOT EXISTS (
                           SELECT FROM column_catalog other WHERE other.table_id = c.table_id
                             AND other.is_primary_key AND other.column_id <> c.column_id
                       ) AS single_pk, t.logical_name, c.logical_name,
                       c.is_primary_key AND NOT EXISTS (
                           SELECT FROM column_catalog other WHERE other.table_id = c.table_id
                             AND other.is_primary_key AND (other.is_queryable IS NOT TRUE OR other.is_sensitive IS NOT FALSE)
                       ) AS visible_key
                from schema_catalog t join column_catalog c using(table_id)
                where t.schema_version=? and t.table_id = ANY(?) and t.is_queryable and c.is_queryable and not c.is_sensitive
                order by 1, c.ordinal_position
                """,
                rs -> {
                    String table = rs.getString(1), col = rs.getString(2);
                    columns.computeIfAbsent(table, key -> new TreeMap<>()).put(col, rs.getString(3));
                    if (rs.getBoolean("single_pk")) keys.put(table, col);
                    else if (rs.getBoolean("visible_key"))
                        composite.computeIfAbsent(table, ignored -> new ArrayList<>()).add(col);
                    if (rs.getString(5) != null) labels.put(table, rs.getString(5));
                    if (rs.getString(6) != null) labels.put(table + "." + col, rs.getString(6));
                },
                v.schema(), new SqlArrayValue("uuid", (Object[]) ids));
    }

    // Expansion needs either endpoint in the frontier. Validation needs both in scope.
    // Never traverse a relationship through an unreadable key.
    private List<SchemaLink> loadRelationships(Version v, UUID[] ids, boolean expand) {
        if (ids != null && ids.length == 0) return List.of();
        String endpoints = ids == null ? "" : expand
                ? "and (r.source_table_id = ANY(?) OR r.target_table_id = ANY(?))"
                : "and r.source_table_id = ANY(?) and r.target_table_id = ANY(?)";
        String sql = """
                select s.schema_name||'.'||s.physical_name,t.schema_name||'.'||t.physical_name,
                    keys.sources, keys.targets
                from schema_relationship r join schema_catalog s on s.table_id=r.source_table_id
                join schema_catalog t on t.table_id=r.target_table_id
                cross join lateral (
                    select array_agg(a.column_name order by j.pos) as sources,
                           array_agg(b.column_name order by j.pos) as targets
                    from jsonb_array_elements(r.join_columns) with ordinality j(pair,pos)
                    join column_catalog a on a.table_id=s.table_id and a.column_name=j.pair->>'sourceColumn'
                    join column_catalog b on b.table_id=t.table_id and b.column_name=j.pair->>'targetColumn'
                    where a.is_queryable and not a.is_sensitive and b.is_queryable and not b.is_sensitive
                    having count(*) = jsonb_array_length(r.join_columns) and count(*) > 0
                       and count(distinct a.column_name) = count(*) and count(distinct b.column_name) = count(*)
                ) keys
                where r.is_approved and s.schema_version=? and t.schema_version=?
                  %s
                  and s.table_id <> t.table_id and s.is_queryable and t.is_queryable
                order by 1, 2, 3, 4
                """.formatted(endpoints);
        Object[] args = ids == null ? new Object[]{v.schema(), v.schema()}
                : new Object[]{v.schema(), v.schema(), new SqlArrayValue("uuid", (Object[]) ids),
                        new SqlArrayValue("uuid", (Object[]) ids)};
        return db.query(sql, (rs, i) -> {
            var sources = (String[]) rs.getArray(3).getArray();
            var targets = (String[]) rs.getArray(4).getArray();
            var pairs = new ArrayList<SchemaLink.Pair>();
            for (int n = 0; n < sources.length; n++) pairs.add(new SchemaLink.Pair(sources[n], targets[n]));
            return new SchemaLink(rs.getString(1), rs.getString(2), pairs);
        }, args);
    }
}
