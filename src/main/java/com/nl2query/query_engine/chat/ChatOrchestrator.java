package com.nl2query.query_engine.chat;

import com.nl2query.query_engine.audit.QueryAuditService;
import com.nl2query.query_engine.cache.*;
import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.execution.*;
import com.nl2query.query_engine.generation.*;
import com.nl2query.query_engine.model.EmbeddingService;
import com.nl2query.query_engine.retrieval.QueryContextRetriever;
import com.nl2query.query_engine.schema.SchemaCatalogRepository;
import com.nl2query.query_engine.security.IntentGuard;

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
            Map<String, Object> diagnostics) {}

    public Response ask(String user, UUID session, String text, UUID parent, boolean readSemanticCache) {
        return process(user, session, text, parent, true, readSemanticCache);
    }

    public Response askAsGuest(String question, boolean readSemanticCache) {
        // query_history requires both identifiers. This UUID groups only this execution.
        return process("guest", UUID.randomUUID(), question, null, false, readSemanticCache);
    }

    private Response process(
            String user, UUID session, String text, UUID parent, boolean useSession,
            boolean readSemanticCache) {
        long start = System.nanoTime();
        if (useSession) sessions.activity(user, session, "touch", null);
        SqlPromptBuilder.Correction correction = null;
        String question = text;
        if (parent != null) {
            var previous = history.get(parent, user);
            if (!previous.status().equals("SUCCESS") || previous.executed() == null)
                throw ApiException.invalid();
            correction =
                    new SqlPromptBuilder.Correction(
                            previous.originalQuestion(), previous.executed().sql(), text);
            question = previous.originalQuestion() + "\nCorrection: " + text;
            if (question.length() > 2000) throw ApiException.invalid();
        }
        var version = catalog.version();
        UUID id = history.begin(user, session, question, parent, version);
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
            guard.check(question);
            response = run(id, parent, version, question, correction, start,
                    readSemanticCache && settings.semanticCache().enabled());
        } catch (RuntimeException failure) {
            ApiException problem =
                    failure instanceof ApiException p ? p : ApiException.unavailable("Query processing");
            problem.queryId = id;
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
            throw p;
        }
        return response;
    }

    private Response run(
            UUID id,
            UUID parent,
            SchemaCatalogRepository.Version version,
            String question,
            SqlPromptBuilder.Correction correction,
            long start,
            boolean readCache) {
        var diagnostics = new LinkedHashMap<String, Object>();
        diagnostics.put("embeddingModelVersion", version.model());
        var access = catalog.access(version);
        if (access.columns().isEmpty()) throw ApiException.unavailable("Schema index (run schema sync)");
        var parsed = EmployeeQueryParser.extract(question).filter(match -> {
            // A renamed or removed demo field must not force obsolete SQL into a new prompt.
            try {
                validator.validate(match.query(), access);
                return true;
            } catch (SqlCandidateException incompatible) {
                return false;
            }
        });
        String vector = timed(diagnostics, "embeddingMs", () -> embeddings.question(question));
        // Schema RAG always needs the question vector. Only saved SQL reads are optional.
        SqlTemplateCache.Search search;
        if (readCache) {
            search = timed(diagnostics, "semanticSearchMs",
                    () -> cache.search(question, parsed, vector, version));
        } else {
            diagnostics.put("semanticSearchMs", 0L);
            search = SqlTemplateCache.Search.disabled();
        }
        var hit = search.hit();
        diagnostics.put("semanticCandidates", search.candidates());
        diagnostics.put("cacheOutcome", search.outcome());
        diagnostics.put("equivalenceValidated", hit != null);
        diagnostics.put("llmInvoked", hit == null);
        diagnostics.put("exampleCount", 0);
        String source;
        Executed executed;
        if (hit != null) {
            source = hit.score() == null ? "EXACT_CACHE" : "SEMANTIC_CACHE";
            var selected = Set.of(EmployeeQueryParser.EMPLOYEE);
            diagnostics.put("selectedTables", selected);
            diagnostics.put("generationAttempts", 0);
            if (!cache.active(hit, version)) throw stale();
            executed = execute(hit.query(), version, selected, diagnostics);
        } else {
            source = parent == null ? "LLM_GENERATED" : "FEEDBACK_CORRECTED";
            var context =
                    timed(diagnostics, "ragMs", () -> retrieval.retrieve(question, vector, access, readCache));
            diagnostics.put("selectedTables", context.access().columns().keySet());
            diagnostics.put("selectedChunks", context.chunks());
            diagnostics.put("exampleCount", context.examples().size());
            executed = generateAndExecute(
                    question, context, parsed.map(EmployeeQueryParser.Match::query).orElse(null),
                    correction, diagnostics);
        }
        var query = executed.query();
        var result = executed.result();
        UUID template = hit == null ? null : hit.templateId();
        Double score = hit == null ? null : hit.score();
        history.success(
                id,
                parent,
                source,
                template,
                score,
                hit == null ? settings.provider().model() : null,
                query,
                parsed.map(EmployeeQueryParser.Match::signature).orElse(Map.of()),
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
                score,
                elapsed(start),
                diagnostics);
    }

    private record Executed(ParameterizedQuery query, QueryExecutor.Result result) {}

    // One shared budget covers malformed output, validation and correctable PostgreSQL errors.
    private Executed generateAndExecute(
            String question,
            QueryContextRetriever.Context context,
            ParameterizedQuery expected,
            SqlPromptBuilder.Correction correction,
            Map<String, Object> diagnostics) {
        var feedback = new LinkedHashSet<SqlCandidateException.Reason>();
        for (int attempt = 1; ; attempt++) {
            diagnostics.put("generationAttempts", attempt);
            try {
                var candidate = timed(diagnostics, "generationMs",
                        () -> generator.generate(question, context, expected, correction, feedback));
                return execute(candidate, context.access().version(), context.access().columns().keySet(),
                        diagnostics);
            } catch (SqlCandidateException failure) {
                if (attempt > MAX_GENERATION_RETRIES) throw failure;
                feedback.add(failure.reason);
                diagnostics.put("retryReasons", feedback);
            }
        }
    }

    private Executed execute(
            ParameterizedQuery query,
            SchemaCatalogRepository.Version version,
            Set<String> selected,
            Map<String, Object> diagnostics) {
        if (!version.equals(catalog.version())) throw stale();
        var validated = validator.validate(query, catalog.access(version).restrict(selected));
        var result = timed(diagnostics, "executionMs", () -> executor.execute(validated));
        return new Executed(query, result);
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
