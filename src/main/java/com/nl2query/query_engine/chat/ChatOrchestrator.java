package com.nl2query.query_engine.chat;

import com.nl2query.query_engine.audit.QueryAuditService;
import com.nl2query.query_engine.cache.SqlTemplateCache;
import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.common.QueryDiagnostics;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.execution.*;
import com.nl2query.query_engine.generation.*;
import com.nl2query.query_engine.model.EmbeddingService;
import com.nl2query.query_engine.retrieval.QueryContextRetriever;
import com.nl2query.query_engine.schema.SchemaCatalogRepository;
import com.nl2query.query_engine.security.IntentGuard;
import com.nl2query.query_engine.usage.TokenUsageCollector;
import com.nl2query.query_engine.usage.TokenUsageSummary.*;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;

/**
 * Coordinates a question from intent screening through embedding, template lookup, and SQL
 * generation on a cache miss. It validates and executes either path, records the outcome, and
 * adds message summaries for session requests.
 */
@Service
public class ChatOrchestrator {
    private static final Logger log = LoggerFactory.getLogger(ChatOrchestrator.class);
    private static final int MAX_GENERATION_RETRIES = 3;

    private final RedisSessionStore sessions;
    private final QueryAuditService history;
    private final SchemaCatalogRepository catalog;
    private final IntentGuard guard;
    private final EmbeddingService embeddings;
    private final SqlTemplateCache cache;
    private final QueryContextRetriever retrieval;
    private final SqlGenerator generator;
    private final SqlValidator validator;
    private final QueryExecutor executor;
    private final RationaleProvider rationales;
    private final QueryEngineProperties settings;

    public ChatOrchestrator(
            RedisSessionStore sessions,
            QueryAuditService history,
            SchemaCatalogRepository catalog,
            IntentGuard guard,
            EmbeddingService embeddings,
            SqlTemplateCache cache,
            QueryContextRetriever retrieval,
            SqlGenerator generator,
            SqlValidator validator,
            QueryExecutor executor,
            RationaleProvider rationales,
            QueryEngineProperties settings) {
        this.sessions = sessions;
        this.history = history;
        this.catalog = catalog;
        this.guard = guard;
        this.embeddings = embeddings;
        this.cache = cache;
        this.retrieval = retrieval;
        this.generator = generator;
        this.validator = validator;
        this.executor = executor;
        this.rationales = rationales;
        this.settings = settings;
    }

    /**
     * Returns the query result alongside the executed SQL, bindings, source, timing, and cache
     * diagnostics.
     */
    public record Response(
            UUID queryId,
            String status,
            String source,
            String sql,
            Map<String, Object> parameters,
            List<String> columns,
            List<List<Object>> rows,
            int rowCount,
            boolean truncated,
            long schemaVersion,
            UUID templateId,
            Double similarityScore,
            long latencyMs,
            Map<String, Object> diagnostics,
            QueryExplanation explanation) {}

    public Response ask(String user, UUID session, String text, UUID parent, boolean readSemanticCache) {
        return process(user, session, text, parent, true, readSemanticCache);
    }

    public Response askAsGuest(String question, boolean readSemanticCache) {
        // query_history requires both identifiers. This UUID groups only this execution.
        return process("guest", UUID.randomUUID(), question, null, false, readSemanticCache);
    }

    private static final class Trace {
        final TokenUsageCollector usage = new TokenUsageCollector();
        final UUID queryId;
        String stage = "SESSION";
        int attempts;
        final List<String> failures = new ArrayList<>();

        Trace(UUID queryId) {
            this.queryId = queryId;
        }

        QueryDiagnostics snapshot(boolean failed) {
            return new QueryDiagnostics(attempts, failures, failed ? stage : null, usage.snapshot());
        }
    }

    private Response process(
            String user, UUID session, String text, UUID parent, boolean useSession,
            boolean readSemanticCache) {
        long start = System.nanoTime();
        if (useSession) sessions.activity(user, session, "touch", null);
        SqlGenerator.Correction correction = null;
        String question = text;
        if (parent != null) {
            var previous = history.get(parent, user);
            if (!previous.status().equals("SUCCESS") || previous.executed() == null)
                throw ApiException.invalid();
            correction =
                    new SqlGenerator.Correction(
                            previous.originalQuestion(), previous.executed().sql(), text);
            question = previous.originalQuestion() + "\nCorrection: " + text;
            if (question.length() > 2000) throw ApiException.invalid();
        }
        var version = catalog.version();
        UUID id = history.begin(user, session, question, parent, version);
        var trace = new Trace(id);
        Response response;
        try {
            if (useSession) {
                sessions.activity(
                        user,
                        session,
                        "append",
                        Map.of(
                                "role",
                                "user",
                                "queryId",
                                id,
                                "question",
                                text,
                                "timestamp",
                                Instant.now()));
            }
            trace.stage = "INTENT";
            guard.check(question);
            trace.stage = "RETRIEVAL";
            response = run(user, id, parent, version, question, correction, start, readSemanticCache, trace);
        } catch (RuntimeException failure) {
            ApiException problem =
                    failure instanceof ApiException p ? p : ApiException.unavailable("Query processing");
            problem.queryId = id;
            if (failure instanceof SqlCandidateException candidate && trace.attempts == 0)
                trace.failures.add(candidate.reason.name());
            problem.diagnostics = trace.snapshot(true);
            // Error messages can include model-generated clarification text.
            log.warn("Query stopped queryId={} stage={} code={} reason={} attempts={}",
                    id, trace.stage, problem.code, problem.reasonCode, trace.attempts);
            history.fail(id, problem, elapsed(start));
            if (!useSession) throw problem;
            try {
                sessions.activity(
                        user,
                        session,
                        "append",
                        Map.of(
                                "role",
                                "assistant",
                                "queryId",
                                id,
                                "status",
                                problem.code,
                                "timestamp",
                                Instant.now()));
            } catch (ApiException ignored) {
                /* Preserve original failure when the session has expired. */
            }
            throw problem;
        }
        if (!useSession) return response;
        try {
            sessions.activity(
                    user,
                    session,
                    "append",
                    Map.of(
                            "role",
                            "assistant",
                            "queryId",
                            id,
                            "status",
                            "SUCCESS",
                            "timestamp",
                            Instant.now(),
                            "sql",
                            response.sql(),
                            "parameters",
                            response.parameters().keySet().stream()
                                    .collect(java.util.stream.Collectors.toMap(k -> k, k -> "***")),
                            "rowCount",
                            response.rowCount(),
                            "source",
                            response.source()));
        } catch (ApiException p) {
            p.queryId = id;
            p.diagnostics = trace.snapshot(false);
            throw p;
        }
        return response;
    }

    private Response run(
            String user,
            UUID id,
            UUID parent,
            SchemaCatalogRepository.Version version,
            String question,
            SqlGenerator.Correction correction,
            long start,
            boolean requestedCache, Trace trace) {
        var config = settings.semanticCache();
        boolean readCache = requestedCache && config.enabled();
        var diagnostics = new LinkedHashMap<String, Object>();
        diagnostics.put("embeddingModelVersion", version.model());
        var access = catalog.access(version);
        if (access.columns().isEmpty()) throw ApiException.unavailable("Schema index (run schema sync)");
        SqlTemplateCache.Search search;
        if (readCache && parent == null) {
            search = timed(diagnostics, "semanticSearchMs",
                    () -> cache.search(question, access));
        } else {
            diagnostics.put("semanticSearchMs", 0L);
            search = SqlTemplateCache.Search.disabled();
        }
        diagnostics.put("semanticCandidates", List.of());
        QueryContextRetriever.Context context;
        if (search.hit() == null) {
            trace.usage.embeddingCache(EmbeddingCache.MISS);
            var embedding = timed(diagnostics, "embeddingMs",
                    () -> embeddings.lookup(question, trace.usage.recorder(Operation.QUESTION_EMBEDDING)));
            if (embedding.cacheHit()) trace.usage.embeddingCache(EmbeddingCache.HIT);
            context = timed(diagnostics, "ragMs",
                    () -> retrieval.retrieve(question, embedding.vector(), access, readCache));
            diagnostics.put("selectedChunks", context.chunks());
            diagnostics.put("selectedRuleKeys", context.rules().stream().map(rule -> rule.key()).toList());
            diagnostics.put("semanticCandidates", context.candidates().stream()
                    .map(c -> Map.of("templateId", c.templateId(), "similarity", c.similarity())).toList());
            // A conflicting or invalid exact approval must still force fresh generation.
            if (readCache && parent == null && "MISS".equals(search.outcome())) {
                search = timed(diagnostics, "semanticSearchMs", () -> cache.searchSimilar(question, context));
            }
        } else {
            context = null;
            diagnostics.put("embeddingMs", 0L);
        }
        var hit = search.hit();
        diagnostics.put("cacheOutcome", search.outcome());
        diagnostics.put("equivalenceValidated", hit != null);
        diagnostics.put("llmInvoked", hit == null);
        String source;
        Executed executed;
        if (hit != null) {
            source = "EXACT_MATCH".equals(search.outcome()) ? "EXACT_CACHE" : "SEMANTIC_CACHE";
            var selected = hit.tables();
            diagnostics.put("selectedTables", selected);
            diagnostics.put("generationAttempts", 0);
            diagnostics.put("exampleCount", 0);
            boolean active = cache.active(hit, version);
            if (!active) throw stale();
            executed = execute(question, new SqlGenerator.Candidate(hit.query(), null), version, selected, diagnostics, trace);
        } else {
            source = parent == null ? "LLM_GENERATED" : "FEEDBACK_CORRECTED";
            diagnostics.put("selectedTables", context.access().columns().keySet());
            diagnostics.put("exampleCount", context.examples().size());
            executed = generateAndExecute(
                    question, context, correction, diagnostics, trace);
        }
        var query = executed.query();
        var result = executed.result();
        if (log.isInfoEnabled()) {
            // Only validated statements reach here. Mask named bindings and literal LIMITs.
            String sql = query.sql().replaceAll(":[a-zA-Z0-9_]+|\\b[0-9]+\\b", "?").replaceAll("\\s+", " ");
            log.info("Query executed queryId={} source={} executionMs={} sql={}",
                    id, source, diagnostics.get("executionMs"), sql);
        }
        UUID template = hit == null ? null : hit.templateId();
        trace.stage = "AUDIT";
        diagnostics.put("validationFailures", List.copyOf(trace.failures));
        var snapshot = trace.snapshot(false);
        diagnostics.put("tokenUsage", snapshot.tokenUsage());
        history.success(
                id,
                parent,
                source,
                template,
                search.similarity(),
                hit == null ? settings.generation().model() : null,
                query,
                executed.explanation(),
                snapshot,
                result.rows().size(),
                (long) diagnostics.get("executionMs"),
                elapsed(start));
        return new Response(
                id,
                "SUCCESS",
                source,
                query.sql(),
                query.values(),
                result.columns(),
                result.rows(),
                result.rows().size(),
                result.truncated(),
                version.schema(),
                template,
                search.similarity(),
                elapsed(start),
                diagnostics,
                executed.explanation());
    }

    private record Executed(ParameterizedQuery query, QueryExecutor.Result result, QueryExplanation explanation) {}

    // One shared budget covers malformed output, validation and correctable PostgreSQL errors.
    private Executed generateAndExecute(
            String question,
            QueryContextRetriever.Context context,
            SqlGenerator.Correction correction,
            Map<String, Object> diagnostics, Trace trace) {
        var feedback = new LinkedHashSet<SqlCandidateException.Reason>();
        for (int attempt = 1; ; attempt++) {
            trace.stage = "GENERATION";
            trace.attempts = attempt;
            diagnostics.put("generationAttempts", attempt);
            try {
                var candidate = timed(diagnostics, "generationMs",
                        () -> generator.generate(question, context, correction, feedback,
                                trace.usage.recorder(Operation.SQL_GENERATION)));
                return execute(question, candidate, context.access().version(), context.access().columns().keySet(),
                        diagnostics, trace);
            } catch (SqlCandidateException failure) {
                trace.failures.add(failure.reason.name());
                if (failure.reason == SqlCandidateException.Reason.CALCULATION
                        || attempt > MAX_GENERATION_RETRIES) throw failure;
                log.warn("Query retry queryId={} stage={} attempt={} reason={}",
                        trace.queryId, trace.stage, attempt, failure.reasonCode);
                feedback.add(failure.reason);
                diagnostics.put("retryReasons", feedback);
            }
        }
    }

    private Executed execute(
            String question,
            SqlGenerator.Candidate candidate,
            SchemaCatalogRepository.Version version,
            Set<String> selected,
            Map<String, Object> diagnostics, Trace trace) {
        trace.stage = "VALIDATION";
        if (!version.equals(catalog.version())) throw stale();
        var query = candidate.query();
        var validated = validator.validate(query, catalog.access(version).restrict(selected));
        trace.stage = "EXECUTION";
        var result = timed(diagnostics, "executionMs", () -> executor.execute(validated));
        BusinessRationale rationale = null;
        try {
            rationale = rationales.rationale(question, query, candidate.rationale(),
                    trace.usage.recorder(Operation.QUERY_EXPLANATION));
        } catch (RuntimeException unavailable) {
            diagnostics.put("rationaleUnavailable", true);
        }
        QueryExplanation explanation = null;
        try {
            explanation = QueryExplanationService.explain(
                    validated, rationale, result.truncated(), result.rows().size());
        } catch (RuntimeException failure) {
            // Never retry a successful business query because a display feature failed.
            diagnostics.put("explanationUnavailable", true);
        }
        return new Executed(query, result, explanation);
    }

    private static ApiException stale() {
        return new ApiException(409, "STALE", "Schema or template changed. Retry the question.");
    }

    private static long elapsed(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }

    private static <T> T timed(Map<String, Object> timings, String key, Supplier<T> work) {
        long start = System.nanoTime();
        try {
            return work.get();
        } finally {
            timings.merge(key, elapsed(start), (total, duration) -> (long) total + (long) duration);
        }
    }
}
