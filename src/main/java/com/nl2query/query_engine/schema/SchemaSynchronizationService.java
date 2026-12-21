package com.nl2query.query_engine.schema;

import static com.nl2query.query_engine.schema.SchemaIngestionService.*;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.model.EmbeddingService;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.json.JsonMapper;

import java.util.*;

/**
 * Compares the extracted schema fingerprint with the active index, reuses unchanged vectors, and
 * embeds missing chunks. It publishes catalog metadata and vectors in one transaction so a failed
 * refresh preserves the previous version.
 */
@Service
public class SchemaSynchronizationService {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final SchemaIngestionService metadata;
    private final EmbeddingService embeddings;
    private final QueryEngineProperties.Embedding model;
    private final JsonMapper json;

    // Configures the schema publication transaction and embedding dependencies.
    public SchemaSynchronizationService(
            @Qualifier("knowledgeJdbcTemplate") JdbcTemplate db,
            @Qualifier("knowledgeTransactionManager") PlatformTransactionManager manager,
            SchemaIngestionService metadata,
            EmbeddingService embeddings,
            QueryEngineProperties settings,
            JsonMapper json) {
        this.db = db;
        tx = new TransactionTemplate(manager);
        this.metadata = metadata;
        this.embeddings = embeddings;
        model = settings.embedding();
        this.json = json;
    }

    /**
     * Summarizes the published schema version, metadata counts, and whether the existing index
     * was reused.
     */
    public record Report(
            long schemaVersion, int tables, int columns, int chunks, boolean unchanged) {}

    /**
     * Captures the current index fingerprint and counts to detect an unchanged schema or a
     * concurrent publication.
     */
    private record Active(long version, String fingerprint, int tables, int chunks) {}

    // Reads the active catalog version, fingerprint, and current-model counts.
    private Active current() {
        return db.queryForObject(
                """
                select version_number,schema_fingerprint,
                (select count(*) from schema_catalog where schema_version=v.version_number),
                (select count(*) from schema_embeddings where schema_version=v.version_number and is_active and embedding_model_version=?)
                from schema_version v where status='ACTIVE'
                """,
                (rs, i) -> new Active(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4)),
                model.identity());
    }

    // Checks that both vector columns match the configured embedding dimension.
    public void checkDimensions() {
        var dimensions =
                db.queryForList(
                        """
                        select format_type(atttypid,atttypmod) from pg_attribute
                        where attrelid in ('public.schema_embeddings'::regclass,'public.query_embeddings'::regclass)
                        and attname='embedding' and not attisdropped
                        """,
                        String.class);
        if (dimensions.size() != 2
                || dimensions.stream()
                        .anyMatch(d -> !d.equals("vector(" + model.dimensions() + ")")))
            throw ApiException.unavailable("Database vector dimensions do not match configuration");
    }

    // Before independent model configuration the fingerprint also covered the vector identity.
    // Recognize those catalogs without forcing a new schema version on the first model change.
    private boolean sameSchema(Active active, String snapshot, String fingerprint) {
        if (fingerprint.equals(active.fingerprint())) return true;
        if (active.fingerprint() == null) return false;
        return db.queryForList("""
                select distinct embedding_model_version from schema_embeddings where schema_version=?
                """, String.class, active.version()).stream()
                .anyMatch(identity -> hash(snapshot + identity).equals(active.fingerprint()));
    }

    // Reuses the current index or builds and publishes a compatible one.
    public synchronized Report sync() {
        checkDimensions();
        var snapshot = metadata.extract();
        var active = current();
        String fingerprint = hash(snapshot.toString());
        int count = snapshot.chunks().size();
        int columns = snapshot.chunks().stream().mapToInt(c -> c.columns().size()).sum();
        boolean same = active.tables() == count && sameSchema(active, snapshot.toString(), fingerprint);
        if (same && active.chunks() == count)
            return new Report(active.version(), count, columns, count, true);
        var vectors = vectorsFor(snapshot, active);
        return tx.execute(status -> {
            lockCurrentVersion(active);
            long version;
            if (same) {
                version = active.version();
                refreshVectors(snapshot, vectors, version);
            } else {
                version = publishVersion(snapshot, vectors, active, fingerprint);
            }
            return new Report(version, count, columns, count, false);
        });
    }

    // Locks the version table and rejects a sync based on an outdated snapshot.
    private void lockCurrentVersion(Active active) {
        db.execute("lock table schema_version in share row exclusive mode");
        if (!current().equals(active))
            throw new ApiException(409, "CONCURRENT_SYNC", "Schema changed. Retry sync.");
    }

    // Updates vectors for the current model against the existing catalog.
    private void refreshVectors(Snapshot snapshot, List<String> vectors, long version) {
        // Keep other models' indexes available for rollback. The current identity
        // scopes all retrieval, feedback and cache reads.
        var ids = new HashMap<String, UUID>();
        db.query("""
                select schema_name||'.'||physical_name,table_id from schema_catalog
                where schema_version=?
                """, rs -> { ids.put(rs.getString(1), rs.getObject(2, UUID.class)); }, version);
        saveVectors(snapshot, vectors, version, ids);
    }

    // Writes and activates a schema version inside the publication transaction.
    private long publishVersion(Snapshot snapshot, List<String> vectors, Active active, String fingerprint) {
        long version = active.version();
        boolean bootstrap =
                version == 1 && active.tables() == 0 && active.chunks() == 0;
        if (!bootstrap) {
            version =
                    db.queryForObject(
                            "select max(version_number)+1 from schema_version",
                            Long.class);
            db.update(
                    "insert into schema_version(version_number,status) values"
                        + " (?,'BUILDING')",
                    version);
        }
        save(snapshot, vectors, version);
        if (!bootstrap)
            db.update(
                    "update schema_version set status='ARCHIVED' where"
                        + " status='ACTIVE'");
        db.update(
                "update schema_version set"
                    + " status='ACTIVE',schema_fingerprint=?,activated_at=now() where"
                    + " version_number=?",
                fingerprint,
                version);
        return version;
    }

    // Reuses unchanged vectors and batches requests for missing embeddings.
    private List<String> vectorsFor(Snapshot snapshot, Active active) {
        var reusable = new HashMap<String, String>();
        db.query(
                """
                select chunk_hash,embedding::text as literal from schema_embeddings
                where schema_version=? and embedding_model_version=? and is_active and chunk_type='TABLE'
                """,
                rs -> {
                    reusable.put(rs.getString(1), rs.getString(2));
                },
                active.version(),
                model.identity());
        var missing =
                snapshot.chunks().stream()
                        .map(Chunk::text)
                        .filter(text -> !reusable.containsKey(hash(text)))
                        .toList();
        // Bound each provider request even on the first sync of a large database.
        final int batchSize = 32;
        for (int start = 0; start < missing.size(); start += batchSize) {
            var texts = missing.subList(start, Math.min(start + batchSize, missing.size()));
            var batch = embeddings.batch(texts);
            for (int i = 0; i < texts.size(); i++) reusable.put(hash(texts.get(i)), batch.get(i));
        }
        return snapshot.chunks().stream().map(c -> reusable.get(hash(c.text()))).toList();
    }

    // Writes catalog metadata, vectors and approved links in publication order.
    private void save(Snapshot snapshot, List<String> vectors, long version) {
        var ids = new HashMap<String, UUID>();
        for (Chunk chunk : snapshot.chunks()) {
            UUID id = saveTable(snapshot.database(), chunk, version);
            ids.put(chunk.table(), id);
            saveColumns(id, chunk);
            saveAliases(id, chunk);
        }
        saveVectors(snapshot, vectors, version, ids);
        saveRelationships(snapshot, ids);
    }

    // Inserts a queryable table and returns its catalog identifier.
    private UUID saveTable(String database, Chunk chunk, long version) {
        var parts = chunk.table().split("[.]");
        UUID id = UUID.randomUUID();
        db.update(
                """
                insert into schema_catalog(table_id,database_name,schema_name,physical_name,logical_name,business_domain,
                description,is_queryable,schema_version,table_fingerprint) values (?,?,?,?,?,?,?,true,?,?)
                """,
                id,
                database,
                parts[0],
                parts[1],
                chunk.name(),
                chunk.domain(),
                chunk.description(),
                version,
                hash(chunk.toString()));
        return id;
    }

    // Inserts column metadata for a catalog table.
    private void saveColumns(UUID id, Chunk chunk) {
        for (var c : chunk.columns())
            db.update(
                    """
                    insert into column_catalog(table_id,column_name,logical_name,data_type,ordinal_position,description,
                    is_nullable,is_primary_key,is_foreign_key,is_queryable) values (?,?,?,?,?,?,?,?,?,true)
                    """,
                    id,
                    c.name(),
                    c.name().replace('_', ' '),
                    c.type(),
                    c.position(),
                    c.description(),
                    c.nullable(),
                    c.primary(),
                    c.foreign());
    }

    // Inserts the verified aliases generated for a catalog table.
    private void saveAliases(UUID id, Chunk chunk) {
        for (var alias : chunk.aliases())
            db.update(
                    "insert into schema_alias(table_id,alias_name,is_verified,alias_source) values"
                        + " (?,?,true,'GENERATED')",
                    id,
                    alias);
    }

    // Stores the approved relationships using their new catalog identifiers.
    private void saveRelationships(Snapshot snapshot, Map<String, UUID> ids) {
        snapshot.constraints()
                .forEach(
                        (link, name) ->
                                db.update(
                                        """
                                        insert into schema_relationship(source_table_id,target_table_id,relationship_name,join_columns,relationship_type,is_approved)
                                        values (?,?,?,cast(? as jsonb),'MANY_TO_ONE',true)
                                        """,
                                        ids.get(link.source()),
                                        ids.get(link.target()),
                                        name,
                                        json.writeValueAsString(
                                                List.of(
                                                        Map.of(
                                                                "sourceColumn",
                                                                link.sourceColumn(),
                                                                "targetColumn",
                                                                link.targetColumn())))));
    }

    // Upserts the table vectors for this schema and embedding model.
    private void saveVectors(Snapshot snapshot, List<String> vectors, long version, Map<String, UUID> ids) {
        int index = 0;
        for (Chunk chunk : snapshot.chunks()) {
            db.update(
                    """
                    insert into schema_embeddings(table_id,chunk_type,business_domain,content,embedding,metadata,chunk_hash,schema_version,embedding_model_version)
                    values (?,'TABLE',?,?,cast(? as vector),cast(? as jsonb),?,?,?)
                    on conflict(chunk_hash,schema_version,embedding_model_version) do update
                    set embedding=excluded.embedding,is_active=true
                    """,
                    ids.get(chunk.table()),
                    chunk.domain(),
                    chunk.text(),
                    vectors.get(index++),
                    json.writeValueAsString(Map.of("table", chunk.table())),
                    hash(chunk.text()),
                    version,
                    model.identity());
        }
    }
}
