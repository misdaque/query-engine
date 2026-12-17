package com.nl2query.query_engine.cache;

import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.execution.ParameterizedQuery;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Version;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import tools.jackson.databind.json.JsonMapper;

import java.util.*;

/**
 * Looks up active SQL templates for the current schema, policy, and embedding model. It checks
 * the query signature, SQL, and parameter types before reusing a template with values from the
 * incoming question.
 */
@Service
public class SqlTemplateCache {
    private final JdbcTemplate db;
    private final JsonMapper json;
    private final QueryEngineProperties.Semantic config;

    public SqlTemplateCache(
            @Qualifier("knowledgeJdbcTemplate") JdbcTemplate db,
            JsonMapper json,
            QueryEngineProperties settings) {
        this.db = db;
        this.json = json;
        this.config = settings.semanticCache();
    }

    /**
     * Records a candidate template's similarity score and the reason it matched or was skipped.
     */
    public record Candidate(UUID templateId, double score, String reason) {}

    /**
     * Pairs the selected template with freshly bound query values. Exact matches omit the
     * similarity score.
     */
    public record Hit(UUID templateId, Double score, ParameterizedQuery query) {}

    /**
     * Summarizes the lookup outcome, evaluated candidates, and selected template when reuse
     * succeeds.
     */
    public record Search(Hit hit, List<Candidate> candidates, String outcome) {
        public static Search disabled() {
            return new Search(null, List.of(), "DISABLED");
        }
    }

    public Search search(
            String question, Optional<EmployeeQueryParser.Match> parsed, String vector, Version v) {
        if (config.enabled() && config.exactEnabled() && parsed.isPresent()) {
            var match = parsed.get();
            var query = match.query();
            var exact =
                    db.queryForList(
                            """
                            select t.template_id from query_embeddings e join sql_templates t using(template_id)
                            where t.status='ACTIVE' and t.schema_version=? and t.policy_version=? and e.embedding_model_version=?
                              and e.original_question=? and t.sql_template=? and t.query_signature=cast(? as jsonb)
                              and t.parameter_schema=cast(? as jsonb) limit 1
                            """,
                            UUID.class,
                            v.schema(),
                            v.policy(),
                            v.model(),
                            question,
                            query.sql(),
                            json.writeValueAsString(match.signature()),
                            json.writeValueAsString(query.types()));
            if (!exact.isEmpty())
                return new Search(new Hit(exact.getFirst(), null, query), List.of(), "EXACT_MATCH");
        }
        return lookup(parsed, vector, v);
    }

    public Search lookup(Optional<EmployeeQueryParser.Match> parsed, String vector, Version v) {
        if (!config.enabled()) return Search.disabled();
        if (parsed.isEmpty()) return new Search(null, List.of(), "UNSUPPORTED_SIGNATURE");
        var match = parsed.get();
        var query = match.query();
        var candidates =
                db.query(
                        """
                        select t.template_id,1-(e.embedding <=> cast(? as vector)),
                            t.query_signature=cast(? as jsonb) and t.parameter_schema=cast(? as jsonb),t.sql_template
                        from query_embeddings e join sql_templates t using(template_id)
                        where t.status='ACTIVE' and t.schema_version=? and t.policy_version=? and e.embedding_model_version=?
                        order by e.embedding <=> cast(? as vector) limit ?
                        """,
                        (rs, i) -> {
                            double score = rs.getDouble(2);
                            String reason =
                                    !(score > config.minSimilarity())
                                            ? "BELOW_THRESHOLD"
                                            : !rs.getBoolean(3)
                                                            || !query.sql().equals(rs.getString(4))
                                                    ? "STRUCTURE_MISMATCH"
                                                    : "MATCH";
                            return new Candidate(rs.getObject(1, UUID.class), score, reason);
                        },
                        vector,
                        json.writeValueAsString(match.signature()),
                        json.writeValueAsString(query.types()),
                        v.schema(),
                        v.policy(),
                        v.model(),
                        vector,
                        config.topK());
        for (var c : candidates)
            if (c.reason().equals("MATCH"))
                return new Search(new Hit(c.templateId(), c.score(), query), candidates, "MATCH");
        return new Search(null, candidates, candidates.isEmpty() ? "NO_CANDIDATE" : "MISS");
    }

    public boolean active(Hit hit, Version version) {
        return db.queryForObject(
                """
                select exists(select 1 from sql_templates where template_id=? and status='ACTIVE'
                and schema_version=? and policy_version=? and sql_template=?)
                """,
                Boolean.class,
                hit.templateId(),
                version.schema(),
                version.policy(),
                hit.query().sql());
    }
}
