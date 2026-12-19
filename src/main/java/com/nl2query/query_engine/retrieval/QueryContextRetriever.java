package com.nl2query.query_engine.retrieval;

import com.nl2query.query_engine.audit.QueryAuditService;
import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.execution.SqlValidator;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;
import com.nl2query.query_engine.schema.SchemaLink;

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
    private final BusinessRules rules;
    private final QueryEngineProperties.Retrieval config;
    private final QueryEngineProperties.Semantic semantic;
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
        rules = new BusinessRules(db);
        config = settings.retrieval();
        semantic = settings.semanticCache();
    }

    /**
     * Passes selected schema permissions, chunk IDs, business rules and approved SQL examples to
     * the generation workflow.
     */
    public record Context(Access access, List<UUID> chunks, List<Candidate> candidates,
            List<BusinessRules.Rule> rules) {
        public Context(Access access, List<UUID> chunks, List<Candidate> candidates) {
            this(access, chunks, candidates, List.of());
        }

        public List<String> definitions() {
            return rules.stream().map(BusinessRules.Rule::definition).distinct().toList();
        }

        // Prompts receive only distinct SQL templates, never prior questions or bindings.
        public List<String> examples() {
            return candidates.stream().map(Candidate::sql).distinct().toList();
        }
    }

    public record Candidate(UUID templateId, String question, String sql, double similarity) {}

    /**
     * Carries verified aliases found in the question alongside each candidate table.
     */
    private record Chunk(String table, UUID id, List<String> aliases, String domain) {}

    public Context retrieve(String question, String vector, Access access, boolean includeExamples) {
        var v = access.version();
        String words = " " + question.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]+", " ") + " ";
        var chunks =
                db
                        .query(
                                """
                                select t.schema_name||'.'||t.physical_name,e.chunk_id,
                                       matches.names,coalesce(t.business_domain,t.schema_name)
                                from schema_embeddings e join schema_catalog t using(table_id)
                                cross join lateral (
                                    select array_agg(lower(a.alias_name)) as names
                                    from schema_alias a where a.table_id=t.table_id and a.is_verified
                                      and a.alias_type='TABLE' and strpos(?, ' '||lower(a.alias_name)||' ')>0
                                ) matches
                                where e.is_active and t.is_queryable and e.schema_version=? and t.schema_version=?
                                  and e.embedding_model_version=? and e.chunk_type='TABLE'
                                order by (matches.names is not null) desc,e.embedding <=> cast(? as vector) limit ?
                                """,
                                (rs, i) -> {
                                    var names = rs.getArray(3);
                                    return new Chunk(rs.getString(1), rs.getObject(2, UUID.class),
                                            names == null ? List.of() : List.of((String[]) names.getArray()),
                                            rs.getString(4));
                                },
                                words,
                                v.schema(),
                                v.schema(),
                                v.model(),
                                vector,
                                config.topK())
                        .stream()
                        .filter(c -> access.columns().containsKey(c.table()))
                        .toList();
        if (chunks.isEmpty()) throw ApiException.unavailable("Schema index (run schema sync)");
        var matches = matchTables(words, chunks);
        var selected = new HashSet<>(matches);
        if (selected.isEmpty()) selected.add(chunks.getFirst().table());
        // Neighbors can supply required fields, but cannot trigger unrelated default rules.
        var anchors = Set.copyOf(selected);
        // Keep independent domains separate, but allow explicit foreign keys across schemas.
        for (int hop = 0; hop < 2; hop++) {
            var prior = Set.copyOf(selected);
            for (SchemaLink l : access.joins())
                if (prior.contains(l.source()) || prior.contains(l.target())) {
                    selected.add(l.source());
                    selected.add(l.target());
                }
        }
        var scoped = access.restrict(selected);
        if (chunks.stream().filter(c -> matches.contains(c.table())).map(Chunk::domain).distinct().count() > 1
                && !connected(matches, scoped.joins()))
            throw new ApiException(
                    422, "CLARIFICATION_REQUIRED", "UNRELATED_DOMAINS",
                    "I couldn't connect these business areas using the available relationships. Which area should I query first?");
        var ids = chunks.stream().filter(c -> selected.contains(c.table())).map(Chunk::id).toList();
        var applicable = rules.select(question, anchors, scoped, config.maxRules());
        if (!includeExamples) return new Context(scoped, ids, List.of(), applicable);
        var candidates =
                db.queryForList(
                        """
                        select t.template_id,t.sql_template,e.original_question,e.source_query_id,h.user_id,
                               1-(e.embedding <=> q.input) as similarity
                        from query_embeddings e join sql_templates t using(template_id)
                        join query_history h on h.query_id=e.source_query_id and h.execution_status='SUCCESS'
                        cross join (select cast(? as vector) as input) q
                        where t.status in ('ACTIVE','EXAMPLE_ONLY') and t.schema_version=? and t.policy_version=?
                        and e.embedding_model_version=? and 1-(e.embedding <=> q.input) >= ?
                        order by e.embedding <=> q.input,e.embedding_id limit ?
                        """,
                        vector,
                        v.schema(),
                        v.policy(),
                        v.model(),
                        semantic.exampleRetrievalThreshold(),
                        semantic.topK());
        var validatedCandidates = new ArrayList<Candidate>();
        for (var row : candidates) {
            try {
                var source =
                        history.get((UUID) row.get("source_query_id"), (String) row.get("user_id"));
                if (source.executed() == null
                        || !source.executed().sql().equals(row.get("sql_template"))) {
                    continue;
                }
                validator.validate(source.executed(), scoped);
                validatedCandidates.add(new Candidate((UUID) row.get("template_id"),
                        (String) row.get("original_question"), source.executed().sql(),
                        ((Number) row.get("similarity")).doubleValue()));
            } catch (ApiException rejected) {
            }
        }
        return new Context(scoped, ids, List.copyOf(validatedCandidates), applicable);
    }

    // Match "staff members" before "members". An independent mention of the shorter
    // phrase or multiple tables sharing one alias can still require clarification.
    private Set<String> matchTables(String words, List<Chunk> chunks) {
        var aliases = chunks.stream().flatMap(c -> c.aliases().stream()).distinct()
                .sorted(Comparator.comparingInt(String::length).reversed().thenComparing(String::compareTo))
                .toList();
        var matched = new HashSet<String>();
        for (String alias : aliases) {
            String phrase = " " + alias + " ";
            if (words.contains(phrase)) {
                matched.add(alias);
                words = words.replace(phrase, " | ");
            }
        }
        var tables = new HashSet<String>();
        for (var chunk : chunks)
            if (!Collections.disjoint(chunk.aliases(), matched)) tables.add(chunk.table());
        return tables;
    }

    private boolean connected(Set<String> matches, List<SchemaLink> links) {
        Set<String> reached = new HashSet<>();
        reached.add(matches.iterator().next());
        int previous;
        do {
            previous = reached.size();
            for (var link : links) {
                if (reached.contains(link.source())) reached.add(link.target());
                if (reached.contains(link.target())) reached.add(link.source());
            }
        } while (reached.size() != previous);
        return reached.containsAll(matches);
    }
}
