package com.nl2query.query_engine.retrieval;

import static com.nl2query.query_engine.schema.SchemaAllowlist.*;

import com.nl2query.query_engine.audit.QueryAuditService;
import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.execution.SqlValidator;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;
import com.nl2query.query_engine.schema.SchemaAllowlist.Link;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Selects approved schema chunks using verified aliases and vector distance, then follows
 * approved foreign keys to include related tables. It revalidates accepted SQL examples against
 * the selected schema before adding them to the prompt context.
 */
@Service
public class QueryContextRetriever {
    private final JdbcTemplate db;
    private final QueryEngineProperties.Retrieval config;
    private final SqlValidator validator;
    private final QueryAuditService history;

    public QueryContextRetriever(
            @Qualifier("knowledgeJdbcTemplate") JdbcTemplate db,
            QueryEngineProperties settings,
            SqlValidator validator,
            QueryAuditService history) {
        this.validator = validator;
        this.history = history;
        this.db = db;
        config = settings.retrieval();
    }

    /**
     * Passes the selected schema permissions, matching chunk IDs, and approved SQL examples to
     * the generation workflow.
     */
    public record Context(Access access, List<UUID> chunks, List<String> examples) {}

    /**
     * Identifies a retrieved table chunk and records whether the question contained a verified
     * alias.
     */
    private record Chunk(String table, UUID id, boolean exact) {}

    public Context retrieve(String question, String vector, Access access) {
        var v = access.version();
        var chunks =
                db
                        .query(
                                """
                                select t.schema_name||'.'||t.physical_name,e.chunk_id,
                                exists(select 1 from schema_alias a where a.table_id=t.table_id and a.is_verified
                                  and a.alias_type='TABLE' and strpos(' '||regexp_replace(lower(?),'[^a-z0-9_]+',' ','g')||' ',
                                  ' '||lower(a.alias_name)||' ')>0) as exact
                                from schema_embeddings e join schema_catalog t using(table_id)
                                where e.is_active and t.is_queryable and e.schema_version=? and t.schema_version=?
                                  and e.embedding_model_version=? and e.chunk_type='TABLE'
                                order by exact desc,e.embedding <=> cast(? as vector) limit ?
                                """,
                                (rs, i) ->
                                        new Chunk(
                                                rs.getString(1),
                                                rs.getObject(2, UUID.class),
                                                rs.getBoolean(3)),
                                question,
                                v.schema(),
                                v.schema(),
                                v.model(),
                                vector,
                                config.topK())
                        .stream()
                        .filter(c -> access.columns().containsKey(c.table()))
                        .toList();
        if (chunks.isEmpty()) throw ApiException.unavailable("Schema index (run schema sync)");
        Set<String> selected = new HashSet<>();
        for (var c : chunks) if (c.exact()) selected.add(c.table());
        if (selected.isEmpty()) selected.add(chunks.getFirst().table());
        if (selected.size() > 1 && selected.contains(EMPLOYEE))
            throw new ApiException(
                    422, "CLARIFICATION_REQUIRED", "Which business domain should be queried?");
        // Two hops cover the department -> student -> marks path.
        for (int hop = 0; hop < 2; hop++) {
            var prior = Set.copyOf(selected);
            for (Link l : access.joins())
                if (prior.contains(l.source()) || prior.contains(l.target())) {
                    selected.add(l.source());
                    selected.add(l.target());
                }
        }
        var ids = chunks.stream().filter(c -> selected.contains(c.table())).map(Chunk::id).toList();
        var scoped = access.restrict(selected);
        var candidates =
                db.queryForList(
                        """
                        select t.sql_template,e.source_query_id,h.user_id from query_embeddings e join sql_templates t using(template_id)
                        join query_history h on h.query_id=e.source_query_id and h.execution_status='SUCCESS'
                        where t.status in ('ACTIVE','EXAMPLE_ONLY') and t.schema_version=? and t.policy_version=?
                        and e.embedding_model_version=? and 1-(e.embedding <=> cast(? as vector))>0.75
                        order by e.embedding <=> cast(? as vector) limit 3
                        """,
                        v.schema(),
                        v.policy(),
                        v.model(),
                        vector,
                        vector);
        var examples = new LinkedHashSet<String>();
        for (var row : candidates) {
            try {
                var source =
                        history.get((UUID) row.get("source_query_id"), (String) row.get("user_id"));
                if (source.executed() == null
                        || !source.executed().sql().equals(row.get("sql_template"))) continue;
                validator.validate(source.executed(), scoped);
                examples.add(source.executed().sql());
            } catch (ApiException ignored) {
                // A revoked column or an unrelated example cannot enter this prompt.
            }
        }
        return new Context(scoped, ids, List.copyOf(examples));
    }
}
