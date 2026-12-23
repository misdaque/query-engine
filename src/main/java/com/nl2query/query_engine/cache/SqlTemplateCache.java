package com.nl2query.query_engine.cache;

import com.nl2query.query_engine.audit.QueryAuditService;
import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.execution.ParameterizedQuery;
import com.nl2query.query_engine.execution.SemanticQueryMatcher;
import com.nl2query.query_engine.execution.SqlValidator;
import com.nl2query.query_engine.retrieval.BusinessRules;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Scope;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Version;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

/** Exact hits restore approved bindings. Semantic hits require verified equivalence and fresh bindings. */
@Service
public class SqlTemplateCache {
    private final JdbcTemplate db;
    private final BusinessRules rules;
    private final QueryAuditService history;
    private final SqlValidator validator;
    private final QueryEngineProperties.Semantic config;

    // Configures the cache with its catalog, validation, and history dependencies.
    public SqlTemplateCache(@Qualifier("knowledgeJdbcTemplate") JdbcTemplate db,
            QueryAuditService history, SqlValidator validator, QueryEngineProperties settings) {
        this.db = db;
        rules = new BusinessRules(db);
        this.history = history;
        this.validator = validator;
        this.config = settings.semanticCache();
    }

    public record Hit(UUID templateId, ParameterizedQuery query, Set<String> tables) {}

    public record Search(Hit hit, String outcome, Double similarity) {
        // Creates a search result without a similarity score.
        public Search(Hit hit, String outcome) {
            this(hit, outcome, null);
        }

        // Reports that the cache lookup was disabled.
        public static Search disabled() {
            return new Search(null, "DISABLED");
        }
    }

    private record Match(UUID template, UUID execution, String owner, String question) {}

    // Searches approved wording and falls back to literal matching when appropriate.
    public Search search(String question, Scope access) {
        if (!config.enabled()) return Search.disabled();
        if (!config.exactEnabled()) return new Search(null, "MISS");
        var exact = approved(question, access, null);
        if (!"MISS".equals(exact.outcome()) || !SemanticQueryMatcher.hasLiteral(question)) return exact;
        // Same wording with different literals should work even if vector ranking omits the template.
        return lookup(question, access, null, true);
    }

    // Checks similar candidates for an unambiguous reusable approval.
    public Search searchSimilar(String question, Context context) {
        if (!config.enabled()) return Search.disabled();
        Search best = new Search(null, "MISS");
        for (var candidate : context.candidates()) {
            if (!(candidate.similarity() >= config.minSimilarity()) || question.equals(candidate.question()))
                continue;
            // Revalidate the globally approved execution against the current schema access.
            var match = approved(candidate.question(), context.access(), question);
            if (match.hit() == null || !candidate.templateId().equals(match.hit().templateId())
                    || !candidate.sql().equals(match.hit().query().sql())) continue;
            if (best.hit() != null && !best.hit().equals(match.hit())) return new Search(null, "AMBIGUOUS");
            if (best.hit() == null) best = new Search(match.hit(), "SEMANTIC_MATCH", candidate.similarity());
        }
        return best;
    }

    // Finds an approval for one exact wording.
    private Search approved(String question, Scope access, String rebindFor) {
        return lookup(question, access, rebindFor, false);
    }

    // Resolves compatible approvals into a reusable hit or a cache outcome.
    private Search lookup(String question, Scope access, String rebindFor, boolean matchLiterals) {
        var matches = findApprovals(question, access.version(), matchLiterals);
        if (matches.isEmpty()) return new Search(null, "MISS");
        if (!matchLiterals && matches.size() > 1) return new Search(null, "AMBIGUOUS");
        Hit best = null;
        String previousQuestion = null;
        for (var match : matches) {
            // The rows are ordered by question. Multiple distinct approvals for one wording conflict.
            if (match.question().equals(previousQuestion)) return new Search(null, "AMBIGUOUS");
            previousQuestion = match.question();
            var result = restore(match, access, matchLiterals ? question : rebindFor);
            if (!matchLiterals) return result;
            if (result.hit() == null) continue;
            if (best != null && !best.equals(result.hit())) return new Search(null, "AMBIGUOUS");
            best = result.hit();
        }
        return best == null ? new Search(null, "MISS") : new Search(best, "PARAMETER_MATCH");
    }

    // Loads distinct compatible approvals for exact wording or equivalent literal positions.
    private List<Match> findApprovals(String question, Version v, boolean matchLiterals) {
        // Identical approvals across users collapse. Distinct SQL or bindings make reuse ambiguous.
        var args = new ArrayList<Object>();
        String predicate;
        if (matchLiterals) {
            predicate = "regexp_replace(h.original_question, ?, '#', 'g') = regexp_replace(cast(? as text), ?, '#', 'g')";
            Collections.addAll(args, SemanticQueryMatcher.LITERAL_PATTERN, question, SemanticQueryMatcher.LITERAL_PATTERN);
        } else {
            predicate = "h.original_question=?";
            args.add(question);
        }
        Collections.addAll(args, v.schema(), v.policy(), v.model(), QueryAuditService.EXACT_REUSE_VERSION);
        var sql = """
                select distinct on (h.original_question,t.template_id,h.executed_parameters)
                       t.template_id,h.query_id,h.user_id,h.original_question
                from query_history h
                join query_feedback f on f.query_id=h.query_id and f.user_id=h.user_id
                join sql_templates t on t.schema_version=h.schema_version and t.policy_version=h.policy_version
                    and t.sql_template=h.executed_sql and t.parameter_schema=h.query_signature->'types'
                join query_embeddings e on e.template_id=t.template_id
                    and e.embedding_model_version=h.embedding_model_version and e.original_question=h.original_question
                where t.status='ACTIVE' and h.execution_status='SUCCESS' and h.parent_query_id is null
                    and f.rating=5 and f.processing_status='INDEXED'
                    and %s and h.schema_version=? and h.policy_version=?
                    and h.embedding_model_version=? and h.query_signature->'signature'=t.query_signature
                    and t.query_signature->>'reuse'=?
                order by h.original_question,t.template_id,h.executed_parameters,h.completed_at desc
                """.formatted(predicate);
        return db.query(matchLiterals ? sql : sql + " limit 2",
                (rs, i) -> new Match(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getString(3), rs.getString(4)), args.toArray());
    }

    // Loads the original execution, revalidates it, and rebinds values when needed.
    private Search restore(Match match, Scope access, String rebindFor) {
        try {
            var source = history.get(match.execution(), match.owner());
            var query = source.executed();
            if (query == null || !access.version().equals(source.version()) || !match.question().equals(source.originalQuestion())) {
                return new Search(null, "INCOMPATIBLE");
            }
            var scoped = access.restrict(validator.tablesForStoredQuery(query));
            var validated = rebindFor == null ? validator.validateExactMatch(query, scoped, match.question())
                    : validator.validateForQuestion(query, scoped, rebindFor);
            // Never silently substitute a different SQL statement for an approved cache entry.
            if (!validated.query().sql().equals(query.sql())) return new Search(null, "INCOMPATIBLE");
            if (rebindFor != null) {
                var rebound = SemanticQueryMatcher.rebind(match.question(), rebindFor, validated, rules::multiplier);
                if (rebound.isEmpty()) {
                    return new Search(null, "INCOMPATIBLE");
                }
                return new Search(new Hit(match.template(), rebound.get(), validated.tables()), "SEMANTIC_MATCH");
            }
            return new Search(new Hit(match.template(), query, validated.tables()), "EXACT_MATCH");
        } catch (ApiException | tools.jackson.core.JacksonException invalid) {
            return new Search(null, "INCOMPATIBLE");
        }
    }

    // Checks that a template is active for the requested schema and policy.
    public boolean active(Hit hit, Version version) {
        return db.queryForObject("""
                select exists(select 1 from sql_templates where template_id=? and status='ACTIVE'
                and schema_version=? and policy_version=? and sql_template=?)
                """, Boolean.class, hit.templateId(), version.schema(), version.policy(), hit.query().sql());
    }
}
