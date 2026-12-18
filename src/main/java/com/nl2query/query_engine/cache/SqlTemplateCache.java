package com.nl2query.query_engine.cache;

import com.nl2query.query_engine.audit.QueryAuditService;
import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.execution.ParameterizedQuery;
import com.nl2query.query_engine.execution.SemanticQueryMatcher;
import com.nl2query.query_engine.execution.SqlValidator;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Version;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

/** Exact hits restore approved bindings. Semantic hits require verified equivalence and fresh bindings. */
@Service
public class SqlTemplateCache {
    private final JdbcTemplate db;
    private final QueryAuditService history;
    private final SqlValidator validator;
    private final QueryEngineProperties.Semantic config;

    public SqlTemplateCache(@Qualifier("knowledgeJdbcTemplate") JdbcTemplate db,
            QueryAuditService history, SqlValidator validator, QueryEngineProperties settings) {
        this.db = db;
        this.history = history;
        this.validator = validator;
        this.config = settings.semanticCache();
    }

    public record Hit(UUID templateId, ParameterizedQuery query, Set<String> tables) {}

    public record Search(Hit hit, String outcome, Double similarity) {
        public Search(Hit hit, String outcome) {
            this(hit, outcome, null);
        }

        public static Search disabled() {
            return new Search(null, "DISABLED");
        }
    }

    private record Match(UUID template, UUID execution) {}

    public Search search(String user, String question, Access access) {
        if (!config.enabled()) return Search.disabled();
        if (!config.exactEnabled()) return new Search(null, "MISS");
        return approved(user, question, access, null);
    }

    public Search searchSimilar(String user, String question, Context context) {
        if (!config.enabled()) return Search.disabled();
        Search best = new Search(null, "MISS");
        for (var candidate : context.candidates()) {
            if (!(candidate.similarity() >= config.minSimilarity()) || question.equals(candidate.question()))
                continue;
            // Embeddings are shared across users. Check this user's own approvals, including
            // conflicting executions that may not appear in the top-k vector results.
            var match = approved(user, candidate.question(), context.access(), question);
            if (match.hit() == null || !candidate.templateId().equals(match.hit().templateId())
                    || !candidate.sql().equals(match.hit().query().sql())) continue;
            if (best.hit() != null && !best.hit().equals(match.hit())) return new Search(null, "AMBIGUOUS");
            if (best.hit() == null) best = new Search(match.hit(), "SEMANTIC_MATCH", candidate.similarity());
        }
        return best;
    }

    private Search approved(String user, String question, Access access, String rebindFor) {
        var v = access.version();
        // The same template can serve many questions, users and values. Restore the user's
        // own approved execution. A second distinct SQL/binding pair makes reuse ambiguous.
        var matches = db.query("""
                select distinct on (t.template_id,h.executed_parameters) t.template_id,h.query_id
                from query_history h
                join query_feedback f on f.query_id=h.query_id and f.user_id=h.user_id
                join sql_templates t on t.schema_version=h.schema_version and t.policy_version=h.policy_version
                    and t.sql_template=h.executed_sql and t.parameter_schema=h.query_signature->'types'
                join query_embeddings e on e.template_id=t.template_id
                    and e.embedding_model_version=h.embedding_model_version and e.original_question=h.original_question
                where t.status='ACTIVE' and h.execution_status='SUCCESS' and h.parent_query_id is null
                    and f.rating=5 and f.processing_status='INDEXED'
                    and h.user_id=? and h.original_question=? and h.schema_version=? and h.policy_version=?
                    and h.embedding_model_version=? and h.query_signature->'signature'=t.query_signature
                    and t.query_signature->>'reuse'=?
                order by t.template_id,h.executed_parameters,h.completed_at desc limit 2
                """, (rs, i) -> new Match(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)),
                user, question, v.schema(), v.policy(), v.model(), QueryAuditService.EXACT_REUSE_VERSION);
        if (matches.isEmpty()) return new Search(null, "MISS");
        if (matches.size() != 1) return new Search(null, "AMBIGUOUS");
        var match = matches.getFirst();
        try {
            var source = history.get(match.execution(), user);
            var query = source.executed();
            if (query == null || !v.equals(source.version()) || !question.equals(source.originalQuestion()))
                return new Search(null, "INCOMPATIBLE");
            var validated = validator.validate(query, access);
            if (rebindFor != null) {
                var rebound = SemanticQueryMatcher.rebind(question, rebindFor, validated);
                if (rebound.isEmpty()) return new Search(null, "INCOMPATIBLE");
                return new Search(new Hit(match.template(), rebound.get(), validated.tables()), "SEMANTIC_MATCH");
            }
            return new Search(new Hit(match.template(), query, validated.tables()), "EXACT_MATCH");
        } catch (ApiException | tools.jackson.core.JacksonException invalid) {
            return new Search(null, "INCOMPATIBLE");
        }
    }

    public boolean active(Hit hit, Version version) {
        return db.queryForObject("""
                select exists(select 1 from sql_templates where template_id=? and status='ACTIVE'
                and schema_version=? and policy_version=? and sql_template=?)
                """, Boolean.class, hit.templateId(), version.schema(), version.policy(), hit.query().sql());
    }
}
