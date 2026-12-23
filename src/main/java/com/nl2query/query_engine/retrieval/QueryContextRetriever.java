package com.nl2query.query_engine.retrieval;

import com.nl2query.query_engine.audit.QueryAuditService;
import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.common.JoinIssue;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.execution.SqlValidator;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Scope;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Version;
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

    // Configures schema retrieval, example validation, and business rule lookup.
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
            List<BusinessRules.Rule> rules, Set<String> requiredTables, JoinIssue joinIssue) {
        public Context(Access access, List<UUID> chunks, List<Candidate> candidates,
                List<BusinessRules.Rule> rules, Set<String> requiredTables) {
            this(access, chunks, candidates, rules, requiredTables, null);
        }


        public Context(Access access, List<UUID> chunks, List<Candidate> candidates, List<BusinessRules.Rule> rules) {
            this(access, chunks, candidates, rules, access.columns().keySet());
        }

        // Creates retrieval context without business rules.
        public Context(Access access, List<UUID> chunks, List<Candidate> candidates) {
            this(access, chunks, candidates, List.of());
        }

        // Returns distinct definitions for the selected business rules.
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

    // Selects a schema scope and retrieves the rules and examples for generation.
    public Context retrieve(String question, String vector, Scope access, boolean includeExamples) {
        String words = " " + question.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]+", " ") + " ";
        var chunks = findChunks(words, vector, access);
        if (chunks.isEmpty()) throw ApiException.unavailable("Schema index (run schema sync)");
        var matches = matchTables(words, chunks);
        // Only question anchors trigger default business rules. Path and optional tables cannot.
        var anchors = matches.isEmpty() ? Set.of(chunks.getFirst().table()) : Set.copyOf(matches);
        var ranked = chunks.stream().map(Chunk::table).toList();
        var dependencies = rules.dependencies(question, anchors, config.maxRules());
        var selection = RelationshipPaths.select(access, anchors, dependencies, ranked, config.maxOptionalTables());
        // Even a minimal prompt must name every required table.
        if (selection.required().stream().mapToLong(String::length).sum() > config.maxContextChars())
            throw ApiException.contextTooLarge();
        var scoped = access.restrict(selection.tables());
        if (scoped.isEmpty() || !scoped.columns().keySet().containsAll(selection.required()))
            throw ApiException.unavailable("Schema index (run schema sync)");
        checkConnectedDomains(chunks, matches, scoped);
        var ids = chunks.stream().filter(c -> scoped.contains(c.table())).map(Chunk::id).toList();
        var applicable = rules.select(question, anchors, scoped, config.maxRules());
        var candidates = includeExamples ? findExamples(vector, scoped, access.version()) : List.<Candidate>of();
        return new Context(scoped, ids, candidates, applicable, selection.required());
    }

    // Loads permitted table chunks ranked by verified aliases and vector similarity.
    private List<Chunk> findChunks(String words, String vector, Scope access) {
        var v = access.version();
        return
                db
                        .query(
                                """
                                with ranked as (
                                select t.schema_name||'.'||t.physical_name as table_name,e.chunk_id,
                                       matches.names,coalesce(t.business_domain,t.schema_name) as domain,
                                       row_number() over (order by e.embedding <=> cast(? as vector), e.chunk_id) as position
                                from schema_embeddings e join schema_catalog t using(table_id)
                                cross join lateral (
                                    select array_agg(lower(a.alias_name)) as names
                                    from schema_alias a where a.table_id=t.table_id and a.is_verified
                                      and a.alias_type='TABLE' and strpos(?, ' '||lower(a.alias_name)||' ')>0
                                ) matches
                                where e.is_active and t.is_queryable and e.schema_version=? and t.schema_version=?
                                  and e.embedding_model_version=? and e.chunk_type='TABLE'
                                  and exists (select from column_catalog c where c.table_id=t.table_id
                                              and c.is_queryable and not c.is_sensitive)
                                )
                                select table_name,chunk_id,names,domain from ranked
                                where names is not null or position <= ?
                                order by position
                                """,
                                (rs, i) -> {
                                    var names = rs.getArray(3);
                                    return new Chunk(rs.getString(1), rs.getObject(2, UUID.class),
                                            names == null ? List.of() : List.of((String[]) names.getArray()),
                                            rs.getString(4));
                                },
                                vector,
                                words,
                                v.schema(),
                                v.schema(),
                                v.model(),
                                config.topK())
                        .stream()
                        .filter(c -> access.contains(c.table()))
                        .toList();
    }

    // Requests clarification when the named domains have no approved connection.
    private void checkConnectedDomains(List<Chunk> chunks, Set<String> matches, Access scoped) {
        if (chunks.stream().filter(c -> matches.contains(c.table())).map(Chunk::domain).distinct().count() > 1
                && !connected(matches, scoped.joins()))
            throw new ApiException(
                    422, "CLARIFICATION_REQUIRED", "UNRELATED_DOMAINS",
                    "I couldn't connect these business areas using the available relationships. Which area should I query first?");
    }

    // Retrieves candidate examples compatible with the current schema and embedding model.
    private List<Candidate> findExamples(String vector, Access scoped,
            Version v) {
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
        return validateExamples(candidates, scoped);
    }

    // Retains examples whose audited SQL is still valid in the selected schema.
    private List<Candidate> validateExamples(List<Map<String, Object>> candidates, Access scoped) {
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
        return List.copyOf(validatedCandidates);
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

    // Checks whether approved relationships connect all named tables.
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
